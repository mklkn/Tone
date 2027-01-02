package ru.gsmbridge.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.webrtc.PeerConnection
import ru.gsmbridge.shared.AudioCompatEngine
import ru.gsmbridge.shared.CallAudioReport
import ru.gsmbridge.shared.ChannelProbes
import ru.gsmbridge.shared.ChargeCompatConstants
import ru.gsmbridge.shared.ChargeCompatEngine
import ru.gsmbridge.shared.ChargeControlProfile
import ru.gsmbridge.shared.ChargeDiagState
import ru.gsmbridge.shared.CurrentFlow
import ru.gsmbridge.shared.FailoverScheduler
import ru.gsmbridge.shared.MqttE2eClient
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.ServerAudioProfile
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProfile
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BridgeService : Service() {

    internal enum class OfflineRaceDecision { NONE, START_RACE, COLLAPSE_TO_STANDBY, FALLBACK_UTC_SLOT }
    internal enum class MbbStageOutcome { PROMOTE_NOW, WAIT_GRACE_AND_PROMOTE, FAIL_KEEP_OLD, ABORT_SUPERSEDED }

    companion object {
        const val CHANNEL_ID = "gsm_bridge_channel"
        const val NOTIF_ID = 1001
        const val ACTION_SMS_INCOMING = "ru.gsmbridge.app.ACTION_SMS_INCOMING"
        const val ACTION_SYNC_NOW = "ru.gsmbridge.app.ACTION_SYNC_NOW"
        const val ACTION_RELOAD_TRANSPORT = "ru.gsmbridge.app.RELOAD_TRANSPORT"
        private const val RECONNECT_DELAY_MS = 5_000L
        private const val ICE_REFRESH_INTERVAL_MS = 30 * 60_000L
        private const val CF_ICE_BG_REFRESH_MS = 4 * 3600_000L
        private const val CF_ICE_CACHE_TTL_MS = 20 * 3600_000L
        private const val MAX_PENDING_SMS = 50
        private const val PENDING_SMS_MAX_AGE_MS = 24 * 3600_000L
        private const val PRE_CONNECT_TTL_MS = 18_000L
        private const val PRE_OFFER_ICE_TTL_MS = 30_000L
        private const val PRE_OFFER_ICE_MAX_PER_CALL = 32
        private const val PRE_OFFER_ICE_MAX_CALLS = 8
        internal const val STAGING_READY_TIMEOUT_MS = 7_000L
        internal const val STAGING_HANDOFF_GRACE_MS = 3_500L
        private const val STAGING_WS_WELCOME_GRACE_MS = 2_500L
        private const val PASSIVE_P2P_RETRY_BACKOFF_MS = 10_000L

        @Volatile var instance: BridgeService? = null
        @Volatile var isRunning = false
        @Volatile var pcOnline = false
        @Volatile var wssConnected = false
        @Volatile var activeMode = "p2p"
        @Volatile var activeProfileId = ""
        @Volatile var activeBearerToken = ""
        @Volatile var activeMqttBrokerUrl = ""
        @Volatile var activeCfWorkerUrl = ""
        @Volatile var activeCfPhoneToken = ""
        @Volatile var activeVpsUrl = ""
        @Volatile var activeVpsPhoneToken = ""
        @Volatile var activeRelayClientToken = ""
        @Volatile var lastMqttProbeOk: Boolean? = null
        @Volatile var lastMqttProbeMs: Long = -1L
        @Volatile var lastChargeLimitPaused: Boolean? = null
        @Volatile var lastChargeLimitMode: String = ""
        @Volatile private var chargeLimitUnsupported = false
        var onLog: ((String) -> Unit)? = null
        var onPairRedeemed: (() -> Unit)? = null
        var onAudioCompatChanged: (() -> Unit)? = null

        fun triggerAudioCompatProbe(applyRecommended: Boolean = false) {
            instance?.compat?.probeAudioCompatAsync(applyIfNotExplicit = applyRecommended, forceApplyRecommended = applyRecommended)
        }

        fun triggerAudioCompatReset() {
            instance?.compat?.resetAudioCompatToAutoAsync()
        }

        fun resetChargeLimitSupport() {
            chargeLimitUnsupported = false
            instance?.chargeLimit?.resetSupport()
        }

        internal fun shouldForwardLogToPeer(mode: String, msg: String): Boolean {
            val isRtcOrPre = msg.contains("WebRTC", ignoreCase = true) || msg.contains("Pre-connect", ignoreCase = true)
            if (!isRtcOrPre) return false
            if (mode == "p2p") return true
            // Keep relay WebRTC signaling compact (<16 KB ISP limit): forward milestones, keep per-candidate spam in server.log.
            return msg.contains("offer received", ignoreCase = true) ||
                msg.contains("ICE: CONNECTED", ignoreCase = true) ||
                msg.contains("ICE: FAILED", ignoreCase = true) ||
                msg.contains("ICE: DISCONNECTED", ignoreCase = true) ||
                msg.contains("handleOffer err", ignoreCase = true) ||
                msg.contains("Pre-connect", ignoreCase = true) ||
                msg.contains("decrypt or replay drop", ignoreCase = true)
        }

        internal fun shouldSendPeriodicTelemetry(
            mode: String,
            lastSentMonoMs: Long,
            nowMonoMs: Long,
            lastSignature: String,
            currentSignature: String
        ): Boolean {
            if (mode != "cf" && mode != "mqtt") return true
            if (lastSentMonoMs == 0L || currentSignature != lastSignature) return true
            return (nowMonoMs - lastSentMonoMs) >= 60_000L
        }

        internal fun formatDeviceModel(model: String?, device: String?, manufacturer: String?): String {
            val raw = model?.trim().orEmpty().ifBlank { device?.trim().orEmpty() }
            if (raw.isBlank()) return ""
            val mfg = manufacturer?.trim().orEmpty()
            return if (mfg.isNotBlank() && raw.length <= 6 && !raw.startsWith(mfg, ignoreCase = true)) {
                "$mfg $raw"
            } else {
                raw
            }
        }

        internal fun decideOfflineRaceAction(
            pcOnline: Boolean,
            standbyCount: Int,
            offlineDurationMs: Long,
            raceActive: Boolean,
            raceDurationMs: Long,
            raceInIdlePause: Boolean,
            racePausedDurationMs: Long,
            forceImmediate: Boolean
        ): OfflineRaceDecision {
            if (pcOnline || standbyCount <= 0) return OfflineRaceDecision.NONE
            if (raceActive) {
                return if (raceDurationMs >= FailoverScheduler.OFFLINE_RACE_MAX_DURATION_MS) {
                    OfflineRaceDecision.COLLAPSE_TO_STANDBY
                } else {
                    OfflineRaceDecision.NONE
                }
            }
            if (raceInIdlePause) {
                return if (forceImmediate || racePausedDurationMs >= FailoverScheduler.OFFLINE_RACE_IDLE_PAUSE_MS) {
                    OfflineRaceDecision.START_RACE
                } else {
                    OfflineRaceDecision.FALLBACK_UTC_SLOT
                }
            }
            if (forceImmediate || offlineDurationMs >= FailoverScheduler.OFFLINE_RACE_TRIGGER_MS) {
                return OfflineRaceDecision.START_RACE
            }
            return OfflineRaceDecision.NONE
        }

        internal fun collectOfflineRaceCandidates(
            savedProfiles: List<TransportProfile>,
            fallbackE2eKey: String,
            mqttBrokerUrl: String,
            turnUrl: String,
            turnUser: String,
            turnPass: String,
            p2pPort: Int,
            tailscaleIp: String?
        ): List<TransportProfile> {
            val cleanKey = fallbackE2eKey.trim()
            val out = mutableListOf<TransportProfile>()
            val seenIds = LinkedHashSet<String>()
            var hasMqtt = false
            var hasP2p = false

            val ordered = savedProfiles.sortedWith(
                compareByDescending<TransportProfile> { it.enabled }.thenBy { it.priority }
            )
            for (p in ordered) {
                val withKey = if (p.e2eKey.isBlank() && cleanKey.isNotBlank()) p.copy(e2eKey = cleanKey) else p
                if (!withKey.isValidForServer()) continue
                if (withKey.type == "p2p" && tailscaleIp.isNullOrBlank()) continue
                if (seenIds.add(withKey.id)) {
                    out.add(withKey)
                    if (withKey.type == "mqtt") hasMqtt = true
                    if (withKey.type == "p2p") hasP2p = true
                }
            }

            if (!hasMqtt && cleanKey.isNotBlank()) {
                val mqttId = if ("mqtt" !in seenIds) "mqtt" else "mqtt_race"
                out.add(
                    TransportProfile(
                        id = mqttId,
                        type = "mqtt",
                        enabled = true,
                        priority = out.size,
                        e2eKey = cleanKey,
                        mqttBrokerUrl = mqttBrokerUrl.trim(),
                        turnUrl = turnUrl.trim(),
                        turnUser = turnUser.trim(),
                        turnPass = turnPass.trim()
                    )
                )
            }

            if (!hasP2p && !tailscaleIp.isNullOrBlank() && cleanKey.isNotBlank()) {
                val port = p2pPort.coerceIn(1024, 65534)
                val p2pId = if ("p2p" !in seenIds) "p2p" else "p2p_race"
                out.add(
                    TransportProfile(
                        id = p2pId,
                        type = "p2p",
                        enabled = true,
                        priority = out.size,
                        addr = "$tailscaleIp:$port",
                        p2pPort = port,
                        e2eKey = cleanKey
                    )
                )
            }
            return out
        }

        internal fun shouldRunPassiveOfflineP2p(
            isRunning: Boolean,
            pcOnline: Boolean,
            activeMode: String,
            hasManagedSwitch: Boolean,
            hasProbeP2p: Boolean,
            hasRaceP2p: Boolean,
            hasTailscaleIp: Boolean,
            hasValidSecret: Boolean,
            inCall: Boolean
        ): Boolean {
            if (!isRunning || pcOnline || inCall) return false
            if (activeMode == "p2p") return false
            if (hasManagedSwitch || hasProbeP2p || hasRaceP2p) return false
            return hasTailscaleIp && hasValidSecret
        }

        internal fun decideMbbStageOutcome(
            isRunning: Boolean,
            cancelled: Boolean,
            stagingReady: Boolean,
            clientArrivedEarly: Boolean
        ): MbbStageOutcome {
            if (!isRunning || cancelled) return MbbStageOutcome.ABORT_SUPERSEDED
            if (!stagingReady) return MbbStageOutcome.FAIL_KEEP_OLD
            return if (clientArrivedEarly) MbbStageOutcome.PROMOTE_NOW else MbbStageOutcome.WAIT_GRACE_AND_PROMOTE
        }

        internal fun buildTransportSwitchingPayload(
            target: TransportProfile,
            ready: Boolean = true,
            mbb: Boolean = true
        ): JSONObject = JSONObject().apply {
            put("profile_id", target.id)
            put("target", target.type)
            put("ready", ready)
            put("mbb", mbb)
        }

        internal fun buildTransportSwitchFailedPayload(
            target: TransportProfile,
            reason: String
        ): JSONObject = JSONObject().apply {
            put("target", target.type)
            put("profile_id", target.id)
            put("reason", reason.ifBlank { "staging_failed" })
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rtcExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "tone-rtc") }
    private val rtcDispatcher = rtcExecutor.asCoroutineDispatcher()
    private val logExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "tone-log") }
    private val serverLogStore by lazy { ServerLogStore(File(filesDir, "server.log")) }
    private val transportLock = Any()
    private val pairLock = Any()
    private val pairStore = PairQr.OneTimePairStore()
    private var pairMqttClient: MqttE2eClient? = null
    private var pairCfSocket: WebSocket? = null
    private var pairCfHttp: OkHttpClient? = null
    @Volatile private var pairExpiryJob: Job? = null
    private lateinit var config: BridgeConfig
    private lateinit var dualSim: DualSimManager
    private lateinit var telephony: TelephonyController
    private lateinit var webRtc: WebRtcBridge
    private lateinit var diagEcho: DiagEchoBridge
    private lateinit var otaReceiver: OtaDataChannelReceiver
    private lateinit var chargeLimit: ChargeLimitController
    private lateinit var compat: ServerCompatController

    @Volatile private var relayClient: CfE2eWsClient? = null
    @Volatile private var mqttClient: MqttE2eClient? = null
    @Volatile private var p2pServer: P2pWsServer? = null
    @Volatile private var stunServer: P2pStunServer? = null
    @Volatile private var probeP2pServer: P2pWsServer? = null
    @Volatile private var probeTargetProfile: TransportProfile? = null
    @Volatile private var passiveP2pServer: P2pWsServer? = null
    @Volatile private var lastPassiveP2pFailMonoMs: Long = 0L
    @Volatile private var updateServer: BridgeUpdateServer? = null
    private class StagingRelayHandle(
        val target: TransportProfile,
        val previous: TransportProfile?,
        var relayClient: CfE2eWsClient? = null,
        var mqttClient: MqttE2eClient? = null,
        val readyDeferred: CompletableDeferred<Pair<Boolean, String>> = CompletableDeferred(),
        val clientArrivedDeferred: CompletableDeferred<String> = CompletableDeferred(),
        val bufferedMessages: MutableList<Pair<String, JSONObject>> = mutableListOf(),
        val switchingSent: AtomicBoolean = AtomicBoolean(false),
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        @Volatile var ready: Boolean = false,
        @Volatile var clientVerifiedE2e: Boolean = false,
        @Volatile var clientPresenceSeen: Boolean = false,
        @Volatile var relayClientToken: String = "",
        @Volatile var lastIceServers: JSONArray? = null
    )
    @Volatile private var stagingRelay: StagingRelayHandle? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var telemetryJob: Job? = null
    private var chargeJob: Job? = null
    private var tsWatchdogJob: Job? = null
    private var mqttReconnectJob: Job? = null
    private var p2pRetryJob: Job? = null
    private var failoverWatchJob: Job? = null
    private var managedSwitchRollbackJob: Job? = null
    private var probeCleanupJob: Job? = null
    private var preConnectExpireJob: Job? = null
    private var whitelistJob: Job? = null
    @Volatile private var pendingSwitchTargetId: String? = null
    @Volatile private var pendingSwitchP2pReady: Boolean = false
    @Volatile private var pendingSwitchRollbackProfile: TransportProfile? = null
    @Volatile private var clientOfflineSinceMs: Long = 0L
    @Volatile private var lastMqttClientSeenMs: Long = 0L
    @Volatile private var raceStartedMonoMs: Long = 0L
    @Volatile private var raceCollapsedAtMonoMs: Long = 0L
    private val raceRelayClients = LinkedHashMap<String, Pair<TransportProfile, CfE2eWsClient>>()
    private var raceMqttPair: Pair<TransportProfile, MqttE2eClient>? = null
    private var raceP2pPair: Pair<TransportProfile, P2pWsServer>? = null
    private val raceRelayClientTokens = ConcurrentHashMap<String, String>()
    private val raceIceServers = ConcurrentHashMap<String, JSONArray>()
    private val serverChannelHealth = ConcurrentHashMap<String, Boolean>()
    private val serverChannelHealthCheckedMonoMs = ConcurrentHashMap<String, Long>()
    private val serverChannelHealthProbing = AtomicBoolean(false)
    private data class PendingPreConnect(
        val callId: String,
        val intent: String,
        val simSlot: Int,
        val number: String
    )
    private data class BufferedIce(
        val candidate: String,
        val sdpMid: String?,
        val mLineIndex: Int
    )
    private data class BufferedIceBucket(
        val createdMonoMs: Long,
        val items: MutableList<BufferedIce>
    )
    private val preOfferIceLock = Any()
    private val preOfferIce = LinkedHashMap<String, BufferedIceBucket>()
    @Volatile private var pendingPreConnect: PendingPreConnect? = null
    private val shellRunner = ServerShellRunner()
    private val tailscaleWatchdog = TailscaleWatchdog()
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastTailscaleIp: String? = null
    @Volatile private var lastClientCount: Int = 0
    @Volatile private var serviceStartedElapsedMs: Long = 0L
    @Volatile private var mqttProbeOk: Boolean? = null
    @Volatile private var mqttProbeMs: Long = -1L
    @Volatile private var dynamicIceServers: List<PeerConnection.IceServer> = emptyList()
    @Volatile private var dynamicIceUpdatedMonoMs: Long = 0L
    @Volatile private var cachedCfTurnIce: List<PeerConnection.IceServer> = emptyList()
    @Volatile private var clientSupportsSmsAck: Boolean = false
    private data class PendingSmsTracker(val remaining: AtomicInteger, val createdMonoMs: Long)
    private val unackedSmsJobs = ConcurrentHashMap<String, Job>()
    private val pendingSmsParts = ConcurrentHashMap<String, PendingSmsTracker>()
    private val pendingSmsFailed = ConcurrentHashMap<String, Long>()
    private val pendingSmsLock = Any()
    private val flushingPendingSms = AtomicBoolean(false)
    private val pendingSmsFile by lazy { File(filesDir, "pending_sms.json") }

    private fun monoMs(): Long = SharedHelpers.monoMs()

    private fun pruneStalePendingSmsParts(now: Long = monoMs()) {
        val cutoff = now - 5 * 60_000L
        pendingSmsParts.entries.removeIf { it.value.createdMonoMs < cutoff }
        pendingSmsFailed.entries.removeIf { it.value < cutoff }
    }

    private fun maskPhone(raw: String): String {
        val clean = raw.trim()
        if (clean.length <= 4) return "***"
        return "***${clean.takeLast(4)}"
    }
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val extId = intent.getStringExtra("external_id") ?: return
            val total = intent.getIntExtra("parts_total", 1).coerceAtLeast(1)
            val now = monoMs()
            pruneStalePendingSmsParts(now)
            val failedNow = resultCode != Activity.RESULT_OK
            if (failedNow && pendingSmsFailed.putIfAbsent(extId, now) == null) {
                val err = when (resultCode) {
                    SmsManager.RESULT_ERROR_NO_SERVICE -> "NO_SERVICE"
                    SmsManager.RESULT_ERROR_RADIO_OFF -> "RADIO_OFF"
                    SmsManager.RESULT_ERROR_NULL_PDU -> "NULL_PDU"
                    SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "GENERIC_FAILURE"
                    else -> "SMS_ERR_$resultCode"
                }
                sendPeer("sms.status", JSONObject().apply {
                    put("external_id", extId)
                    put("status", "failed")
                    put("error_text", err)
                })
                emitLog("SMS send failed ($err)")
            }
            val tracker = pendingSmsParts.computeIfAbsent(extId) { PendingSmsTracker(AtomicInteger(total), now) }
            val left = tracker.remaining.decrementAndGet()
            if (left <= 0) {
                pendingSmsParts.remove(extId)
                if (pendingSmsFailed.remove(extId) == null && !failedNow) {
                    sendPeer("sms.status", JSONObject().apply {
                        put("external_id", extId)
                        put("status", "sent")
                    })
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        serviceStartedElapsedMs = android.os.SystemClock.elapsedRealtime()
        config = BridgeConfig(this)
        compat = ServerCompatController(
            context = this,
            config = config,
            scope = scope,
            isPeerOnline = { pcOnline },
            sendPeer = { type, payload -> sendPeer(type, payload) },
            emitLog = { emitLog(it) },
            readBatterySnapshot = {
                val b = readBatteryInfo()
                ServerCompatController.BatterySnapshotData(b.pct, b.plugged, b.activelyCharging, b)
            },
            buildTelemetry = { snap -> buildTelemetry(snap?.rawSnapshot as? BatterySnapshot) },
            chargeLimitProvider = { chargeLimit },
            applyWebRtcProfile = { profile, probe ->
                if (::webRtc.isInitialized) webRtc.applyAudioProfile(profile, probeLiveDiagOnNextCall = probe)
            },
            notifyAudioCompatChanged = { onAudioCompatChanged?.invoke() }
        )
        config.migrateLegacyVpsTokenIfNeeded()
        config.syncLegacyFieldsIntoProfiles(makeCurrentPrimary = false)
        clientSupportsSmsAck = config.clientSupportsSmsAck
        RootHelper.seedLearnedBatteryCalibration(config.detectedBatteryUnit, config.detectedBatteryPolarity)
        val currentBootCount = runCatching {
            android.provider.Settings.Global.getInt(contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
        }.getOrDefault(-1)
        chargeLimit = ChargeLimitController(
            isEnabled = { config.chargeLimitEnabled },
            setEnabledConfig = { config.chargeLimitEnabled = it },
            initialPaused = config.chargeLimitPausedState,
            initialMode = config.chargeLimitModeState,
            initialLastTarget = config.lastChargeTargetState,
            initialUnsupported = chargeLimitUnsupported,
            initialBootCount = config.chargeLimitBootCount,
            currentBootCount = currentBootCount,
            onBootCountChanged = { config.chargeLimitBootCount = it },
            persistState = { paused, mode, target ->
                config.chargeLimitPausedState = paused
                config.chargeLimitModeState = mode
                config.lastChargeTargetState = target
                lastChargeLimitPaused = paused
                lastChargeLimitMode = mode
            },
            onUnsupportedChanged = { chargeLimitUnsupported = it },
            setCharging = { enabled, skip, pref, mode ->
                RootHelper.setChargingEnabled(enabled, skip, pref, mode)
            },
            isDischargingNow = {
                RootHelper.isDischargingNow(
                    this,
                    chargeLimitPaused = chargeLimit.isPauseOrProbing,
                    profile = config.chargeControlProfile,
                    vbusWasPlugged = true
                )
            },
            restoreAllCharging = { RootHelper.restoreAllChargingNodes() },
            profileProvider = { config.chargeControlProfile },
            currentReadingProvider = {
                val r = RootHelper.readBatteryCurrentSnapshot(
                    this,
                    profile = config.chargeControlProfile,
                    chargeLimitPaused = chargeLimit.isPauseOrProbing
                )
                compat.persistBatteryCalibrationIfLearned(r)
                r.normalizedMa to r.flow
            },
            batteryStateProvider = {
                val b = readBatteryInfo()
                Triple(b.pct, b.plugged, b.activelyCharging)
            },
            onLog = { emitLog(it) }
        )
        lastChargeLimitPaused = chargeLimit.paused
        lastChargeLimitMode = chargeLimit.mode
        if (config.serviceEnabled) ServiceWatchdogReceiver.schedule(this)
        activeMode = config.mode
        activeProfileId = config.activeProfileId.ifBlank { activeMode }
        activeBearerToken = config.bearerToken
        loadCachedCfTurnFromConfig()
        clientOfflineSinceMs = monoMs()
        dualSim = DualSimManager(this)
        telephony = TelephonyController(this, dualSim)
        webRtc = WebRtcBridge(
            context = this,
            sendSignal = { type, payload ->
                if (type == "webrtc.ice" && SharedHelpers.shouldSkipIceCandidateForRelay(activeMode, payload.optString("candidate"))) {
                    return@WebRtcBridge
                }
                sendPeer(type, payload)
            },
            onLog = { emitLog(it) },
            onIceConnected = { cid -> scope.launch(rtcDispatcher) { handlePreConnectIceReady(cid) } },
            onAsyncClose = { task -> runCatching { rtcExecutor.execute(task) } },
            profileProvider = { config.serverAudioProfile },
            onCallReport = { report -> compat.onAudioCallReport(report) }
        )
        diagEcho = DiagEchoBridge.acquire(
            context = this,
            sendSignal = { type, payload ->
                if (type == "webrtc.ice" && SharedHelpers.shouldSkipIceCandidateForRelay(activeMode, payload.optString("candidate"))) {
                    return@acquire
                }
                sendPeer(type, payload)
            },
            onLog = { emitLog(it) },
            onIceConnected = { cid ->
                scope.launch {
                    cancelPreConnectTimer()
                    sendPeer("webrtc.ready", JSONObject().put("call_id", cid))
                    sendPeer("call.state", JSONObject().apply {
                        put("call_id", cid)
                        put("state", "active")
                        put("sim_slot", 0)
                        put("phone_mic_muted", true)
                    })
                    emitLog("Diag echo call active ($cid)")
                }
            }
        )
        otaReceiver = OtaDataChannelReceiver(
            context = this,
            sendSignal = { type, payload ->
                if (type == "ota.rtc_ice" && SharedHelpers.shouldSkipIceCandidateForRelay(activeMode, payload.optString("candidate"))) {
                    return@OtaDataChannelReceiver
                }
                sendPeer(type, payload)
            },
            onLog = { emitLog(it) }
        )

        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Starting Tone Server ($activeMode)..."))
        acquireLocks()

        BridgeInCallService.onCallEvent = { event, callId, slot, number, state ->
            // Real GSM call always preempts any running diagnostic echo test
            val prevDiagId = diagEcho.activeCallId
            if (prevDiagId != null) {
                cancelPreConnectTimer()
                sendPeer("call.state", JSONObject().apply {
                    put("call_id", prevDiagId)
                    put("state", "ended")
                })
                scope.launch(rtcDispatcher) { diagEcho.close() }
            }
            val carrier = dualSim.getCarrierNameForSlot(slot) ?: ""
            val subId = dualSim.getSubscriptionIdForSlot(slot) ?: -1
            if (event == "call.incoming") {
                if (activeMode == "cf") {
                    relayClient?.rotateIfBytesAtLeast(CfE2eWsClient.CF_ROTATE_PRECALL_BYTES)
                }
                maybeRequestRelayIceRefresh()
                val contactName = telephony.lookupContactName(number)
                sendPeer("call.incoming", JSONObject().apply {
                    put("call_id", callId)
                    put("sim_slot", slot)
                    put("subscription_id", subId)
                    put("carrier_name", carrier)
                    put("remote_number", number)
                    if (!contactName.isNullOrBlank()) put("contact_name", contactName)
                    put("routing_mode_used", config.routingMode)
                    put("phone_mic_muted", BridgeInCallService.phoneMicMuted)
                })
            } else {
                sendPeer("call.state", JSONObject().apply {
                    put("call_id", callId)
                    put("state", state)
                    put("sim_slot", slot)
                    if (number.isNotBlank()) put("remote_number", number)
                    put("phone_mic_muted", BridgeInCallService.phoneMicMuted)
                })
                if (state == "dialing" || state == "active") {
                    scope.launch(rtcDispatcher) { webRtc.rebindTelephonyAudio() }
                }
                if (state == "ended" || state == "rejected") {
                    if (pendingPreConnect?.callId == callId) {
                        pendingPreConnect = null
                        cancelPreConnectTimer()
                    }
                    scope.launch(rtcDispatcher) {
                        if (webRtc.activeCallId == null || callId == webRtc.activeCallId) {
                            webRtc.close()
                        }
                    }
                }
            }
        }

        lastTailscaleIp = BridgeConfig.detectTailscaleIp()
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                smsSentReceiver,
                IntentFilter("ru.gsmbridge.app.SMS_SENT"),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        registerNetworkWatcher()
        startActiveTransport(activeMode)
        startTelemetryLoop()
        startFailoverWatcher()
        startStabilityBootstrap()
        probeToneRelayBackupAsync()
        compat.probeAudioCompatAsync(applyIfNotExplicit = !config.hasExplicitServerAudioProfile)
        compat.probeChargeCompatAsync(applyIfNotExplicit = !config.hasExplicitChargeProfile)
    }

    private fun wantsTailscale(): Boolean =
        activeMode == "p2p" || config.getTransportProfiles().any {
            it.enabled && it.type == "p2p" && (it.addr.isNotBlank() || BridgeConfig.detectTailscaleIp() != null)
        }

    private fun probeToneRelayBackupAsync() {
        scope.launch {
            delay(3_000L)
            val hasEnabledMqtt = activeMode == "mqtt" ||
                config.getTransportProfiles().any { it.enabled && it.type == "mqtt" }
            if (!hasEnabledMqtt) return@launch
            val res = ru.gsmbridge.shared.MqttBrokerProbe.probe(config.mqttBrokerUrl)
            mqttProbeOk = res.ok
            mqttProbeMs = res.rttMs
            lastMqttProbeOk = res.ok
            lastMqttProbeMs = res.rttMs
            if (pcOnline) sendPeer("phone.telemetry", buildTelemetry())
        }
    }

    private fun startStabilityBootstrap() {
        whitelistJob?.cancel()
        whitelistJob = scope.launch {
            var firstPass = true
            while (isActive) {
                val (ok, detail) = ServerStabilityHelper.applyUniversalWhitelist()
                if (ok) emitLog("Stability whitelist applied") else emitLog("Stability whitelist: $detail")
                if (config.oemKillerDisabled) {
                    val (oemOk, oemMsg) = ServerStabilityHelper.setOemKillerDisabled(true)
                    emitLog("OEM killer disable: ok=$oemOk ($oemMsg)")
                }
                if (firstPass) {
                    firstPass = false
                    val (hookOk, hookMsg) = ServerStabilityHelper.installMagiskServiceHook()
                    emitLog("Boot hook: ok=$hookOk ($hookMsg)")
                    if (wantsTailscale()) {
                        val (vpnOk, vpnMsg) = ServerStabilityHelper.enableTailscaleAlwaysOnVpn()
                        emitLog("Tailscale always-on VPN: ok=$vpnOk ($vpnMsg)")
                    }
                    wakeTailscaleOnStartupIfNeeded()
                }
                delay(6 * 3600_000L)
            }
        }
    }

    private suspend fun wakeTailscaleOnStartupIfNeeded() {
        if (!wantsTailscale() || BridgeConfig.detectTailscaleIp() != null) return
        // Give Wi-Fi/LTE a short window to come up after device boot.
        var netReady = false
        for (waitStep in 1..6) {
            delay(5_000L)
            if (BridgeConfig.detectTailscaleIp() != null) return
            if (hasActiveInternet()) {
                netReady = true
                break
            }
        }
        if (!netReady) return
        for (attempt in 1..3) {
            if (BridgeConfig.detectTailscaleIp() != null) return
            val hard = attempt == 3
            emitLog("Startup Tailscale wake (attempt $attempt, hard=$hard)...")
            val (ok, detail) = ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = hard)
            emitLog("Startup Tailscale wake: ok=$ok ($detail)")
            for (poll in 1..4) {
                delay(2_000L)
                if (BridgeConfig.detectTailscaleIp() != null) {
                    emitLog("Startup Tailscale IP ready: ${BridgeConfig.detectTailscaleIp()}")
                    return
                }
            }
        }
    }

    private fun startActiveTransport(mode: String) {
        synchronized(transportLock) {
            startActiveTransportLocked(mode)
        }
    }

    private fun startActiveTransportLocked(mode: String) {
        if (!isRunning) return
        activeMode = mode
        activeBearerToken = config.bearerToken
        when (mode) {
            "p2p" -> startP2pServerLocked()
            "mqtt" -> startMqttServerLocked()
            "cf", "vps" -> startRelayServerLocked(mode)
            else -> startP2pServerLocked()
        }
        syncPassiveOfflineP2pLocked()
    }

    private fun stopCurrentTransport() {
        synchronized(transportLock) {
            stopCurrentTransportLocked()
        }
    }

    private fun stopNonP2pTransportsLocked() {
        mqttReconnectJob?.cancel()
        mqttReconnectJob = null
        mqttClient?.disconnect()
        mqttClient = null
        relayClient?.disconnect()
        relayClient = null
        dynamicIceServers = emptyList()
        activeRelayClientToken = ""
    }

    private fun stopProbeP2pLocked() {
        probeCleanupJob?.cancel()
        probeCleanupJob = null
        val srv = probeP2pServer
        probeP2pServer = null
        probeTargetProfile = null
        if (srv != null && srv !== p2pServer) {
            runCatching { srv.stop(400) }
        }
    }

    private fun stopStagingRelayLocked(disconnectAsync: Boolean = true) {
        val handle = stagingRelay ?: return
        stagingRelay = null
        handle.cancelled.set(true)
        handle.readyDeferred.complete(false to "cancelled")
        handle.clientArrivedDeferred.complete("")
        val closeRelay = handle.relayClient?.takeIf { it !== relayClient }
        val closeMqtt = handle.mqttClient?.takeIf { it !== mqttClient }
        if (closeRelay != null || closeMqtt != null) {
            if (disconnectAsync) {
                scope.launch {
                    runCatching { closeRelay?.disconnect() }
                    runCatching { closeMqtt?.disconnect() }
                }
            } else {
                runCatching { closeRelay?.disconnect() }
                runCatching { closeMqtt?.disconnect() }
            }
        }
    }

    private fun stopPassiveOfflineP2pLocked(stopAsync: Boolean = true) {
        val srv = passiveP2pServer ?: return
        passiveP2pServer = null
        if (srv !== p2pServer && srv !== probeP2pServer) {
            if (stopAsync) {
                scope.launch { runCatching { srv.stop(400) } }
            } else {
                runCatching { srv.stop(400) }
            }
        }
    }

    private fun syncPassiveOfflineP2pLocked() {
        val p2pProf = config.getTransportProfiles().firstOrNull { it.type == "p2p" }
        val secret = p2pProf?.e2eKey?.ifBlank { null } ?: config.bearerToken
        val tsIp = BridgeConfig.detectTailscaleIp()
        val wantPassive = shouldRunPassiveOfflineP2p(
            isRunning = isRunning,
            pcOnline = pcOnline,
            activeMode = activeMode,
            hasManagedSwitch = managedSwitchRollbackJob?.isActive == true,
            hasProbeP2p = probeP2pServer != null,
            hasRaceP2p = raceP2pPair != null,
            hasTailscaleIp = !tsIp.isNullOrBlank(),
            hasValidSecret = secret.isNotBlank(),
            inCall = BridgeInCallService.currentCall != null
        )
        if (!wantPassive) {
            stopPassiveOfflineP2pLocked()
            return
        }
        if (passiveP2pServer != null) return
        val now = monoMs()
        if (lastPassiveP2pFailMonoMs > 0L && (now - lastPassiveP2pFailMonoMs) < PASSIVE_P2P_RETRY_BACKOFF_MS) return
        val port = (p2pProf?.p2pPort ?: config.p2pPort).coerceIn(1024, 65534)
        var srvRef: P2pWsServer? = null
        val created = P2pWsServer(
            port = port,
            expectedToken = secret,
            onClientMessage = { type, payload ->
                val cur = srvRef ?: return@P2pWsServer
                val route = synchronized(transportLock) {
                    when {
                        p2pServer === cur && activeMode == "p2p" -> 1
                        passiveP2pServer === cur -> 2
                        else -> 0
                    }
                }
                when (route) {
                    1 -> {
                        if (!pcOnline) onClientPresenceChanged(true)
                        handlePeerMessage(type, payload)
                    }
                    2 -> promotePassiveP2p(cur, type, payload)
                }
            },
            onClientCountChange = { count ->
                val cur = srvRef ?: return@P2pWsServer
                val route = synchronized(transportLock) {
                    when {
                        p2pServer === cur && activeMode == "p2p" -> 1
                        passiveP2pServer === cur && count > 0 -> 2
                        else -> 0
                    }
                }
                when (route) {
                    1 -> handleActiveP2pCountChange(port, count)
                    2 -> promotePassiveP2p(cur, null, null)
                }
            },
            onLog = { msg ->
                val cur = srvRef
                if (cur != null && p2pServer === cur) emitLog(msg)
            },
            onPairRedeem = { candidate -> redeemPairSession(candidate, "p2p") },
            onStarted = {
                val cur = srvRef ?: return@P2pWsServer
                if (p2pServer === cur && activeMode == "p2p") {
                    wssConnected = true
                } else if (passiveP2pServer === cur) {
                    emitLog("Passive standby P2P listening on $tsIp:$port")
                }
            },
            onFatalError = { ex ->
                val cur = srvRef ?: return@P2pWsServer
                val wasPassive = synchronized(transportLock) {
                    if (passiveP2pServer === cur) {
                        passiveP2pServer = null
                        lastPassiveP2pFailMonoMs = monoMs()
                        true
                    } else false
                }
                if (wasPassive) {
                    emitLog("Passive standby P2P bind err (:$port): ${ex.message}")
                } else if (p2pServer === cur && activeMode == "p2p") {
                    wssConnected = false
                    emitLog("P2P WS fatal error: ${ex.message}")
                    if (isRunning) scheduleP2pRetry(cur)
                }
            }
        )
        srvRef = created
        passiveP2pServer = created
        scope.launch {
            runCatching {
                synchronized(transportLock) {
                    if (!isRunning || passiveP2pServer !== created) return@launch
                    created.start()
                }
            }.onFailure {
                synchronized(transportLock) {
                    if (passiveP2pServer === created) {
                        passiveP2pServer = null
                        lastPassiveP2pFailMonoMs = monoMs()
                    }
                }
                emitLog("Passive standby P2P start err: ${it.message}")
            }
        }
    }

    private fun promotePassiveP2p(srv: P2pWsServer, triggerType: String?, triggerPayload: JSONObject?) {
        var oldRelay: CfE2eWsClient? = null
        var oldMqtt: MqttE2eClient? = null
        var oldP2p: P2pWsServer? = null
        var winner: TransportProfile? = null
        var alreadyActive = false
        synchronized(transportLock) {
            if (!isRunning) return@synchronized
            if (p2pServer === srv && activeMode == "p2p") {
                alreadyActive = true
                return@synchronized
            }
            if (passiveP2pServer !== srv) return@synchronized
            if (pcOnline) {
                stopPassiveOfflineP2pLocked()
                return@synchronized
            }
            passiveP2pServer = null
            oldRelay = relayClient
            oldMqtt = mqttClient
            oldP2p = p2pServer?.takeIf { it !== srv }
            relayClient = null
            mqttClient = null
            dynamicIceServers = emptyList()
            activeRelayClientToken = ""
            stopOfflineRaceLocked(resetCollapsed = true)
            stopStagingRelayLocked()
            stopProbeP2pLocked()
            mqttReconnectJob?.cancel(); mqttReconnectJob = null
            p2pRetryJob?.cancel(); p2pRetryJob = null
            managedSwitchRollbackJob?.cancel(); managedSwitchRollbackJob = null
            pendingSwitchRollbackProfile = null
            pendingSwitchTargetId = null
            pendingSwitchP2pReady = false

            val saved = config.getTransportProfiles()
            val existing = saved.firstOrNull { it.type == "p2p" }
            val tsIp = BridgeConfig.detectTailscaleIp()
            val bindPort = srv.port
            val resolvedAddr = if (tsIp != null) "$tsIp:$bindPort" else existing?.addr.orEmpty()
            val promotedProfile = (existing ?: TransportProfile(
                id = "p2p",
                type = "p2p",
                priority = saved.size,
                p2pPort = bindPort,
                e2eKey = config.bearerToken
            )).copy(
                enabled = true,
                addr = resolvedAddr,
                p2pPort = bindPort,
                e2eKey = existing?.e2eKey?.ifBlank { config.bearerToken } ?: config.bearerToken
            )
            config.upsertProfile(promotedProfile)
            config.applyProfile(promotedProfile)
            winner = promotedProfile

            p2pServer = srv
            activeMode = "p2p"
            activeProfileId = promotedProfile.id
            activeBearerToken = config.bearerToken
            wssConnected = true
            lastClientCount = 1
            raceCollapsedAtMonoMs = 0L
            onClientPresenceChanged(true)
            updateServer?.stop()
            updateServer = BridgeUpdateServer(this, bindPort + 1, config.bearerToken) { emitLog(it) }.also { it.start() }
            stunServer?.stop()
            stunServer = P2pStunServer(bindPort) { emitLog(it) }.also { it.start() }
            updateNotification(getString(R.string.notif_p2p_clients, bindPort, 1))
        }
        if (alreadyActive) {
            if (triggerType != null && triggerPayload != null) handlePeerMessage(triggerType, triggerPayload)
            return
        }
        val promoted = winner ?: return
        emitLog("Passive standby P2P promoted -> ${promoted.displayTitle()} (:${promoted.p2pPort})")
        sendPeer("phone.welcome", buildPhoneWelcome())
        sendPeer("phone.telemetry", buildTelemetry())
        scope.launch { flushPendingSms() }
        if (triggerType != null && triggerPayload != null) {
            handlePeerMessage(triggerType, triggerPayload)
        }
        scope.launch {
            delay(150L)
            runCatching { oldRelay?.disconnect() }
            runCatching { oldMqtt?.disconnect() }
            runCatching { oldP2p?.stop(400) }
        }
    }

    private fun stopCurrentTransportLocked(preserveRacePause: Boolean = false) {
        stopOfflineRaceLocked(resetCollapsed = !preserveRacePause)
        stopStagingRelayLocked(disconnectAsync = isRunning)
        stopProbeP2pLocked()
        stopPassiveOfflineP2pLocked(stopAsync = isRunning)
        stopNonP2pTransportsLocked()
        p2pRetryJob?.cancel()
        p2pRetryJob = null
        updateServer?.stop()
        updateServer = null
        stunServer?.stop()
        stunServer = null
        runCatching { p2pServer?.stop(400) }
        p2pServer = null
        wssConnected = false
        pcOnline = false
        lastClientCount = 0
    }

    private fun recordServerChannelHealth(type: String, ok: Boolean) {
        if (type != "cf" && type != "vps") return
        serverChannelHealth[type] = ok
        serverChannelHealthCheckedMonoMs[type] = monoMs()
    }

    private fun maybeProbeBackupServerChannelsAsync() {
        if (!isRunning || !pcOnline || BridgeInCallService.currentCall != null) return
        val now = monoMs()
        val candidates = config.getTransportProfiles().filter { prof ->
            prof.enabled && (prof.type == "cf" || prof.type == "vps") &&
                prof.id != activeProfileId && prof.isValidForServer() &&
                (now - (serverChannelHealthCheckedMonoMs[prof.type] ?: 0L)) >= 5 * 60_000L
        }
        if (candidates.isEmpty() || !serverChannelHealthProbing.compareAndSet(false, true)) return
        scope.launch {
            try {
                for (prof in candidates) {
                    if (!isRunning) break
                    val res = ChannelProbes.probeHttpHealth(prof.addr, timeoutMs = 4_000L)
                    recordServerChannelHealth(prof.type, res.ok)
                }
            } finally {
                serverChannelHealthProbing.set(false)
            }
        }
    }

    private fun stopOfflineRaceLocked(resetCollapsed: Boolean = false) {
        val relays = raceRelayClients.values.map { it.second }.toList()
        raceRelayClients.clear()
        val mqtt = raceMqttPair?.second
        raceMqttPair = null
        val p2p = raceP2pPair?.second
        raceP2pPair = null
        raceRelayClientTokens.clear()
        raceIceServers.clear()
        raceStartedMonoMs = 0L
        if (resetCollapsed) raceCollapsedAtMonoMs = 0L
        if (relays.isNotEmpty() || mqtt != null || p2p != null) {
            if (isRunning) {
                scope.launch {
                    relays.forEach { runCatching { it.disconnect() } }
                    runCatching { mqtt?.disconnect() }
                    runCatching { p2p?.stop(400) }
                }
            } else {
                relays.forEach { runCatching { it.disconnect() } }
                runCatching { mqtt?.disconnect() }
                runCatching { p2p?.stop(400) }
            }
        }
    }

    private fun startOfflineRaceLocked(candidates: List<TransportProfile>) {
        if (!isRunning || raceStartedMonoMs > 0L) return
        val standby = candidates.filter { it.id != activeProfileId && !(it.type == "p2p" && activeMode == "p2p") }
        if (standby.isEmpty()) return
        raceStartedMonoMs = monoMs()
        raceCollapsedAtMonoMs = 0L
        val startedLabels = mutableListOf<String>()
        var startedExtraTransport = false
        for (prof in standby) {
            when (prof.type) {
                "cf", "vps" -> {
                    val mode = prof.type
                    val label = if (mode == "vps") "VPS" else "Cloudflare"
                    var c: CfE2eWsClient? = null
                    val created = CfE2eWsClient(
                        config = config,
                        mode = mode,
                        profile = prof,
                        onControl = { type, p ->
                            val cur = c ?: return@CfE2eWsClient
                            if (relayClient === cur) {
                                handleActiveRelayControl(mode, label, type, p)
                            } else if (raceRelayClients[prof.id]?.second === cur) {
                                if (type == "relay.welcome") {
                                    val ct = p.optString("client_token").trim()
                                    if (ct.isNotBlank()) raceRelayClientTokens[prof.id] = ct
                                    p.optJSONArray("ice_servers")?.let { raceIceServers[prof.id] = it }
                                    if (p.optBoolean("pc_online", false)) {
                                        cur.send("phone.telemetry", buildTelemetry())
                                    }
                                } else if (type == "relay.presence" && p.optBoolean("online", false)) {
                                    cur.send("phone.telemetry", buildTelemetry())
                                }
                            }
                        },
                        onMessage = { type, payload ->
                            val cur = c ?: return@CfE2eWsClient
                            if (relayClient === cur) {
                                handleActiveRelayMessage(type, payload)
                            } else if (raceRelayClients[prof.id]?.second === cur) {
                                promoteOfflineRaceWinner(prof, type, payload)
                            }
                        },
                        onStateChange = { connected, detail ->
                            val cur = c ?: return@CfE2eWsClient
                            recordServerChannelHealth(mode, connected)
                            if (relayClient === cur) {
                                handleActiveRelayState(mode, label, cur, connected, detail)
                            } else if (raceRelayClients[prof.id]?.second === cur) {
                                if (connected) emitLog("[Race] $detail")
                            }
                        },
                        onLog = { msg ->
                            val cur = c
                            if (cur != null && relayClient === cur) emitLog(msg)
                        }
                    )
                    c = created
                    raceRelayClients[prof.id] = prof to created
                    created.connect()
                    startedLabels.add(prof.displayTitle())
                    startedExtraTransport = true
                }
                "mqtt" -> {
                    if (mqttClient == null && raceMqttPair == null) {
                        var c: MqttE2eClient? = null
                        val created = MqttE2eClient(
                            role = "server",
                            secret = prof.e2eKey.ifBlank { config.bearerToken },
                            customBrokerUrl = prof.mqttBrokerUrl,
                            initialBrokerIdx = config.lastWorkingMqttBrokerIdx,
                            onBrokerConfirmed = { idx -> config.lastWorkingMqttBrokerIdx = idx },
                            onMessage = { type, payload ->
                                val cur = c ?: return@MqttE2eClient
                                if (mqttClient === cur) {
                                    handleActiveMqttMessage(type, payload)
                                } else if (raceMqttPair?.second === cur) {
                                    promoteOfflineRaceWinner(prof, type, payload)
                                }
                            },
                            onStateChange = { connected, detail ->
                                val cur = c ?: return@MqttE2eClient
                                if (mqttClient === cur) {
                                    handleActiveMqttState(connected, detail)
                                } else if (raceMqttPair?.second === cur && connected) {
                                    emitLog("[Race] $detail")
                                    cur.send("phone.telemetry", buildTelemetry())
                                }
                            },
                            onLog = { msg ->
                                val cur = c
                                if (cur != null && mqttClient === cur) emitLog(msg)
                            }
                        )
                        c = created
                        raceMqttPair = prof to created
                        created.connect()
                        startedLabels.add(prof.displayTitle())
                        startedExtraTransport = true
                    }
                }
                "p2p" -> {
                    if (passiveP2pServer != null) {
                        startedLabels.add("${prof.displayTitle()} (standby)")
                    } else if (p2pServer == null && probeP2pServer == null && raceP2pPair == null &&
                        BridgeConfig.detectTailscaleIp() != null
                    ) {
                        var srv: P2pWsServer? = null
                        val created = P2pWsServer(
                            port = prof.p2pPort,
                            expectedToken = prof.e2eKey.ifBlank { config.bearerToken },
                            onClientMessage = { type, payload ->
                                val cur = srv ?: return@P2pWsServer
                                if (p2pServer === cur) {
                                    if (!pcOnline) onClientPresenceChanged(true)
                                    handlePeerMessage(type, payload)
                                } else if (raceP2pPair?.second === cur) {
                                    promoteOfflineRaceWinner(prof, type, payload)
                                }
                            },
                            onClientCountChange = { count ->
                                val cur = srv ?: return@P2pWsServer
                                if (p2pServer === cur && activeMode == "p2p") {
                                    handleActiveP2pCountChange(prof.p2pPort, count)
                                } else if (raceP2pPair?.second === cur && count > 0) {
                                    promoteOfflineRaceWinner(prof, null, null)
                                }
                            },
                            onLog = { msg ->
                                val cur = srv
                                if (cur != null && p2pServer === cur) emitLog(msg)
                            },
                            onPairRedeem = { candidate -> redeemPairSession(candidate, "p2p") },
                            onStarted = {
                                val cur = srv ?: return@P2pWsServer
                                if (p2pServer === cur && activeMode == "p2p") wssConnected = true
                            },
                            onFatalError = { ex ->
                                val cur = srv ?: return@P2pWsServer
                                if (p2pServer === cur && activeMode == "p2p") {
                                    wssConnected = false
                                    emitLog("P2P WS fatal error: ${ex.message}")
                                    if (isRunning) scheduleP2pRetry(cur)
                                }
                            }
                        )
                        srv = created
                        raceP2pPair = prof to created
                        scope.launch {
                            runCatching {
                                synchronized(transportLock) {
                                    if (!isRunning || raceP2pPair?.second !== created) return@launch
                                    created.start()
                                }
                            }.onFailure { emitLog("[Race] P2P start err: ${it.message}") }
                        }
                        startedLabels.add(prof.displayTitle())
                        startedExtraTransport = true
                    }
                }
            }
        }
        if (!startedExtraTransport) {
            raceStartedMonoMs = 0L
        } else {
            emitLog("Offline race started: standing by on [${startedLabels.joinToString(", ")}]")
        }
    }

    private fun promoteOfflineRaceWinner(
        winner: TransportProfile,
        triggerType: String?,
        triggerPayload: JSONObject?
    ) {
        val losersRelays = mutableListOf<CfE2eWsClient>()
        var loserMqtt: MqttE2eClient? = null
        var loserP2p: P2pWsServer? = null
        var promoted = false
        synchronized(transportLock) {
            if (!isRunning || raceStartedMonoMs == 0L) return@synchronized
            val winRelay = if (winner.type == "cf" || winner.type == "vps") {
                raceRelayClients.remove(winner.id)?.second ?: return@synchronized
            } else null
            val winMqtt = if (winner.type == "mqtt") {
                val pair = raceMqttPair?.takeIf { it.first.id == winner.id } ?: return@synchronized
                raceMqttPair = null
                pair.second
            } else null
            val winP2p = if (winner.type == "p2p") {
                val pair = raceP2pPair?.takeIf { it.first.id == winner.id } ?: return@synchronized
                raceP2pPair = null
                pair.second
            } else null

            // Collect previous active + losing race transports to close outside transportLock
            relayClient?.let { losersRelays.add(it) }
            mqttClient?.let { loserMqtt = it }
            p2pServer?.let { loserP2p = it }
            raceRelayClients.values.forEach { losersRelays.add(it.second) }
            raceRelayClients.clear()
            raceMqttPair?.second?.let { oldRaceMqtt ->
                val prev = loserMqtt
                if (prev != null) scope.launch { runCatching { prev.disconnect() } }
                loserMqtt = oldRaceMqtt
            }
            raceMqttPair = null
            raceP2pPair?.second?.let { oldRaceP2p ->
                val prev = loserP2p
                if (prev != null) scope.launch { runCatching { prev.stop(400) } }
                loserP2p = oldRaceP2p
            }
            raceP2pPair = null

            val winClientTok = raceRelayClientTokens.remove(winner.id).orEmpty()
            raceRelayClientTokens.clear()
            val winIceServers = raceIceServers.remove(winner.id)
            raceIceServers.clear()
            mqttReconnectJob?.cancel(); mqttReconnectJob = null
            p2pRetryJob?.cancel(); p2pRetryJob = null
            stopStagingRelayLocked()
            stopProbeP2pLocked()
            stopPassiveOfflineP2pLocked()

            relayClient = winRelay
            mqttClient = winMqtt
            p2pServer = winP2p
            if (winP2p == null) {
                updateServer?.stop(); updateServer = null
                stunServer?.stop(); stunServer = null
                lastClientCount = 0
            } else {
                updateServer?.stop()
                updateServer = BridgeUpdateServer(this, winner.p2pPort + 1, winner.e2eKey.ifBlank { config.bearerToken }) { emitLog(it) }.also { it.start() }
                stunServer?.stop()
                stunServer = P2pStunServer(winner.p2pPort) { emitLog(it) }.also { it.start() }
                lastClientCount = 1
            }

            val enabledWinner = winner.copy(
                enabled = true,
                relayClientToken = winClientTok.ifBlank { winner.relayClientToken }
            )
            config.upsertProfile(enabledWinner)
            config.applyProfile(enabledWinner)
            activeMode = enabledWinner.type
            activeProfileId = enabledWinner.id
            activeBearerToken = config.bearerToken
            activeRelayClientToken = winClientTok
            dynamicIceServers = emptyList()
            winIceServers?.let { parseIceServers(it) }
            when (enabledWinner.type) {
                "cf" -> {
                    activeCfWorkerUrl = config.cfWorkerUrl
                    activeCfPhoneToken = config.cfPhoneToken
                }
                "vps" -> {
                    activeVpsUrl = config.serverBaseUrl
                    activeVpsPhoneToken = config.vpsPhoneToken
                }
                "mqtt" -> activeMqttBrokerUrl = config.mqttBrokerUrl
            }

            raceStartedMonoMs = 0L
            raceCollapsedAtMonoMs = 0L
            wssConnected = true
            lastRelayClientSeenMs = monoMs()
            lastMqttClientSeenMs = monoMs()
            onClientPresenceChanged(true)
            val notifText = when (enabledWinner.type) {
                "p2p" -> getString(R.string.notif_p2p_clients, enabledWinner.p2pPort, 1)
                "mqtt" -> getString(R.string.notif_relay_online, getString(R.string.mode_mqtt))
                "vps" -> getString(R.string.notif_relay_online, getString(R.string.mode_vps))
                else -> getString(R.string.notif_relay_online, getString(R.string.mode_cf))
            }
            updateNotification(notifText)
            promoted = true
        }
        if (!promoted) return
        emitLog("Offline race winner -> ${winner.displayTitle()} (${winner.type})")
        sendPeer("phone.welcome", buildPhoneWelcome())
        sendPeer("phone.telemetry", buildTelemetry())
        scope.launch { flushPendingSms() }
        if (triggerType != null && triggerPayload != null) {
            handlePeerMessage(triggerType, triggerPayload)
        }
        scope.launch {
            delay(150L)
            losersRelays.forEach { runCatching { it.disconnect() } }
            runCatching { loserMqtt?.disconnect() }
            runCatching { loserP2p?.stop(400) }
        }
    }

    private fun switchActiveProfile(profile: TransportProfile, preserveRacePause: Boolean = false) {
        synchronized(transportLock) {
            if (!isRunning) return
            emitLog("Transport -> ${profile.displayTitle()} (${profile.type})")
            stopCurrentTransportLocked(preserveRacePause = preserveRacePause)
            config.applyProfile(profile)
            activeProfileId = profile.id
            startActiveTransportLocked(profile.type)
        }
    }

    private fun reloadTransportFromConfig() {
        if (!isRunning) return
        cancelPairSession()
        synchronized(transportLock) {
            if (!isRunning) return
            managedSwitchRollbackJob?.cancel()
            managedSwitchRollbackJob = null
            pendingSwitchRollbackProfile = null
            pendingSwitchTargetId = null
            pendingSwitchP2pReady = false
            stopCurrentTransportLocked()
            config.syncLegacyFieldsIntoProfiles(makeCurrentPrimary = false)
            activeMode = config.mode
            activeProfileId = config.activeProfileId.ifBlank { activeMode }
            activeBearerToken = config.bearerToken
            clientOfflineSinceMs = monoMs()
            emitLog("Reloaded transport from config ($activeMode)")
            startActiveTransportLocked(activeMode)
        }
    }

    private fun confirmPendingTransportSwitch(reason: String) {
        val targetId = pendingSwitchTargetId
        if (pendingSwitchRollbackProfile != null && (targetId == null || activeProfileId == targetId)) {
            managedSwitchRollbackJob?.cancel()
            managedSwitchRollbackJob = null
            pendingSwitchRollbackProfile = null
            pendingSwitchTargetId = null
            pendingSwitchP2pReady = false
            emitLog("Transport switch confirmed ($reason) on $activeProfileId")
        }
    }

    private fun onClientPresenceChanged(online: Boolean) {
        pcOnline = online
        if (online) {
            clientOfflineSinceMs = 0L
            raceCollapsedAtMonoMs = 0L
            synchronized(transportLock) {
                if (raceStartedMonoMs > 0L) {
                    emitLog("Offline race stopped — active channel ($activeMode) recovered")
                    stopOfflineRaceLocked(resetCollapsed = true)
                }
                if (passiveP2pServer != null && activeMode != "p2p") {
                    emitLog("Passive standby P2P closed — client connected on $activeMode")
                    stopPassiveOfflineP2pLocked()
                }
            }
        } else {
            if (clientOfflineSinceMs == 0L) clientOfflineSinceMs = monoMs()
            synchronized(transportLock) {
                syncPassiveOfflineP2pLocked()
            }
        }
    }

    private fun startFailoverWatcher() {
        failoverWatchJob?.cancel()
        failoverWatchJob = scope.launch {
            var mqttBeaconTick = 0
            var mqttWaitingSinceMs = 0L
            var lastMqttBrokerStepMs = 0L
            var raceMqttBeaconTick = 0
            var raceMqttWaitingSinceMs = 0L
            var lastRaceMqttStepMs = 0L
            while (isActive) {
                delay(2_000L)
                if (!isRunning || managedSwitchRollbackJob?.isActive == true || pairExpiryJob?.isActive == true) continue
                // If Tailscale TUN vanished while P2P was active, drop stale client presence immediately
                // so Server starts Offline Parallel Race without waiting 6s.
                val serverTailscaleDropped = activeMode == "p2p" && BridgeConfig.detectTailscaleIp() == null
                if (serverTailscaleDropped && pcOnline) {
                    emitLog("Tailscale interface down — marking P2P offline for failover")
                    onClientPresenceChanged(false)
                }
                if (pcOnline) {
                    mqttBeaconTick = 0
                    mqttWaitingSinceMs = 0L
                    raceMqttBeaconTick = 0
                    raceMqttWaitingSinceMs = 0L
                    maybeProbeBackupServerChannelsAsync()
                    continue
                }
                // Keep passive local Tailscale P2P (:8765) listening whenever offline and Tailscale IP + secret exist.
                synchronized(transportLock) { syncPassiveOfflineP2pLocked() }
                // While waiting for Client on Tone Relay (E2E), broadcast a telemetry beacon every 4s
                // and step to the next fallback MQTT broker after 20s to heal EMQX/HiveMQ split-brain.
                if (activeMode == "mqtt" && wssConnected) {
                    val monoNowMqtt = monoMs()
                    if (mqttWaitingSinceMs == 0L) mqttWaitingSinceMs = monoNowMqtt
                    mqttBeaconTick++
                    if (mqttBeaconTick % 2 == 0) {
                        sendPeer("phone.telemetry", buildTelemetry())
                    }
                    if (monoNowMqtt - mqttWaitingSinceMs >= 20_000L &&
                        (lastMqttBrokerStepMs == 0L || monoNowMqtt - lastMqttBrokerStepMs >= 25_000L)
                    ) {
                        lastMqttBrokerStepMs = monoNowMqtt
                        if (mqttClient?.stepFallbackBroker() == true) {
                            mqttWaitingSinceMs = 0L
                            emitLog("Tone Relay: stepping fallback broker (waiting for client >20s)")
                        }
                    }
                } else {
                    mqttBeaconTick = 0
                    mqttWaitingSinceMs = 0L
                }
                // Keep background race Tone Relay visible to a freshly reset Client even across EMQX/HiveMQ brokers.
                val raceMqtt = synchronized(transportLock) { raceMqttPair?.second }
                if (raceStartedMonoMs > 0L && raceMqtt?.isConnected == true) {
                    val monoNowRace = monoMs()
                    if (raceMqttWaitingSinceMs == 0L) raceMqttWaitingSinceMs = monoNowRace
                    raceMqttBeaconTick++
                    if (raceMqttBeaconTick % 3 == 0) {
                        raceMqtt.send("phone.telemetry", buildTelemetry())
                    }
                    if (monoNowRace - raceMqttWaitingSinceMs >= 24_000L &&
                        (lastRaceMqttStepMs == 0L || monoNowRace - lastRaceMqttStepMs >= 30_000L)
                    ) {
                        lastRaceMqttStepMs = monoNowRace
                        if (raceMqtt.stepFallbackBroker()) {
                            raceMqttWaitingSinceMs = 0L
                            emitLog("[Race] Tone Relay: stepping fallback broker")
                        }
                    }
                } else {
                    raceMqttBeaconTick = 0
                    raceMqttWaitingSinceMs = 0L
                }
                if (BridgeInCallService.currentCall != null) continue
                val savedProfiles = config.getTransportProfiles()
                val enabled = savedProfiles.filter { it.enabled && it.isValidForServer() }
                val candidates = collectOfflineRaceCandidates(
                    savedProfiles = savedProfiles,
                    fallbackE2eKey = config.bearerToken,
                    mqttBrokerUrl = config.mqttBrokerUrl,
                    turnUrl = config.turnUrl,
                    turnUser = config.turnUser,
                    turnPass = config.turnPass,
                    p2pPort = config.p2pPort,
                    tailscaleIp = BridgeConfig.detectTailscaleIp()
                )
                val standbyCount = candidates.count {
                    it.id != activeProfileId && !(it.type == "p2p" && (activeMode == "p2p" || passiveP2pServer != null))
                }
                val monoNow = monoMs()
                if (clientOfflineSinceMs == 0L) clientOfflineSinceMs = monoNow
                val offlineDurationMs = (monoNow - clientOfflineSinceMs).coerceAtLeast(0L)
                val raceActive = raceStartedMonoMs > 0L
                val raceDurationMs = if (raceActive) (monoNow - raceStartedMonoMs).coerceAtLeast(0L) else 0L
                val raceInIdlePause = raceCollapsedAtMonoMs > 0L
                val racePausedDurationMs = if (raceInIdlePause) (monoNow - raceCollapsedAtMonoMs).coerceAtLeast(0L) else 0L
                when (
                    decideOfflineRaceAction(
                        pcOnline = pcOnline,
                        standbyCount = standbyCount,
                        offlineDurationMs = offlineDurationMs,
                        raceActive = raceActive,
                        raceDurationMs = raceDurationMs,
                        raceInIdlePause = raceInIdlePause,
                        racePausedDurationMs = racePausedDurationMs,
                        forceImmediate = serverTailscaleDropped && !raceInIdlePause
                    )
                ) {
                    OfflineRaceDecision.START_RACE -> {
                        synchronized(transportLock) {
                            if (isRunning && !pcOnline && raceStartedMonoMs == 0L) {
                                startOfflineRaceLocked(candidates)
                            }
                        }
                    }
                    OfflineRaceDecision.COLLAPSE_TO_STANDBY -> {
                        synchronized(transportLock) {
                            if (isRunning && raceStartedMonoMs > 0L) {
                                emitLog("Offline race paused after 3m — 60s standby before re-arm")
                                stopOfflineRaceLocked(resetCollapsed = false)
                                raceCollapsedAtMonoMs = monoNow
                            }
                        }
                    }
                    OfflineRaceDecision.FALLBACK_UTC_SLOT -> {
                        if (enabled.size > 1) {
                            val utcNow = System.currentTimeMillis()
                            val target = FailoverScheduler.pickFailoverProfile(
                                enabledProfiles = enabled,
                                currentProfileId = activeProfileId,
                                disconnectedSinceMs = utcNow - offlineDurationMs,
                                nowMs = utcNow
                            )
                            if (target != null && target.id != activeProfileId) {
                                emitLog("Standby failover slot -> ${target.displayTitle()}")
                                switchActiveProfile(target, preserveRacePause = true)
                            }
                        }
                    }
                    OfflineRaceDecision.NONE -> {}
                }
            }
        }
    }

    private fun startPreConnectTimer(callId: String, isDiag: Boolean) {
        preConnectExpireJob?.cancel()
        preConnectExpireJob = scope.launch {
            delay(PRE_CONNECT_TTL_MS)
            if (isDiag) {
                if (diagEcho.activeCallId == callId) {
                    emitLog("Diag WebRTC ICE timeout (${PRE_CONNECT_TTL_MS / 1000}s) — closing ($callId)")
                    scope.launch(rtcDispatcher) {
                        if (diagEcho.activeCallId == callId) diagEcho.close()
                    }
                    sendPeer("call.state", JSONObject().apply {
                        put("call_id", callId)
                        put("state", "ended")
                    })
                }
            } else {
                if (pendingPreConnect?.callId == callId) {
                    emitLog("Pre-connect ICE timeout (${PRE_CONNECT_TTL_MS / 1000}s) — cancelling ($callId)")
                    pendingPreConnect = null
                    BridgeInCallService.clearPendingOutgoingCallId()
                    scope.launch(rtcDispatcher) {
                        if (webRtc.activeCallId == callId) webRtc.close()
                    }
                }
            }
        }
    }

    private fun cancelPreConnectTimer() {
        preConnectExpireJob?.cancel()
        preConnectExpireJob = null
    }

    private fun bufferPreOfferIce(callId: String, candidate: String, sdpMid: String?, mLineIndex: Int) {
        if (callId.isBlank()) return
        val now = monoMs()
        synchronized(preOfferIceLock) {
            val iter = preOfferIce.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value.createdMonoMs > PRE_OFFER_ICE_TTL_MS) iter.remove()
            }
            var bucket = preOfferIce[callId]
            if (bucket == null) {
                while (preOfferIce.size >= PRE_OFFER_ICE_MAX_CALLS) {
                    val oldest = preOfferIce.entries.iterator()
                    if (oldest.hasNext()) { oldest.next(); oldest.remove() } else break
                }
                bucket = BufferedIceBucket(now, mutableListOf())
                preOfferIce[callId] = bucket
            }
            if (bucket.items.size < PRE_OFFER_ICE_MAX_PER_CALL) {
                bucket.items.add(BufferedIce(candidate, sdpMid, mLineIndex))
            }
        }
    }

    private fun drainPreOfferIce(callId: String): List<BufferedIce> {
        if (callId.isBlank()) return emptyList()
        val now = monoMs()
        synchronized(preOfferIceLock) {
            val iter = preOfferIce.entries.iterator()
            while (iter.hasNext()) {
                if (now - iter.next().value.createdMonoMs > PRE_OFFER_ICE_TTL_MS) iter.remove()
            }
            return preOfferIce.remove(callId)?.items ?: emptyList()
        }
    }

    private fun handlePreConnectIceReady(callId: String) {
        cancelPreConnectTimer()
        sendPeer("webrtc.ready", JSONObject().put("call_id", callId))
        val pending = pendingPreConnect?.takeIf { it.callId == callId } ?: return
        pendingPreConnect = null
        when (pending.intent) {
            "answer" -> {
                emitLog("Pre-connect ICE ready -> answering GSM call")
                BridgeInCallService.instance?.answerCurrent(pending.callId)
            }
            "dial" -> {
                emitLog("Pre-connect ICE ready -> dialing SIM ${pending.simSlot + 1} ${maskPhone(pending.number)}")
                BridgeInCallService.setPendingOutgoingCall(callId, pending.simSlot)
                val ok = telephony.placeCall(pending.number, pending.simSlot)
                if (!ok) {
                    BridgeInCallService.clearPendingOutgoingCallId()
                    webRtc.close()
                    sendPeer("call.state", JSONObject().apply {
                        put("call_id", callId)
                        put("state", "failed")
                        put("sim_slot", pending.simSlot)
                        put("remote_number", pending.number)
                    })
                }
            }
        }
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkChanged("network available")
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = onNetworkChanged("IP changed")
            override fun onLost(network: Network) = onNetworkChanged("network lost")
        }
        networkCallback = cb
        runCatching {
            cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
        }.onFailure {
            networkCallback = null
            emitLog("NetworkCallback err: ${it.message}")
        }
    }

    private fun onNetworkChanged(reason: String) {
        val newIp = BridgeConfig.detectTailscaleIp()
        if (newIp != lastTailscaleIp) {
            emitLog("Network ($reason): IP ${lastTailscaleIp ?: "—"} -> ${newIp ?: "—"}")
            lastTailscaleIp = newIp
            if (activeMode == "p2p") {
                val label = if (lastClientCount > 0) "P2P ${newIp ?: "—"}:${config.p2pPort} | clients: $lastClientCount"
                else "P2P listening ${newIp ?: "IP not found"}:${config.p2pPort}"
                updateNotification(label)
            } else if (!pcOnline) {
                synchronized(transportLock) { syncPassiveOfflineP2pLocked() }
            }
        }
        if ((activeMode == "vps" || activeMode == "cf") && relayClient?.hasActiveSocket() != true && relayClient?.shouldReconnect() == true) {
            scheduleMqttReconnect()
        } else if (activeMode == "mqtt" && mqttClient?.hasActiveSocket() != true) {
            scheduleMqttReconnect()
        }
    }

    private fun buildPhoneWelcome(): JSONObject = JSONObject().apply {
        put("settings", settingsJson())
        put("pc_online", true)
        put("phone_online", true)
        put("relay_ota_v", 2)
        BridgeInCallService.currentCallId?.let { put("active_call_id", it) }
        put("profiles", config.profilesJsonForClient(activeRelayClientToken))
        put("turn_profiles", JSONArray(TurnProfile.encodeList(config.getTurnProfiles())))
        put("sms_ack_v", 1)
        put("mqtt_backup_key", config.bearerToken)
        put("device_model", formatDeviceModel(Build.MODEL, Build.DEVICE, Build.MANUFACTURER))
        put("priv_audio_ready", SetupActivity.hasPrivAppAudioPerms(this@BridgeService))
    }

    private fun scheduleP2pRetry(failedSrv: P2pWsServer) {
        p2pRetryJob?.cancel()
        p2pRetryJob = scope.launch {
            delay(RECONNECT_DELAY_MS)
            synchronized(transportLock) {
                if (!isRunning || activeMode != "p2p" || p2pServer !== failedSrv) return@synchronized
                emitLog("P2P WS retrying bind on port ${config.p2pPort}...")
                runCatching { failedSrv.stop(400) }
                p2pServer = null
                startP2pServerLocked()
            }
        }
    }

    private fun handleActiveP2pCountChange(port: Int, count: Int) {
        val prevCount = lastClientCount
        lastClientCount = count
        onClientPresenceChanged(count > 0)
        updateNotification(getString(R.string.notif_p2p_clients, port, count))
        if (count > prevCount) {
            confirmPendingTransportSwitch("p2p")
            sendPeer("phone.welcome", buildPhoneWelcome())
            sendPeer("phone.telemetry", buildTelemetry())
            scope.launch { flushPendingSms() }
        }
    }

    private fun createP2pServer(
        port: Int,
        token: String
    ): P2pWsServer {
        var srv: P2pWsServer? = null
        val created = P2pWsServer(
            port = port,
            expectedToken = token,
            onClientMessage = { type, payload ->
                if (srv == null || p2pServer !== srv) return@P2pWsServer
                if (!pcOnline) onClientPresenceChanged(true)
                handlePeerMessage(type, payload)
            },
            onClientCountChange = { count ->
                if (srv == null || p2pServer !== srv || activeMode != "p2p") return@P2pWsServer
                handleActiveP2pCountChange(port, count)
            },
            onLog = { emitLog(it) },
            onPairRedeem = { candidate -> redeemPairSession(candidate, "p2p") },
            onStarted = {
                if (srv == null || p2pServer !== srv) return@P2pWsServer
                if (activeMode == "p2p") wssConnected = true
            },
            onFatalError = { ex ->
                val cur = srv
                if (cur == null || p2pServer !== cur) return@P2pWsServer
                if (activeMode == "p2p") {
                    wssConnected = false
                    emitLog("P2P WS fatal error: ${ex.message}")
                    if (isRunning) scheduleP2pRetry(cur)
                }
            }
        )
        srv = created
        return created
    }

    private fun startP2pServerLocked() {
        stopPassiveOfflineP2pLocked(stopAsync = false)
        val created = createP2pServer(port = config.p2pPort, token = config.bearerToken)
        p2pServer = created
        scope.launch {
            runCatching {
                synchronized(transportLock) {
                    if (!isRunning || p2pServer !== created) return@launch
                    created.start()
                }
            }.onFailure { emitLog("P2P start err: ${it.message}") }
        }
        updateServer?.stop()
        updateServer = BridgeUpdateServer(this, config.p2pPort + 1, config.bearerToken) { emitLog(it) }.also { it.start() }
        stunServer?.stop()
        stunServer = P2pStunServer(config.p2pPort) { emitLog(it) }.also { it.start() }
        val ip = BridgeConfig.detectTailscaleIp() ?: getString(R.string.ip_not_found)
        updateNotification(getString(R.string.notif_p2p_listening, ip, config.p2pPort))
    }

    private fun handleActiveMqttMessage(type: String, payload: JSONObject) {
        lastMqttClientSeenMs = monoMs()
        var shouldFlush = false
        if (!pcOnline) {
            onClientPresenceChanged(true)
            emitLog("Client online (MQTT+E2E)")
            shouldFlush = true
        }
        if (type == "sync.request") {
            sendPeer("phone.welcome", buildPhoneWelcome())
            sendPeer("phone.telemetry", buildTelemetry())
            shouldFlush = true
        }
        if (shouldFlush) scope.launch { flushPendingSms() }
        handlePeerMessage(type, payload)
    }

    private fun handleActiveMqttState(connected: Boolean, detail: String) {
        wssConnected = connected
        emitLog(detail)
        val label = getString(R.string.mode_mqtt)
        updateNotification(
            getString(if (connected) R.string.notif_relay_online else R.string.notif_relay_reconnecting, label)
        )
        if (connected) {
            relayReconnectAttempts.set(0)
            sendPeer("phone.telemetry", buildTelemetry())
        } else if (isRunning && activeMode == "mqtt") {
            scheduleMqttReconnect()
        }
    }

    private fun startMqttServerLocked() {
        activeMqttBrokerUrl = config.mqttBrokerUrl
        var c: MqttE2eClient? = null
        val created = MqttE2eClient(
            role = "server",
            secret = config.bearerToken,
            customBrokerUrl = config.mqttBrokerUrl,
            initialBrokerIdx = config.lastWorkingMqttBrokerIdx,
            onBrokerConfirmed = { idx -> config.lastWorkingMqttBrokerIdx = idx },
            onMessage = { type, payload ->
                if (c == null || mqttClient !== c) return@MqttE2eClient
                handleActiveMqttMessage(type, payload)
            },
            onStateChange = { connected, detail ->
                if (c == null || mqttClient !== c) return@MqttE2eClient
                handleActiveMqttState(connected, detail)
            },
            onLog = { emitLog(it) }
        )
        c = created
        mqttClient = created
        created.connect()
        updateNotification(getString(R.string.notif_relay_connecting, getString(R.string.mode_mqtt)))
    }

    private fun handleActiveRelayControl(mode: String, label: String, type: String, p: JSONObject) {
        when (type) {
            "relay.welcome" -> {
                val wasOnline = pcOnline
                onClientPresenceChanged(p.optBoolean("pc_online", false))
                val ct = p.optString("client_token").trim()
                if (ct.isNotBlank()) {
                    activeRelayClientToken = ct
                    val curProfile = config.getTransportProfiles().firstOrNull { it.id == activeProfileId }
                    if (curProfile != null && curProfile.relayClientToken != ct) {
                        config.upsertProfile(curProfile.copy(relayClientToken = ct))
                    }
                }
                p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                if (pcOnline) {
                    if (!wasOnline) {
                        lastRelayClientSeenMs = monoMs()
                        lastRelayPingSentMs = 0L
                        sendPeer("phone.telemetry", buildTelemetry())
                    }
                    scope.launch { flushPendingSms() }
                }
                emitLog("$label welcome: client=${if (pcOnline) "online" else "offline"}")
            }
            "relay.presence" -> {
                val wasOnline = pcOnline
                onClientPresenceChanged(p.optBoolean("online", false))
                if (pcOnline) {
                    if (!wasOnline) {
                        lastRelayClientSeenMs = monoMs()
                        lastRelayPingSentMs = 0L
                        sendPeer("phone.telemetry", buildTelemetry())
                    }
                    scope.launch { flushPendingSms() }
                }
                emitLog("Client presence ($label): ${if (pcOnline) "online" else "offline"}")
            }
            "relay.ice" -> p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
        }
    }

    private fun handleActiveRelayMessage(type: String, payload: JSONObject) {
        lastRelayClientSeenMs = monoMs()
        var shouldFlush = false
        if (!pcOnline) {
            onClientPresenceChanged(true)
            sendPeer("phone.telemetry", buildTelemetry())
            shouldFlush = true
        }
        if (type == "sync.request") {
            sendPeer("phone.welcome", buildPhoneWelcome())
            sendPeer("phone.telemetry", buildTelemetry())
            shouldFlush = true
        }
        if (shouldFlush) scope.launch { flushPendingSms() }
        handlePeerMessage(type, payload)
    }

    private fun handleActiveRelayState(
        mode: String,
        label: String,
        cur: CfE2eWsClient,
        connected: Boolean,
        detail: String
    ) {
        wssConnected = connected
        recordServerChannelHealth(mode, connected)
        emitLog(detail)
        val uiLabel = getString(if (mode == "vps") R.string.mode_vps else R.string.mode_cf)
        updateNotification(
            getString(if (connected) R.string.notif_relay_online else R.string.notif_relay_reconnecting, uiLabel)
        )
        if (connected) {
            relayReconnectAttempts.set(0)
            lastRelayClientSeenMs = monoMs()
            lastRelayPingSentMs = 0L
            if (pcOnline) sendPeer("phone.telemetry", buildTelemetry())
        } else {
            onClientPresenceChanged(false)
            activeRelayClientToken = ""
            if (isRunning && (activeMode == "cf" || activeMode == "vps") && cur.shouldReconnect()) {
                scheduleMqttReconnect()
            }
        }
    }

    private fun startRelayServerLocked(mode: String) {
        val isVps = mode == "vps"
        val label = if (isVps) "VPS" else "Cloudflare"
        if (isVps) {
            activeVpsUrl = config.serverBaseUrl
            activeVpsPhoneToken = config.vpsPhoneToken
        } else {
            activeCfWorkerUrl = config.cfWorkerUrl
            activeCfPhoneToken = config.cfPhoneToken
        }
        activeRelayClientToken = ""
        var c: CfE2eWsClient? = null
        val created = CfE2eWsClient(
            config = config,
            mode = mode,
            onControl = { type, p ->
                if (c == null || relayClient !== c) return@CfE2eWsClient
                handleActiveRelayControl(mode, label, type, p)
            },
            onMessage = { type, payload ->
                if (c == null || relayClient !== c) return@CfE2eWsClient
                handleActiveRelayMessage(type, payload)
            },
            onStateChange = { connected, detail ->
                val cur = c
                if (cur == null || relayClient !== cur) return@CfE2eWsClient
                handleActiveRelayState(mode, label, cur, connected, detail)
            },
            onLog = { emitLog(it) }
        )
        c = created
        relayClient = created
        created.connect()
        val uiLabel = getString(if (isVps) R.string.mode_vps else R.string.mode_cf)
        updateNotification(getString(R.string.notif_relay_connecting, uiLabel))
    }

    private val relayReconnectAttempts = AtomicInteger(0)
    @Volatile private var lastRelayClientSeenMs = 0L
    @Volatile private var lastRelayPingSentMs = 0L

    private fun scheduleMqttReconnect() {
        if (mqttReconnectJob?.isActive == true) return
        val waitMs = when (relayReconnectAttempts.getAndIncrement()) {
            0 -> 500L
            1 -> 1_500L
            else -> 4_000L
        }
        mqttReconnectJob = scope.launch {
            delay(waitMs)
            synchronized(transportLock) {
                if (!isRunning) return@synchronized
                if (activeMode == "mqtt" && mqttClient?.isConnected != true) mqttClient?.connect()
                else if ((activeMode == "cf" || activeMode == "vps") && relayClient?.isConnected != true) relayClient?.connect()
            }
        }
    }

    private fun sendPeer(type: String, payload: JSONObject): Boolean {
        return when (activeMode) {
            "p2p" -> p2pServer?.sendToClients(type, payload) ?: false
            "mqtt" -> mqttClient?.send(type, payload) ?: false
            "cf", "vps" -> relayClient?.send(type, payload) ?: false
            else -> false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SMS_INCOMING -> {
                val slot = intent.getIntExtra("sim_slot", 0)
                val subId = intent.getIntExtra("sub_id", -1)
                val address = intent.getStringExtra("address") ?: ""
                val body = intent.getStringExtra("body") ?: ""
                val ts = intent.getLongExtra("ts", System.currentTimeMillis())
                scope.launch {
                    val payload = JSONObject().apply {
                        put("external_id", "live:${UUID.randomUUID()}")
                        put("sim_slot", slot)
                        put("subscription_id", subId)
                        put("carrier_name", dualSim.getCarrierNameForSlot(slot) ?: "")
                        put("address", address)
                        put("body", body)
                        put("ts", ts)
                        put("queued_at", System.currentTimeMillis())
                    }
                    queuePendingSms(payload)
                    if (pcOnline) {
                        deliverSmsWithAckRetries(payload, slot)
                    } else {
                        emitLog("Incoming SMS (SIM ${slot + 1}) queued offline")
                    }
                }
            }
            ACTION_SYNC_NOW -> scope.launch { pushSyncOverWs() }
            ACTION_RELOAD_TRANSPORT -> scope.launch { reloadTransportFromConfig() }
        }
        return START_STICKY
    }

    private suspend fun handleProfileProvision(type: String, p: JSONObject) {
        fun reply(ok: Boolean, detail: String, extra: JSONObject.() -> Unit = {}) {
            sendPeer("profile.provisioned", JSONObject().apply {
                put("type", type)
                put("ok", ok)
                put("detail", detail)
                extra()
            })
        }
        val existingList = config.getTransportProfiles()
        val existing = existingList.firstOrNull { it.type == type }
        val nextPrio = existing?.priority ?: existingList.size
        when (type) {
            "cf", "vps" -> {
                val url = p.optString("addr").trim().trimEnd('/')
                val phoneTok = p.optString("phone_token").trim()
                val customTurnUrl = if (p.has("turn_url")) p.optString("turn_url").trim() else existing?.turnUrl.orEmpty()
                val customTurnUser = if (p.has("turn_user")) p.optString("turn_user").trim() else existing?.turnUser.orEmpty()
                val customTurnPass = if (p.has("turn_pass")) p.optString("turn_pass").trim() else existing?.turnPass.orEmpty()
                if (url.isBlank() || phoneTok.isBlank()) {
                    reply(false, "empty_url_or_token")
                    return
                }
                val liveMatches = if (type == "cf") {
                    url == activeCfWorkerUrl && phoneTok == activeCfPhoneToken
                } else {
                    url == activeVpsUrl && phoneTok == activeVpsPhoneToken
                }
                if (type == activeMode && relayClient?.isConnected == true && activeRelayClientToken.isNotBlank() && liveMatches) {
                    val liveClientTok = activeRelayClientToken
                    val prof = TransportProfile(
                        id = existing?.id ?: type,
                        type = type,
                        label = existing?.label.orEmpty(),
                        enabled = true,
                        priority = nextPrio,
                        addr = url,
                        relayPhoneToken = phoneTok,
                        relayClientToken = liveClientTok,
                        e2eKey = config.bearerToken,
                        turnUrl = if (type == "cf") customTurnUrl else existing?.turnUrl.orEmpty(),
                        turnUser = if (type == "cf") customTurnUser else existing?.turnUser.orEmpty(),
                        turnPass = if (type == "cf") customTurnPass else existing?.turnPass.orEmpty(),
                        turnOrder = existing?.turnOrder ?: emptyList(),
                        disabledTurnIds = existing?.disabledTurnIds ?: emptySet(),
                        autoTurnPriority = existing?.autoTurnPriority ?: true
                    )
                    config.upsertProfile(prof)
                    emitLog("Provisioned $type relay OK (already_connected)")
                    reply(true, "already_connected") {
                        put("addr", url)
                        put("client_token", liveClientTok)
                        put("e2e_key", config.bearerToken)
                        if (type == "cf") {
                            put("turn_url", customTurnUrl)
                            put("turn_user", customTurnUser)
                            put("turn_pass", customTurnPass)
                        }
                    }
                    return
                }
                emitLog("Provisioning $type relay: probing $url...")
                val (clientTok, detail) = CfE2eWsClient.probeRelayWelcome(type, url, phoneTok)
                if (clientTok.isNullOrBlank()) {
                    emitLog("Provision $type failed: $detail")
                    reply(false, detail)
                    return
                }
                val changedActive = type == activeMode && !liveMatches
                if (type == "cf") {
                    config.cfWorkerUrl = url
                    config.cfPhoneToken = phoneTok
                } else {
                    config.serverBaseUrl = url
                    config.vpsPhoneToken = phoneTok
                }
                val prof = TransportProfile(
                    id = existing?.id ?: type,
                    type = type,
                    label = existing?.label.orEmpty(),
                    enabled = true,
                    priority = nextPrio,
                    addr = url,
                    relayPhoneToken = phoneTok,
                    relayClientToken = clientTok,
                    e2eKey = config.bearerToken,
                    turnUrl = if (type == "cf") customTurnUrl else existing?.turnUrl.orEmpty(),
                    turnUser = if (type == "cf") customTurnUser else existing?.turnUser.orEmpty(),
                    turnPass = if (type == "cf") customTurnPass else existing?.turnPass.orEmpty(),
                    turnOrder = existing?.turnOrder ?: emptyList(),
                    disabledTurnIds = existing?.disabledTurnIds ?: emptySet(),
                    autoTurnPriority = existing?.autoTurnPriority ?: true
                )
                config.upsertProfile(prof)
                emitLog("Provisioned $type relay OK ($url)")
                reply(true, "verified") {
                    put("addr", url)
                    put("client_token", clientTok)
                    put("e2e_key", config.bearerToken)
                    if (type == "cf") {
                        put("turn_url", customTurnUrl)
                        put("turn_user", customTurnUser)
                        put("turn_pass", customTurnPass)
                    }
                }
                if (changedActive) {
                    delay(400L)
                    switchActiveProfile(prof)
                }
            }
            "mqtt" -> {
                val broker = p.optString("mqtt_broker").trim()
                val turnUrl = p.optString("turn_url").trim()
                val turnUser = p.optString("turn_user").trim()
                val turnPass = p.optString("turn_pass").trim()
                emitLog("Provisioning Tone Relay: probing ${broker.ifBlank { "default broker" }}...")
                val probe = ru.gsmbridge.shared.MqttBrokerProbe.probe(broker)
                if (!probe.ok) {
                    emitLog("Provision Tone Relay failed: ${probe.detail}")
                    reply(false, probe.detail)
                    return
                }
                val changedActive = activeMode == "mqtt" && broker != activeMqttBrokerUrl
                config.mqttBrokerUrl = broker
                config.turnUrl = turnUrl
                config.turnUser = turnUser
                config.turnPass = turnPass
                val prof = TransportProfile(
                    id = existing?.id ?: "mqtt",
                    type = "mqtt",
                    label = existing?.label.orEmpty(),
                    enabled = true,
                    priority = nextPrio,
                    e2eKey = config.bearerToken,
                    mqttBrokerUrl = broker,
                    turnUrl = turnUrl,
                    turnUser = turnUser,
                    turnPass = turnPass,
                    turnOrder = existing?.turnOrder ?: emptyList(),
                    disabledTurnIds = existing?.disabledTurnIds ?: emptySet(),
                    autoTurnPriority = existing?.autoTurnPriority ?: true
                )
                config.upsertProfile(prof)
                mqttProbeOk = true
                mqttProbeMs = probe.rttMs
                lastMqttProbeOk = true
                lastMqttProbeMs = probe.rttMs
                emitLog("Provisioned Tone Relay OK (${probe.rttMs}ms)")
                reply(true, "${probe.rttMs}ms") {
                    put("e2e_key", config.bearerToken)
                    put("mqtt_broker", broker)
                    put("turn_url", turnUrl)
                    put("turn_user", turnUser)
                    put("turn_pass", turnPass)
                }
                if (changedActive) {
                    delay(400L)
                    switchActiveProfile(prof)
                }
            }
            "p2p" -> {
                val port = p.optInt("p2p_port", config.p2pPort).coerceIn(1024, 65534)
                val ip = BridgeConfig.detectTailscaleIp()
                if (ip == null) {
                    emitLog("Provision Tailscale P2P failed: no_tailscale_ip")
                    reply(false, "no_tailscale_ip")
                    return
                }
                val changedActive = activeMode == "p2p" && port != (p2pServer?.port ?: config.p2pPort)
                config.p2pPort = port
                val addr = "$ip:$port"
                val prof = TransportProfile(
                    id = existing?.id ?: "p2p",
                    type = "p2p",
                    label = existing?.label.orEmpty(),
                    enabled = true,
                    priority = nextPrio,
                    addr = addr,
                    p2pPort = port,
                    e2eKey = config.bearerToken,
                    turnOrder = existing?.turnOrder ?: emptyList(),
                    disabledTurnIds = existing?.disabledTurnIds ?: emptySet(),
                    autoTurnPriority = existing?.autoTurnPriority ?: true
                )
                config.upsertProfile(prof)
                emitLog("Provisioned Tailscale P2P OK ($addr)")
                reply(true, addr) {
                    put("addr", addr)
                    put("p2p_port", port)
                    put("e2e_key", config.bearerToken)
                }
                if (changedActive) {
                    delay(400L)
                    switchActiveProfile(prof)
                }
            }
            else -> reply(false, "unsupported_type")
        }
    }

    private fun handlePeerMessage(type: String, p: JSONObject) {
        if (type != "transport.confirm" && pendingSwitchTargetId != null && activeProfileId == pendingSwitchTargetId) {
            confirmPendingTransportSwitch(type)
        }
        when (type) {
            "ping" -> {
                val probeId = p.optString("probe_id").trim()
                val pong = JSONObject()
                if (probeId.isNotEmpty()) pong.put("probe_id", probeId)
                sendPeer("pong", pong)
            }
            "settings.updated" -> {
                applySettings(p, fromClient = true)
                if (p.has("routing_mode")) {
                    sendPeer("settings.updated", settingsJson())
                    emitLog("Settings updated: mode=${config.routingMode}")
                }
            }
            "call.dial" -> {
                maybeRequestRelayIceRefresh()
                val num = p.optString("remote_number")
                val slot = p.optInt("sim_slot", 0)
                val callId = p.optString("call_id").ifBlank { UUID.randomUUID().toString() }
                BridgeInCallService.setPendingOutgoingCall(callId, slot)
                val ok = telephony.placeCall(num, slot)
                if (!ok) BridgeInCallService.clearPendingOutgoingCallId()
                emitLog("Outgoing SIM ${slot + 1} -> ${maskPhone(num)}: ${if (ok) "ok" else "fail"}")
            }
            "call.answer" -> {
                val cid = p.optString("call_id").ifBlank { null }
                BridgeInCallService.instance?.answerCurrent(cid)
            }
            "call.reject" -> {
                val cid = p.optString("call_id")
                if (cid.isBlank() || pendingPreConnect?.callId == cid) {
                    pendingPreConnect = null
                    cancelPreConnectTimer()
                }
                BridgeInCallService.clearPendingOutgoingCallId()
                if (cid.isBlank() || cid == webRtc.activeCallId) {
                    scope.launch(rtcDispatcher) {
                        if (cid.isBlank() || cid == webRtc.activeCallId) webRtc.close()
                    }
                }
                BridgeInCallService.instance?.rejectCurrent(cid.ifBlank { null })
            }
            "call.hangup" -> {
                val cid = p.optString("call_id")
                if (cid.isBlank() || pendingPreConnect?.callId == cid) {
                    pendingPreConnect = null
                    cancelPreConnectTimer()
                }
                BridgeInCallService.clearPendingOutgoingCallId()
                if (cid.isBlank() || cid == webRtc.activeCallId) {
                    scope.launch(rtcDispatcher) {
                        if (cid.isBlank() || cid == webRtc.activeCallId) webRtc.close()
                    }
                }
                BridgeInCallService.instance?.hangupCurrent(cid.ifBlank { null })
            }
            "call.mute" -> webRtc.setMuted(p.optBoolean("muted", false))
            "call.mute_phone_mic" -> {
                val muted = p.optBoolean("muted", false)
                val svc = BridgeInCallService.instance
                if (svc != null) svc.setPhoneMicMuted(muted)
                else runCatching {
                    val am = getSystemService(AUDIO_SERVICE) as AudioManager
                    am.isMicrophoneMute = muted
                    val useMtkHal = BridgeInCallService.resolveUseMtkHalMute(config.serverAudioProfile.silenceMode, config.hwDlMuteEnabled)
                    if (!muted || BridgeInCallService.shouldApplyHalSpeechMutes(useMtkHal, am.mode)) {
                        am.setParameters("Set_SpeechCall_UL_Mute=${if (muted) 1 else 0}")
                    }
                }
                emitLog("Server mic: ${if (muted) "muted" else "unmuted"}")
            }
            "call.hold" -> BridgeInCallService.instance?.setHold(
                p.optBoolean("held", false),
                p.optString("call_id").ifBlank { null }
            )
            "call.dtmf" -> {
                val ch = p.optString("digit").firstOrNull() ?: return
                BridgeInCallService.instance?.sendDtmf(ch)
            }
            "sms.send" -> {
                val extId = p.optString("external_id").ifBlank { "sms:${UUID.randomUUID()}" }
                val slot = p.optInt("sim_slot", 0)
                val address = p.optString("address")
                val body = p.optString("body")
                pendingSmsParts.remove(extId)
                pendingSmsFailed.remove(extId)
                pruneStalePendingSmsParts()
                telephony.sendSms(extId, address, body, slot) { st, err ->
                    sendPeer("sms.status", JSONObject().apply {
                        put("external_id", extId)
                        put("status", st)
                        if (err != null) put("error_text", err)
                    })
                }
            }
            "sms.mark_read" -> {
                val ids = mutableListOf<String>()
                p.optJSONArray("ids")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i).trim()
                        if (id.isNotEmpty()) ids.add(id)
                    }
                }
                val addr = p.optString("address").trim()
                val slot = p.optInt("sim_slot", -1)
                val upToTs = p.optLong("up_to_ts", 0L)
                if (addr.isNotEmpty() && slot >= 0 && upToTs > 0L) {
                    scope.launch {
                        var extra = matchThreadSmsIds(telephony.readRecentSms(100), slot, addr, upToTs)
                        if (ids.isEmpty() && extra.isEmpty() && (System.currentTimeMillis() - upToTs) < 10_000L) {
                            delay(1_500L)
                            extra = matchThreadSmsIds(telephony.readRecentSms(100), slot, addr, upToTs)
                        }
                        val added = config.markSmsRead(ids + extra)
                        if (added > 0) emitLog("Marked $added SMS as read")
                    }
                } else if (ids.isNotEmpty()) {
                    val added = config.markSmsRead(ids)
                    if (added > 0) emitLog("Marked $added SMS as read")
                }
            }
            "ussd.send" -> {
                val rid = p.optString("request_id")
                val slot = p.optInt("sim_slot", 0)
                val code = p.optString("code")
                val subId = dualSim.getSubscriptionIdForSlot(slot)
                emitLog("USSD SIM ${slot + 1} (sub=${subId ?: -1}): ${code.length} chars")
                telephony.sendUssd(code, slot) { st, resp ->
                    scope.launch {
                        emitLog("USSD SIM ${slot + 1} -> $st (${resp?.length ?: 0} chars)")
                        sendPeer("ussd.result", JSONObject().apply {
                            put("request_id", rid)
                            put("status", st)
                            put("response", resp ?: "")
                        })
                    }
                }
            }
            "sync.request" -> {
                if (p.optInt("sms_ack_v", 0) >= 1) {
                    clientSupportsSmsAck = true
                    if (!config.clientSupportsSmsAck) config.clientSupportsSmsAck = true
                }
                if (p.optBoolean("lite", false)) {
                    emitLog("Lite sync.request acked ($activeMode)")
                } else {
                    scope.launch { pushSyncOverWs() }
                }
            }
            "sms.ack" -> {
                val extId = p.optString("external_id").trim()
                if (extId.isNotBlank()) {
                    clientSupportsSmsAck = true
                    if (!config.clientSupportsSmsAck) config.clientSupportsSmsAck = true
                    unackedSmsJobs.remove(extId)?.cancel()
                    removePendingSmsByIds(setOf(extId))
                }
            }
            "turn.sync" -> {
                p.optJSONArray("turn_profiles")?.let { arr ->
                    config.saveTurnProfiles(TurnProfile.decodeList(arr.toString()))
                }
                p.optJSONArray("cf_ice_servers")?.let { arr ->
                    cacheCfIceServers(arr)
                }
                emitLog("Synced TURN profiles (${config.getTurnProfiles().size})")
            }
            "contact.upsert" -> {
                val name = p.optString("display_name").trim()
                val phone = p.optString("phone").trim()
                val cid = p.optString("contact_id").trim().takeIf { it.isNotEmpty() && !it.startsWith("local:") }
                if (name.isNotEmpty() && phone.isNotEmpty()) {
                    scope.launch {
                        val savedId = telephony.upsertContact(name, phone, cid)
                        if (savedId != null) {
                            emitLog("Contact saved on server (id=$savedId)")
                            val isMqtt = activeMode == "mqtt"
                            val contacts = telephony.readContacts(if (isMqtt) 150 else 500)
                            sendJsonArrayChunked(contacts, 100) { idx, chunk ->
                                sendPeer("sync.contacts", JSONObject().put("items", chunk).put("is_partial", idx > 0 || isMqtt))
                            }
                        } else {
                            emitLog("Contact save failed (grant WRITE_CONTACTS on server)")
                        }
                    }
                }
            }
            "ota.install_github" -> {
                val url = p.optString("url")
                val sha = p.optString("sha256").takeIf { it.isNotBlank() }
                BridgeUpdateServer.installFromGithub(
                    context = this,
                    url = url,
                    expectedSha256 = sha,
                    onLog = { emitLog(it) },
                    onDone = { sendPeer("phone.telemetry", buildTelemetry()) }
                )
            }
            "ota.manifest_req" -> {
                val reqId = p.optString("request_id").trim()
                scope.launch {
                    val json = BridgeUpdateServer.loadInstalledManifestJson(this@BridgeService)
                    sendPeer("ota.manifest_resp", JSONObject().apply {
                        if (reqId.isNotEmpty()) put("request_id", reqId)
                        put("ok", !json.isNullOrBlank())
                        if (!json.isNullOrBlank()) put("manifest", json)
                    })
                }
            }
            "ota.rtc_offer" -> {
                val sid = p.optString("session_id").trim()
                val sdp = p.optString("sdp")
                if (BridgeInCallService.currentCall != null) {
                    sendPeer("ota.result", JSONObject().put("session_id", sid).put("ok", false).put("detail", "call_in_progress"))
                    return
                }
                if (activeMode == "cf") relayClient?.freezeRotationForMs(15_000L)
                p.optJSONArray("cf_ice_servers")?.let { arr -> cacheCfIceServers(arr) }
                maybeRequestRelayIceRefresh()
                val otaIceServers = resolveCallIceServers(activeMode, p)
                otaReceiver.handleOffer(sid, sdp, otaIceServers)
            }
            "ota.rtc_ice" -> {
                otaReceiver.addIceCandidate(
                    sessionId = p.optString("session_id").trim(),
                    candidate = p.optString("candidate"),
                    sdpMid = p.optString("sdp_mid").ifBlank { null },
                    mLineIndex = p.optInt("sdp_m_line_index", 0)
                )
            }
            "ota.chunk_begin" -> {
                if (BridgeInCallService.currentCall != null) {
                    sendPeer("ota.chunk_ack", JSONObject().put("session_id", p.optString("session_id")).put("seq", -1).put("ok", false).put("detail", "call_in_progress"))
                    return
                }
                otaReceiver.handleChunkBegin(p)
            }
            "ota.chunk_data" -> otaReceiver.handleChunkData(p)
            "ota.chunk_commit" -> otaReceiver.handleChunkCommit(p)
            "ota.chunk_abort" -> otaReceiver.handleChunkAbort(p)
            "server.logs_req" -> {
                val reqId = p.optString("request_id").trim()
                val maxLines = p.optInt("max_lines", if (activeMode == "p2p") 120 else 60).coerceIn(10, 200)
                val maxChars = if (activeMode == "p2p") 12_000 else 3_200
                scope.launch {
                    val text = serverLogStore.readTail(maxLines = maxLines, maxChars = maxChars)
                    sendPeer("server.logs_resp", JSONObject().apply {
                        if (reqId.isNotEmpty()) put("request_id", reqId)
                        put("logs", text)
                        put("text", text)
                    })
                }
            }
            "webrtc.offer" -> {
                val callId = p.optString("call_id")
                val intent = p.optString("intent").trim()
                val isIceRestart = p.optBoolean("ice_restart", false)
                val isRetryOffer = p.optBoolean("retry_offer", false)
                if (activeMode == "cf") {
                    relayClient?.freezeRotationForMs(12_000L)
                }
                p.optJSONArray("cf_ice_servers")?.let { arr ->
                    cacheCfIceServers(arr)
                }
                if (intent == "diag_answer" || intent == "diag_dial" || callId.startsWith("diag:")) {
                    if (BridgeInCallService.currentCall != null) {
                        emitLog("Diag offer ignored: real GSM call active")
                        return
                    }
                    maybeRequestRelayIceRefresh()
                    val sdp = p.optString("sdp")
                    val iceServers = resolveCallIceServers(activeMode, p)
                    val playBeeps = intent == "diag_answer"
                    emitLog("Diag WebRTC offer (call=$callId, beeps=$playBeeps${if (isRetryOffer) ", retry" else ""})")
                    startPreConnectTimer(callId, isDiag = true)
                    scope.launch(rtcDispatcher) {
                        runCatching {
                            diagEcho.handleOffer(callId, sdp, iceServers, playIntroBeeps = playBeeps)
                            if (diagEcho.activeCallId == callId) {
                                for (ice in drainPreOfferIce(callId)) {
                                    diagEcho.addIceCandidate(ice.candidate, ice.sdpMid, ice.mLineIndex)
                                }
                            }
                        }.onFailure { err ->
                            emitLog("Diag WebRTC handleOffer err: ${err.javaClass.simpleName}: ${err.message}")
                            cancelPreConnectTimer()
                        }
                    }
                    return
                }
                if (callId.isNotBlank() && webRtc.hasActivePeerFor(callId)) {
                    if (isIceRestart) {
                        val sdp = p.optString("sdp")
                        val updatedIce = resolveCallIceServers(activeMode, p)
                        scope.launch(rtcDispatcher) {
                            runCatching { webRtc.handleIceRestartOffer(callId, sdp, updatedIce) }
                                .onFailure { err -> emitLog("WebRTC ICE restart err: ${err.message}") }
                        }
                        return
                    } else if (isRetryOffer && pendingPreConnect?.callId == callId) {
                        emitLog("WebRTC retry offer accepted during pre-connect (call=$callId)")
                        // Fall through to replace the stalled pre-connect PeerConnection cleanly.
                    } else {
                        emitLog("WebRTC duplicate offer ignored (call=$callId)")
                        return
                    }
                }
                val isPreConnect = intent == "answer" || intent == "dial"
                if (isPreConnect) {
                    maybeRequestRelayIceRefresh()
                    pendingPreConnect = PendingPreConnect(
                        callId = callId,
                        intent = intent,
                        simSlot = p.optInt("sim_slot", 0),
                        number = p.optString("remote_number")
                    )
                    startPreConnectTimer(callId, isDiag = false)
                }
                val sdp = p.optString("sdp")
                val iceServers = resolveCallIceServers(activeMode, p)
                emitLog("WebRTC offer received (call=$callId${if (intent.isNotEmpty()) ", intent=$intent" else ""}${if (isRetryOffer) ", retry" else ""})")
                scope.launch(rtcDispatcher) {
                    if (isPreConnect && pendingPreConnect?.callId != callId) return@launch
                    if (!isRetryOffer && callId.isNotBlank() && webRtc.hasActivePeerFor(callId)) return@launch
                    val offerDirection = when (intent) {
                        "answer" -> "incoming"
                        "dial" -> "outgoing"
                        else -> p.optString("direction", "unknown")
                    }
                    runCatching {
                        webRtc.handleOffer(callId, sdp, iceServers, preConnect = isPreConnect, direction = offerDirection)
                        for (ice in drainPreOfferIce(callId)) {
                            webRtc.addIceCandidate(ice.candidate, ice.sdpMid, ice.mLineIndex)
                        }
                    }.onFailure { err ->
                        emitLog("WebRTC handleOffer err: ${err.javaClass.simpleName}: ${err.message}")
                        if (pendingPreConnect?.callId == callId) {
                            pendingPreConnect = null
                            cancelPreConnectTimer()
                            BridgeInCallService.clearPendingOutgoingCallId()
                        }
                    }
                }
            }
            "diag.call_start" -> {
                val dir = p.optString("direction", "incoming")
                val cid = p.optString("call_id").ifBlank { "diag:${UUID.randomUUID()}" }
                val slot = p.optInt("sim_slot", 0)
                if (BridgeInCallService.currentCall != null) {
                    emitLog("Diag start rejected: GSM call in progress")
                    return
                }
                if (dir == "incoming") {
                    maybeRequestRelayIceRefresh()
                    scope.launch {
                        delay(350L)
                        sendPeer("call.incoming", JSONObject().apply {
                            put("call_id", cid)
                            put("sim_slot", slot)
                            put("remote_number", "Tone Echo Test")
                            put("contact_name", p.optString("label").ifBlank { "Echo Test" })
                            put("phone_mic_muted", true)
                        })
                        emitLog("Diag incoming call sent ($cid)")
                    }
                }
            }
            "diag.call_end" -> {
                val cid = p.optString("call_id")
                if (cid.isBlank() || diagEcho.activeCallId == cid) {
                    cancelPreConnectTimer()
                    scope.launch(rtcDispatcher) {
                        if (cid.isBlank() || diagEcho.activeCallId == cid) diagEcho.close()
                    }
                    emitLog("Diag echo call ended")
                }
            }
            "diag.sms_incoming" -> {
                val slot = p.optInt("sim_slot", 0).coerceIn(0, 3)
                val address = p.optString("address").trim().ifBlank { "Tone SMS Test" }
                val body = p.optString("body").trim().ifBlank { "Tone SMS test. Code: 482910" }
                val extId = "diag_sms:${UUID.randomUUID()}"
                val delivered = sendPeer("sms.incoming", JSONObject().apply {
                    put("external_id", extId)
                    put("sim_slot", slot)
                    put("carrier_name", dualSim.getCarrierNameForSlot(slot) ?: "")
                    put("address", address)
                    put("body", body)
                    put("ts", System.currentTimeMillis())
                    put("is_diag", true)
                })
                emitLog("Diag incoming SMS (SIM ${slot + 1}): sent=$delivered")
            }
            "diag.sms_check" -> {
                val reqId = p.optString("request_id").trim()
                scope.launch {
                    val report = telephony.checkSmsReadiness()
                    if (reqId.isNotEmpty()) report.put("request_id", reqId)
                    sendPeer("diag.sms_status", report)
                    emitLog("Diag SMS readiness: ok=${report.optBoolean("ok")}")
                }
            }
            "audio.compat_get", "audio.compat_probe", "audio.compat_set", "audio.compat_reset",
            "charge.compat_get", "charge.compat_probe", "charge.compat_autotune",
            "charge.compat_set", "charge.compat_reset", "charge.compat_restore_now" -> {
                compat.handleCommand(type, p)
            }
            "call.preconnect_cancel" -> {
                val cid = p.optString("call_id")
                if (cid.startsWith("diag:") && diagEcho.activeCallId == cid) {
                    cancelPreConnectTimer()
                    scope.launch(rtcDispatcher) {
                        if (diagEcho.activeCallId == cid) diagEcho.close()
                    }
                    emitLog("Diag pre-connect cancelled ($cid)")
                    return
                }
                if (cid.isBlank() || pendingPreConnect?.callId == cid || webRtc.activeCallId == cid) {
                    pendingPreConnect = null
                    cancelPreConnectTimer()
                    BridgeInCallService.clearPendingOutgoingCallId()
                    scope.launch(rtcDispatcher) {
                        if (cid.isBlank() || webRtc.activeCallId == cid) webRtc.close()
                    }
                    emitLog("Pre-connect cancelled by client (call=$cid)")
                }
            }
            "transport.switch" -> {
                val targetId = p.optString("profile_id").trim()
                val incomingProfile = p.optJSONObject("profile")?.let { TransportProfile.fromJson(it) }
                val saved = config.getTransportProfiles()
                val existingTarget = saved.firstOrNull { it.id == targetId }
                val target = when {
                    existingTarget != null && incomingProfile != null -> {
                        val resolvedP2pPort = if (incomingProfile.type == "p2p" && incomingProfile.p2pPort in 1024..65534) {
                            if (incomingProfile.p2pPort == 8765 && existingTarget.p2pPort != 8765 && !incomingProfile.addr.contains(":8765")) {
                                existingTarget.p2pPort
                            } else {
                                incomingProfile.p2pPort
                            }
                        } else existingTarget.p2pPort
                        existingTarget.copy(
                            addr = incomingProfile.addr.ifBlank { existingTarget.addr },
                            p2pPort = resolvedP2pPort,
                            e2eKey = incomingProfile.e2eKey.ifBlank { existingTarget.e2eKey },
                            relayClientToken = incomingProfile.relayClientToken.ifBlank { existingTarget.relayClientToken },
                            relayPhoneToken = incomingProfile.relayPhoneToken.ifBlank { existingTarget.relayPhoneToken },
                            mqttBrokerUrl = incomingProfile.mqttBrokerUrl.ifBlank { existingTarget.mqttBrokerUrl },
                            turnUrl = incomingProfile.turnUrl.ifBlank { existingTarget.turnUrl },
                            turnUser = incomingProfile.turnUser.ifBlank { existingTarget.turnUser },
                            turnPass = incomingProfile.turnPass.ifBlank { existingTarget.turnPass }
                        )
                    }
                    existingTarget != null -> existingTarget
                    incomingProfile != null && incomingProfile.isValidForServer() -> incomingProfile
                    else -> null
                } ?: return
                if (target.id == activeProfileId && target.type == activeMode) {
                    val alreadyReady = if (target.type == "p2p") (p2pServer != null && wssConnected) else wssConnected
                    sendPeer("transport.switching", buildTransportSwitchingPayload(target, ready = alreadyReady, mbb = true))
                    return
                }
                if (pendingSwitchTargetId == target.id && (managedSwitchRollbackJob?.isActive == true || probeP2pServer != null || stagingRelay != null)) {
                    if (target.type == "p2p") {
                        val probeSrv = probeP2pServer
                        val tsIp = BridgeConfig.detectTailscaleIp()
                        if (probeSrv != null && pendingSwitchP2pReady && tsIp != null) {
                            sendPeer("transport.p2p_probe_ready", JSONObject().apply {
                                put("profile_id", target.id)
                                put("target", target.type)
                                put("addr", "$tsIp:${probeSrv.port}")
                                put("p2p_port", probeSrv.port)
                                put("round", 1)
                                put("ready", true)
                                put("mbb", true)
                            })
                        } else {
                            sendPeer("transport.switch_preparing", JSONObject().apply {
                                put("profile_id", target.id)
                                put("target", target.type)
                                put("reason", "waking_tailscale")
                            })
                        }
                    } else {
                        val curStage = stagingRelay
                        if (curStage != null && curStage.target.id == target.id && !curStage.ready) {
                            sendPeer("transport.switch_preparing", JSONObject().apply {
                                put("profile_id", target.id)
                                put("target", target.type)
                                put("reason", "staging_relay")
                            })
                        } else {
                            sendPeer("transport.switching", buildTransportSwitchingPayload(target, ready = true, mbb = true))
                        }
                    }
                    return
                }
                val previous = saved.firstOrNull { it.id == activeProfileId } ?: saved.firstOrNull { it.type == activeMode }
                config.upsertProfile(target)
                managedSwitchRollbackJob?.cancel()
                synchronized(transportLock) {
                    stopStagingRelayLocked()
                    stopProbeP2pLocked()
                }
                pendingSwitchTargetId = target.id
                pendingSwitchRollbackProfile = null
                pendingSwitchP2pReady = false
                if (target.type == "p2p") {
                    managedSwitchRollbackJob = scope.launch {
                        handleManagedSwitchToP2p(target, previous)
                    }
                    return
                }
                managedSwitchRollbackJob = scope.launch {
                    handleManagedSwitchToRelay(target, previous)
                }
            }
            "transport.p2p_probe_retry_wake" -> {
                val targetId = p.optString("profile_id").trim()
                val target = probeTargetProfile?.takeIf { targetId.isBlank() || it.id == targetId } ?: return
                managedSwitchRollbackJob?.cancel()
                managedSwitchRollbackJob = scope.launch {
                    handleP2pProbeWakeRetry(target)
                }
            }
            "transport.p2p_probe_abort" -> {
                val targetId = p.optString("profile_id").trim()
                if (targetId.isBlank() || pendingSwitchTargetId == targetId || probeTargetProfile?.id == targetId) {
                    emitLog("P2P probe aborted by client — staying on $activeMode")
                    managedSwitchRollbackJob?.cancel()
                    managedSwitchRollbackJob = null
                    pendingSwitchRollbackProfile = null
                    pendingSwitchTargetId = null
                    pendingSwitchP2pReady = false
                    synchronized(transportLock) { stopProbeP2pLocked() }
                }
            }
            "transport.confirm" -> {
                if (probeP2pServer != null && activeMode != "p2p") return
                val confirmId = p.optString("profile_id").trim()
                if (confirmId.isNotEmpty() && confirmId != activeProfileId) return
                managedSwitchRollbackJob?.cancel()
                managedSwitchRollbackJob = null
                pendingSwitchRollbackProfile = null
                pendingSwitchTargetId = null
                pendingSwitchP2pReady = false
                emitLog("Transport switch confirmed by client ($activeProfileId)")
            }
            "profiles.sync" -> {
                val arr = p.optJSONArray("profiles") ?: return
                val incoming = TransportProfile.decodeList(arr.toString())
                if (incoming.isEmpty()) return
                val existingList = config.getTransportProfiles()
                val existingById = existingList.associateBy { it.id }
                val incomingIds = incoming.map { it.id }.toSet()
                val mergedIncoming = incoming.map { inc ->
                    val prev = existingById[inc.id]
                    val preservedPort = if (
                        inc.p2pPort == 8765 && prev != null && prev.p2pPort != 8765 && !inc.addr.contains(":8765")
                    ) prev.p2pPort else inc.p2pPort
                    inc.copy(
                        p2pPort = preservedPort,
                        relayPhoneToken = inc.relayPhoneToken.ifBlank { prev?.relayPhoneToken.orEmpty() },
                        e2eKey = inc.e2eKey.ifBlank { prev?.e2eKey ?: config.bearerToken }
                    )
                }
                val serverOnly = existingList
                    .filter { it.id !in incomingIds }
                    .mapIndexed { idx, prof -> prof.copy(enabled = false, priority = mergedIncoming.size + idx) }
                val merged = TransportProfile.normalizeOrder(mergedIncoming + serverOnly)
                config.saveTransportProfiles(merged)
                p.optJSONArray("turn_profiles")?.let { turnArr ->
                    config.saveTurnProfiles(TurnProfile.decodeList(turnArr.toString()))
                }
                p.optJSONArray("cf_ice_servers")?.let { cfArr ->
                    cacheCfIceServers(cfArr)
                }
                val mqttProf = merged.firstOrNull { it.id == activeProfileId && it.type == "mqtt" }
                    ?: merged.firstOrNull { it.type == "mqtt" }
                if (mqttProf != null) {
                    config.mqttBrokerUrl = mqttProf.mqttBrokerUrl
                    config.turnUrl = mqttProf.turnUrl
                    config.turnUser = mqttProf.turnUser
                    config.turnPass = mqttProf.turnPass
                } else {
                    merged.firstOrNull { it.id == activeProfileId }?.let { active ->
                        if (active.turnUrl.isNotBlank()) {
                            config.turnUrl = active.turnUrl
                            config.turnUser = active.turnUser
                            config.turnPass = active.turnPass
                        }
                    }
                }
                sendPeer("profiles.synced", JSONObject().put("count", merged.size))
                emitLog("Synced ${merged.size} transport profiles from client")
            }
            "profile.provision" -> {
                val type = p.optString("type").trim().lowercase()
                scope.launch {
                    handleProfileProvision(type, p)
                }
            }
            "shell.exec" -> {
                val execId = p.optString("exec_id").ifBlank { UUID.randomUUID().toString() }
                val cmd = p.optString("cmd").trim()
                val useRoot = p.optBoolean("root", true)
                val timeoutSec = p.optInt("timeout_sec", 30)
                val started = shellRunner.runAsync(
                    execId = execId,
                    command = cmd,
                    useRoot = useRoot,
                    timeoutSec = timeoutSec,
                    onChunk = { id, text ->
                        sendPeer("shell.chunk", JSONObject().put("exec_id", id).put("data", text))
                    },
                    onExit = { id, code, timedOut, truncated ->
                        sendPeer("shell.exit", JSONObject().apply {
                            put("exec_id", id)
                            put("exit_code", code)
                            put("timed_out", timedOut)
                            put("truncated", truncated)
                        })
                        if (activeMode == "cf") relayClient?.rotateIfBytesAtLeast(CfE2eWsClient.CF_ROTATE_PRECALL_BYTES)
                    }
                )
                if (!started) {
                    sendPeer("shell.chunk", JSONObject().put("exec_id", execId).put("data", "[busy or empty command]\n"))
                    sendPeer("shell.exit", JSONObject().put("exec_id", execId).put("exit_code", -1))
                } else {
                    val cmdWord = cmd.substringBefore('\n').trim().substringBefore(' ').take(32)
                    emitLog("Remote shell (${if (useRoot) "su" else "sh"}): $cmdWord")
                }
            }
            "shell.kill" -> {
                val execId = p.optString("exec_id").takeIf { it.isNotBlank() }
                if (shellRunner.kill(execId)) emitLog("Remote shell killed")
            }
            "server.restart_tailscale" -> {
                emitLog("Remote command: restarting Tailscale...")
                scope.launch {
                    val (ok, detail) = ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = true)
                    var ip: String? = null
                    if (ok) {
                        for (i in 0 until 10) {
                            ip = BridgeConfig.detectTailscaleIp()
                            if (ip != null) break
                            delay(1_000L)
                        }
                    }
                    val finalOk = ok && ip != null
                    val finalDetail = if (finalOk) "IP $ip" else if (ok) "no_tailscale_ip" else detail.take(120)
                    emitLog("Remote Tailscale restart: ok=$finalOk ($finalDetail)")
                    sendPeer("server.action_result", JSONObject().apply {
                        put("action", "restart_tailscale")
                        put("ok", finalOk)
                        put("detail", finalDetail)
                    })
                }
            }
            "server.restart_service" -> {
                emitLog("Remote command: restarting Tone Server service...")
                scope.launch {
                    val (uidCode, uidOut) = RootHelper.exec("id -u", 5)
                    if (uidCode != 0 || uidOut.trim() != "0") {
                        sendPeer("server.action_result", JSONObject().apply {
                            put("action", "restart_service")
                            put("ok", false)
                            put("detail", "no_root")
                        })
                        return@launch
                    }
                    sendPeer("server.action_result", JSONObject().apply {
                        put("action", "restart_service")
                        put("ok", true)
                        put("detail", "restarting")
                    })
                    delay(300L)
                    val (rc, out) = RootHelper.exec(ServerStabilityHelper.buildRestartServerServiceScript(packageName), 10)
                    if (rc != 0 || !out.contains("OK")) {
                        emitLog("Remote service restart failed ($rc): $out")
                        sendPeer("server.action_result", JSONObject().apply {
                            put("action", "restart_service")
                            put("ok", false)
                            put("detail", out.take(120).ifBlank { "restart_exit_$rc" })
                        })
                    }
                }
            }
            "webrtc.ice" -> {
                val cid = p.optString("call_id")
                val candidate = p.optString("candidate")
                val sdpMid = p.optString("sdp_mid").ifBlank { null }
                val mLineIndex = p.optInt("sdp_m_line_index", 0)
                scope.launch(rtcDispatcher) {
                    if (cid.isNotBlank() && diagEcho.hasActivePeerFor(cid)) {
                        diagEcho.addIceCandidate(candidate, sdpMid, mLineIndex)
                        return@launch
                    }
                    val activeId = webRtc.activeCallId
                    if (cid.isBlank() || (activeId != null && cid == activeId)) {
                        webRtc.addIceCandidate(candidate, sdpMid, mLineIndex)
                    } else {
                        bufferPreOfferIce(cid, candidate, sdpMid, mLineIndex)
                    }
                }
            }
        }
    }

    private fun loadCachedCfTurnFromConfig() {
        val raw = config.cfIceServersJson
        val updatedAt = config.cfIceUpdatedAtMs
        if (raw.isBlank() || updatedAt <= 0L) return
        if ((System.currentTimeMillis() - updatedAt) >= CF_ICE_CACHE_TTL_MS) return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        val parsed = SharedHelpers.parseIceServers(arr)
        if (hasTurnServer(parsed)) {
            cachedCfTurnIce = parsed
            if (activeMode == "cf" && dynamicIceServers.isEmpty()) {
                dynamicIceServers = parsed
                dynamicIceUpdatedMonoMs = monoMs()
            }
        }
    }

    private fun hasTurnServer(servers: List<PeerConnection.IceServer>): Boolean =
        servers.any { srv ->
            srv.urls.any { u -> u.startsWith("turn:", ignoreCase = true) || u.startsWith("turns:", ignoreCase = true) }
        }

    private fun cacheCfIceServers(arr: JSONArray) {
        val parsed = SharedHelpers.parseIceServers(arr)
        if (hasTurnServer(parsed)) {
            cachedCfTurnIce = parsed
            config.cfIceServersJson = arr.toString()
            config.cfIceUpdatedAtMs = System.currentTimeMillis()
            if (activeMode == "cf") {
                dynamicIceServers = parsed
                dynamicIceUpdatedMonoMs = monoMs()
            }
        }
    }

    private fun maybeRequestRelayIceRefresh() {
        if (activeMode != "cf" && activeMode != "vps") return
        val maxAge = if (activeMode == "cf") CF_ICE_BG_REFRESH_MS else 15 * 60_000L
        val emptyOrStale = dynamicIceServers.isEmpty() ||
            (activeMode == "cf" && !hasTurnServer(dynamicIceServers)) ||
            (monoMs() - dynamicIceUpdatedMonoMs) >= maxAge
        if (emptyOrStale) relayClient?.requestIceRefresh()
    }

    private fun parseIceServers(arr: JSONArray) {
        val out = SharedHelpers.parseIceServers(arr)
        if (out.isNotEmpty()) {
            dynamicIceServers = out
            dynamicIceUpdatedMonoMs = monoMs()
            if (activeMode == "cf" && hasTurnServer(out)) {
                cachedCfTurnIce = out
                config.cfIceServersJson = arr.toString()
                config.cfIceUpdatedAtMs = System.currentTimeMillis()
            }
        }
    }

    private fun resolveCallIceServers(mode: String, offerPayload: JSONObject? = null): List<PeerConnection.IceServer> {
        val batchIdx = offerPayload?.optInt("turn_batch", 0)?.coerceAtLeast(0) ?: 0
        if (mode == "vps" && dynamicIceServers.isNotEmpty()) {
            return dynamicIceServers
        }
        if (mode == "cf" || mode == "mqtt") {
            val stuns = if (mode == "cf") {
                listOf("stun:stun.cloudflare.com:3478")
            } else {
                listOf(
                    "stun:stun.cloudflare.com:3478",
                    "stun:stun.l.google.com:19302",
                    "stun:stun.sipnet.ru:3478"
                )
            }
            val out = stuns.map { PeerConnection.IceServer.builder(it).createIceServer() }.toMutableList()
            val cachedCfFresh = config.cfIceUpdatedAtMs > 0L &&
                (System.currentTimeMillis() - config.cfIceUpdatedAtMs) < CF_ICE_CACHE_TTL_MS
            if (!cachedCfFresh && cachedCfTurnIce.isNotEmpty()) {
                cachedCfTurnIce = emptyList()
            }
            val cfTurnList = when {
                mode == "cf" && hasTurnServer(dynamicIceServers) -> dynamicIceServers
                cachedCfFresh && hasTurnServer(cachedCfTurnIce) -> cachedCfTurnIce
                else -> emptyList()
            }
            val cfBuiltInAvailable = cfTurnList.isNotEmpty()
            val profiles = config.getTransportProfiles()
            val channelProf = profiles.firstOrNull { it.id == activeProfileId && it.type == mode }
                ?: profiles.firstOrNull { it.type == mode }
            val resolved = TurnProfile.resolveForChannel(
                customLibrary = config.getTurnProfiles(),
                channelProfile = channelProf,
                cfBuiltInAvailable = cfBuiltInAvailable
            )
            val batch = TurnProfile.selectEnabledBatch(resolved, batchIndex = batchIdx, batchSize = 2)
                .ifEmpty { TurnProfile.selectEnabledBatch(resolved, batchIndex = 0, batchSize = 2) }
            for (tp in batch) {
                if (tp.isBuiltInCf) {
                    out.addAll(cfTurnList.filter { srv ->
                        srv.urls.any { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
                    })
                } else {
                    val safeTurn = SharedHelpers.sanitizeTurnUrl(tp.url) ?: continue
                    val b = PeerConnection.IceServer.builder(safeTurn)
                    if (tp.user.isNotBlank() && tp.pass.isNotBlank()) {
                        b.setUsername(tp.user).setPassword(tp.pass)
                    }
                    out.add(b.createIceServer())
                }
            }
            // Fallback for older clients that only populated legacy turnUrl without syncing turn_profiles
            if (batch.isEmpty()) {
                val legacyUrl = channelProf?.turnUrl?.ifBlank { if (mode == "mqtt") config.turnUrl else "" }.orEmpty()
                val legacyUser = channelProf?.turnUser?.ifBlank { if (mode == "mqtt") config.turnUser else "" }.orEmpty()
                val legacyPass = channelProf?.turnPass?.ifBlank { if (mode == "mqtt") config.turnPass else "" }.orEmpty()
                SharedHelpers.sanitizeTurnUrl(legacyUrl)?.let { cleanTurn ->
                    val b = PeerConnection.IceServer.builder(cleanTurn)
                    if (legacyUser.isNotBlank() && legacyPass.isNotBlank()) {
                        b.setUsername(legacyUser).setPassword(legacyPass)
                    }
                    out.add(b.createIceServer())
                }
                if (mode == "cf" && cfTurnList.isNotEmpty()) {
                    out.addAll(cfTurnList.filter { srv ->
                        srv.urls.any { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
                    })
                }
            }
            return out
        }
        return defaultIceServers()
    }

    private fun defaultIceServers(): List<PeerConnection.IceServer> {
        if (activeMode == "cf" || activeMode == "mqtt") {
            return resolveCallIceServers(activeMode, null)
        }
        if (activeMode == "vps" && dynamicIceServers.isNotEmpty()) {
            return dynamicIceServers
        }
        val stunUrls = when (activeMode) {
            "p2p" -> buildList {
                val tsIp = BridgeConfig.detectTailscaleIp()
                if (!tsIp.isNullOrBlank()) {
                    val host = if (':' in tsIp) "[$tsIp]" else tsIp
                    val port = p2pServer?.port ?: config.p2pPort
                    add("stun:$host:$port")
                }
                add("stun:stun.cloudflare.com:3478")
                add("stun:stun.l.google.com:19302")
            }
            else -> listOf("stun:stun.l.google.com:19302")
        }
        return stunUrls.map { PeerConnection.IceServer.builder(it).createIceServer() }
    }

    private fun deliverSmsWithAckRetries(payload: JSONObject, simSlot: Int, sendInitial: Boolean = true) {
        val extId = payload.optString("external_id").trim()
        var job: Job? = null
        if (extId.isNotBlank()) {
            unackedSmsJobs.remove(extId)?.cancel()
            lateinit var retryJob: Job
            retryJob = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val retryDelays = listOf(2_500L, 3_500L) // 2.5s and 6.0s cumulative
                    for (waitMs in retryDelays) {
                        delay(waitMs)
                        if (!isRunning || unackedSmsJobs[extId] !== retryJob) return@launch
                        if (!pcOnline) return@launch
                        sendPeer("sms.incoming", payload)
                    }
                    // Backward compatibility: if connected client predates sms.ack, drop from disk after retries so it won't loop on reconnect.
                    if (!clientSupportsSmsAck && pcOnline && unackedSmsJobs[extId] === retryJob) {
                        removePendingSmsByIds(setOf(extId))
                    }
                } finally {
                    unackedSmsJobs.remove(extId, retryJob)
                }
            }
            job = retryJob
            unackedSmsJobs[extId] = retryJob
        }
        if (sendInitial) {
            val sent = sendPeer("sms.incoming", payload)
            if (sent) emitLog("Incoming SMS (SIM ${simSlot + 1}) sent")
        }
        job?.start()
    }

    private fun removePendingSmsByIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(pendingSmsLock) {
            if (!pendingSmsFile.exists()) return
            val latest = runCatching { JSONArray(pendingSmsFile.readText()) }.getOrDefault(JSONArray())
            val remaining = JSONArray()
            val cutoff = System.currentTimeMillis() - PENDING_SMS_MAX_AGE_MS
            for (i in 0 until latest.length()) {
                val obj = latest.optJSONObject(i) ?: continue
                val id = obj.optString("external_id")
                val queuedAt = obj.optLong("queued_at", obj.optLong("ts", System.currentTimeMillis()))
                if (id !in ids && queuedAt >= cutoff) remaining.put(obj)
            }
            runCatching {
                if (remaining.length() == 0) pendingSmsFile.delete()
                else writePendingSmsAtomic(remaining.toString())
            }
        }
    }

    private fun queuePendingSms(payload: JSONObject) {
        val extId = payload.optString("external_id").trim()
        synchronized(pendingSmsLock) {
            val arr = runCatching {
                if (pendingSmsFile.exists()) JSONArray(pendingSmsFile.readText()) else JSONArray()
            }.getOrDefault(JSONArray())
            var dup = false
            if (extId.isNotBlank()) {
                for (i in 0 until arr.length()) {
                    if (arr.optJSONObject(i)?.optString("external_id") == extId) {
                        dup = true
                        break
                    }
                }
            }
            if (!dup) arr.put(payload)
            val trimmed = JSONArray()
            val start = (arr.length() - MAX_PENDING_SMS).coerceAtLeast(0)
            for (i in start until arr.length()) trimmed.put(arr.get(i))
            runCatching { writePendingSmsAtomic(trimmed.toString()) }
        }
    }

    private fun writePendingSmsAtomic(json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val tmp = File(filesDir, "pending_sms.json.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmp.renameTo(pendingSmsFile)) {
            FileOutputStream(pendingSmsFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            tmp.delete()
        }
    }

    private fun flushPendingSms() {
        if (!pcOnline) return
        if (!flushingPendingSms.compareAndSet(false, true)) return
        try {
            val items = synchronized(pendingSmsLock) {
                if (!pendingSmsFile.exists()) return
                try {
                    JSONArray(pendingSmsFile.readText())
                } catch (e: JSONException) {
                    emitLog("Corrupt pending_sms.json removed: ${e.message}")
                    runCatching { pendingSmsFile.delete() }
                    return
                } catch (_: Exception) {
                    return
                }
            }
            if (items.length() == 0) return
            val sentIds = mutableSetOf<String>()
            val cutoff = System.currentTimeMillis() - PENDING_SMS_MAX_AGE_MS
            val expiredIds = mutableSetOf<String>()
            for (i in 0 until items.length()) {
                if (!pcOnline) break
                val obj = items.optJSONObject(i) ?: continue
                val extId = obj.optString("external_id")
                val queuedAt = obj.optLong("queued_at", obj.optLong("ts", System.currentTimeMillis()))
                if (queuedAt < cutoff && extId.isNotBlank()) {
                    expiredIds.add(extId)
                    continue
                }
                if (sendPeer("sms.incoming", obj) && extId.isNotBlank()) {
                    sentIds.add(extId)
                    if (clientSupportsSmsAck && unackedSmsJobs[extId]?.isActive != true) {
                        val slot = obj.optInt("sim_slot", 0)
                        deliverSmsWithAckRetries(obj, slot, sendInitial = false)
                    }
                }
            }
            if (expiredIds.isNotEmpty()) removePendingSmsByIds(expiredIds)
            if (sentIds.isEmpty()) return
            // New clients remove entries upon sms.ack; legacy clients without sms.ack remove after flush.
            if (!clientSupportsSmsAck) {
                removePendingSmsByIds(sentIds)
            }
            emitLog("Flushed queued SMS: ${sentIds.size}")
        } finally {
            flushingPendingSms.set(false)
        }
    }

    private suspend fun ensureProbeP2pBound(target: TransportProfile): P2pWsServer? {
        val bindPort = target.p2pPort.coerceIn(1024, 65534)
        val bindToken = target.e2eKey.ifBlank { config.bearerToken }
        synchronized(transportLock) {
            val existing = probeP2pServer
            if (existing != null && existing.port == bindPort) {
                probeTargetProfile = target
                return existing
            }
        }
        val bindReady = CompletableDeferred<Boolean>()
        var createdRef: P2pWsServer? = null
        val created = synchronized(transportLock) {
            if (!isRunning) return null
            stopProbeP2pLocked()
            stopPassiveOfflineP2pLocked(stopAsync = false)
            val srv = P2pWsServer(
                port = bindPort,
                expectedToken = bindToken,
                onClientMessage = { type, payload ->
                    val self = createdRef ?: return@P2pWsServer
                    if (probeP2pServer === self && type == "transport.p2p_commit") {
                        commitProbeP2pSwitch(self, probeTargetProfile ?: target)
                        return@P2pWsServer
                    }
                    if (p2pServer === self && activeMode == "p2p") {
                        if (!pcOnline) onClientPresenceChanged(true)
                        handlePeerMessage(type, payload)
                    }
                },
                onClientCountChange = { count ->
                    val self = createdRef ?: return@P2pWsServer
                    if (probeP2pServer === self) {
                        if (count > 0) {
                            val tid = probeTargetProfile?.id ?: target.id
                            self.sendToClients("p2p.probe_ok", JSONObject().put("profile_id", tid))
                            emitLog("P2P probe client authenticated — sent p2p.probe_ok")
                        }
                        return@P2pWsServer
                    }
                    if (p2pServer !== self || activeMode != "p2p") return@P2pWsServer
                    handleActiveP2pCountChange(bindPort, count)
                },
                onLog = { emitLog(it) },
                onPairRedeem = { candidate -> redeemPairSession(candidate, "p2p") },
                onStarted = {
                    bindReady.complete(true)
                    val self = createdRef
                    if (self != null && p2pServer === self && activeMode == "p2p") wssConnected = true
                },
                onFatalError = { ex ->
                    bindReady.complete(false)
                    val self = createdRef
                    if (self != null && p2pServer === self && activeMode == "p2p") {
                        wssConnected = false
                        emitLog("P2P WS fatal error: ${ex.message}")
                        if (isRunning) scheduleP2pRetry(self)
                    }
                }
            )
            createdRef = srv
            probeP2pServer = srv
            probeTargetProfile = target
            scope.launch {
                runCatching {
                    synchronized(transportLock) {
                        if (!isRunning || probeP2pServer !== srv) {
                            bindReady.complete(false)
                            return@launch
                        }
                        srv.start()
                    }
                }.onFailure {
                    emitLog("P2P probe start err: ${it.message}")
                    bindReady.complete(false)
                }
            }
            srv
        }
        val boundOk = withTimeoutOrNull(3_500L) { bindReady.await() } == true
        if (!boundOk || !isRunning) {
            synchronized(transportLock) {
                if (probeP2pServer === created) stopProbeP2pLocked()
            }
            return null
        }
        return created
    }

    private fun armProbeCleanupTimer(targetId: String, ttlMs: Long = 25_000L) {
        probeCleanupJob?.cancel()
        probeCleanupJob = scope.launch {
            delay(ttlMs)
            synchronized(transportLock) {
                if (probeP2pServer != null && activeMode != "p2p" &&
                    (probeTargetProfile?.id == targetId || pendingSwitchTargetId == targetId)
                ) {
                    emitLog("P2P probe expired (${ttlMs / 1000}s) — closing temporary listener, staying on $activeMode")
                    stopProbeP2pLocked()
                    if (pendingSwitchTargetId == targetId) {
                        pendingSwitchTargetId = null
                        pendingSwitchRollbackProfile = null
                        pendingSwitchP2pReady = false
                    }
                }
            }
        }
    }

    private fun commitProbeP2pSwitch(srv: P2pWsServer, target: TransportProfile) {
        val oldMqtt: MqttE2eClient?
        val oldRelay: CfE2eWsClient?
        val oldP2p: P2pWsServer?
        synchronized(transportLock) {
            if (!isRunning || probeP2pServer !== srv) return
            oldMqtt = mqttClient
            oldRelay = relayClient
            oldP2p = p2pServer
            mqttReconnectJob?.cancel()
            mqttReconnectJob = null
            mqttClient = null
            relayClient = null
            dynamicIceServers = emptyList()
            activeRelayClientToken = ""
            probeCleanupJob?.cancel()
            probeCleanupJob = null
            probeP2pServer = null
            probeTargetProfile = null
            stopStagingRelayLocked()
            stopPassiveOfflineP2pLocked()
            managedSwitchRollbackJob?.cancel()
            managedSwitchRollbackJob = null
            pendingSwitchRollbackProfile = null
            pendingSwitchTargetId = null
            pendingSwitchP2pReady = false

            val enabledTarget = target.copy(enabled = true)
            config.upsertProfile(enabledTarget)
            config.applyProfile(enabledTarget)
            p2pServer = srv
            activeMode = "p2p"
            activeProfileId = enabledTarget.id
            activeBearerToken = config.bearerToken
            wssConnected = true
            lastClientCount = 1
            onClientPresenceChanged(true)
            updateServer?.stop()
            updateServer = BridgeUpdateServer(this, config.p2pPort + 1, config.bearerToken) { emitLog(it) }.also { it.start() }
            stunServer?.stop()
            stunServer = P2pStunServer(config.p2pPort) { emitLog(it) }.also { it.start() }
            updateNotification(getString(R.string.notif_p2p_clients, config.p2pPort, 1))
        }
        emitLog("Transport -> ${target.displayTitle()} (p2p, verified make-before-break :${config.p2pPort})")
        sendPeer("phone.welcome", buildPhoneWelcome())
        sendPeer("phone.telemetry", buildTelemetry())
        scope.launch { flushPendingSms() }
        // Disconnect the previous relay on a detached coroutine so nothing can cancel cleanup.
        scope.launch {
            delay(150L)
            runCatching { oldMqtt?.disconnect() }
            runCatching { oldRelay?.disconnect() }
            if (oldP2p != null && oldP2p !== srv) runCatching { oldP2p.stop(400) }
        }
    }

    private suspend fun handleManagedSwitchToP2p(
        target: TransportProfile,
        previous: TransportProfile?
    ) {
        var tsIp = BridgeConfig.detectTailscaleIp()
        if (tsIp == null) {
            sendPeer("transport.switch_preparing", JSONObject().apply {
                put("profile_id", target.id)
                put("reason", "waking_tailscale")
            })
            emitLog("Switch -> Tailscale: no IP, attempting auto-reconnect...")
            ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = false)
            for (i in 0 until 7) {
                if (!isRunning || pendingSwitchTargetId != target.id) return
                tsIp = BridgeConfig.detectTailscaleIp()
                if (tsIp != null) break
                delay(1_000L)
            }
            if (tsIp == null) {
                emitLog("Switch -> Tailscale rejected: no Tailscale IP after wake-up")
                if (pendingSwitchTargetId == target.id) {
                    pendingSwitchTargetId = null
                    pendingSwitchRollbackProfile = null
                }
                sendPeer("transport.switch_rejected", JSONObject().apply {
                    put("profile_id", target.id)
                    put("reason", "no_tailscale_ip")
                })
                return
            }
            emitLog("Switch -> Tailscale woke up: IP $tsIp")
        } else {
            // Immediately ACK so Client doesn't time out while P2P probe socket binds (can take 1-3s).
            sendPeer("transport.switch_preparing", JSONObject().apply {
                put("profile_id", target.id)
                put("reason", "binding_p2p")
            })
        }

        // Make-before-break: open temporary P2P probe listener while keeping the active relay 100% live.
        val probeSrv = ensureProbeP2pBound(target)
        if (probeSrv == null || !isRunning || pendingSwitchTargetId != target.id) {
            if (pendingSwitchTargetId == target.id) {
                pendingSwitchTargetId = null
                pendingSwitchRollbackProfile = null
            }
            emitLog("Switch -> Tailscale rejected: P2P bind failed on :${target.p2pPort}")
            sendPeer("transport.switch_rejected", JSONObject().apply {
                put("profile_id", target.id)
                put("reason", "p2p_bind_failed")
            })
            return
        }

        pendingSwitchRollbackProfile = previous
        pendingSwitchP2pReady = true
        armProbeCleanupTimer(target.id, 25_000L)
        emitLog("P2P probe ready on $tsIp:${probeSrv.port} — waiting for client verification")
        sendPeer("transport.p2p_probe_ready", JSONObject().apply {
            put("profile_id", target.id)
            put("target", target.type)
            put("addr", "$tsIp:${probeSrv.port}")
            put("p2p_port", probeSrv.port)
            put("round", 1)
            put("ready", true)
            put("mbb", true)
        })
    }

    private suspend fun handleManagedSwitchToRelay(
        target: TransportProfile,
        previous: TransportProfile?
    ) {
        sendPeer("transport.switch_preparing", JSONObject().apply {
            put("profile_id", target.id)
            put("target", target.type)
            put("reason", "staging_relay")
        })
        emitLog("MBB switch -> ${target.displayTitle()} (${target.type}): staging while keeping $activeMode online...")

        val handle = StagingRelayHandle(target = target, previous = previous)
        val started = synchronized(transportLock) {
            if (!isRunning || pendingSwitchTargetId != target.id) return@synchronized false
            stopStagingRelayLocked()
            stopPassiveOfflineP2pLocked()
            stagingRelay = handle
            when (target.type) {
                "cf", "vps" -> {
                    val mode = target.type
                    val label = if (mode == "vps") "VPS" else "Cloudflare"
                    var c: CfE2eWsClient? = null
                    val created = CfE2eWsClient(
                        config = config,
                        mode = mode,
                        profile = target,
                        onControl = { type, p ->
                            val cur = c ?: return@CfE2eWsClient
                            val routeActive = synchronized(transportLock) {
                                when {
                                    relayClient === cur -> true
                                    stagingRelay === handle && !handle.cancelled.get() -> false
                                    else -> return@CfE2eWsClient
                                }
                            }
                            if (routeActive) {
                                handleActiveRelayControl(mode, label, type, p)
                                return@CfE2eWsClient
                            }
                            when (type) {
                                "relay.welcome" -> {
                                    val ct = p.optString("client_token").trim()
                                    if (ct.isNotBlank()) handle.relayClientToken = ct
                                    p.optJSONArray("ice_servers")?.let { handle.lastIceServers = it }
                                    recordServerChannelHealth(mode, true)
                                    handle.ready = true
                                    handle.readyDeferred.complete(true to "relay.welcome")
                                    if (handle.switchingSent.get() && p.optBoolean("pc_online", false)) {
                                        handle.clientPresenceSeen = true
                                        handle.clientArrivedDeferred.complete("relay.welcome")
                                    }
                                }
                                "relay.presence" -> {
                                    if (p.optBoolean("online", false) && handle.switchingSent.get()) {
                                        handle.clientPresenceSeen = true
                                        handle.clientArrivedDeferred.complete("relay.presence")
                                    }
                                }
                                "relay.ice" -> p.optJSONArray("ice_servers")?.let { handle.lastIceServers = it }
                            }
                        },
                        onMessage = { type, payload ->
                            val cur = c ?: return@CfE2eWsClient
                            val routeActive = synchronized(transportLock) {
                                when {
                                    relayClient === cur -> true
                                    stagingRelay === handle && !handle.cancelled.get() -> {
                                        if (handle.bufferedMessages.size < 32) {
                                            handle.bufferedMessages.add(type to payload)
                                        }
                                        false
                                    }
                                    else -> return@CfE2eWsClient
                                }
                            }
                            if (routeActive) {
                                handleActiveRelayMessage(type, payload)
                            } else {
                                handle.clientVerifiedE2e = true
                                handle.ready = true
                                handle.readyDeferred.complete(true to "client_msg")
                                handle.clientArrivedDeferred.complete(type)
                            }
                        },
                        onStateChange = { connected, detail ->
                            val cur = c ?: return@CfE2eWsClient
                            recordServerChannelHealth(mode, connected)
                            val routeActive = synchronized(transportLock) {
                                when {
                                    relayClient === cur -> true
                                    stagingRelay === handle && !handle.cancelled.get() -> false
                                    else -> return@CfE2eWsClient
                                }
                            }
                            if (routeActive) {
                                handleActiveRelayState(mode, label, cur, connected, detail)
                                return@CfE2eWsClient
                            }
                            if (connected) {
                                emitLog("[MBB] $detail")
                                scope.launch {
                                    delay(STAGING_WS_WELCOME_GRACE_MS)
                                    if (stagingRelay === handle && !handle.cancelled.get() && cur.isConnected && !handle.ready) {
                                        handle.ready = true
                                        handle.readyDeferred.complete(true to "wss_open")
                                    }
                                }
                            } else if (!handle.ready) {
                                handle.readyDeferred.complete(false to detail)
                            } else {
                                emitLog("[MBB] Staging $label closed during handoff: $detail")
                            }
                        },
                        onLog = { msg ->
                            val cur = c
                            if (cur != null && (relayClient === cur || stagingRelay === handle)) emitLog(msg)
                        }
                    )
                    c = created
                    handle.relayClient = created
                    created.connect()
                    true
                }
                "mqtt" -> {
                    val mqttFailures = AtomicInteger(0)
                    var c: MqttE2eClient? = null
                    val created = MqttE2eClient(
                        role = "server",
                        secret = target.e2eKey.ifBlank { config.bearerToken },
                        customBrokerUrl = target.mqttBrokerUrl,
                        initialBrokerIdx = config.lastWorkingMqttBrokerIdx,
                        onBrokerConfirmed = { idx -> config.lastWorkingMqttBrokerIdx = idx },
                        onMessage = { type, payload ->
                            val cur = c ?: return@MqttE2eClient
                            val routeActive = synchronized(transportLock) {
                                when {
                                    mqttClient === cur -> true
                                    stagingRelay === handle && !handle.cancelled.get() -> {
                                        if (handle.bufferedMessages.size < 32) {
                                            handle.bufferedMessages.add(type to payload)
                                        }
                                        false
                                    }
                                    else -> return@MqttE2eClient
                                }
                            }
                            if (routeActive) {
                                handleActiveMqttMessage(type, payload)
                            } else {
                                handle.clientVerifiedE2e = true
                                handle.ready = true
                                handle.readyDeferred.complete(true to "client_msg")
                                handle.clientArrivedDeferred.complete(type)
                            }
                        },
                        onStateChange = { connected, detail ->
                            val cur = c ?: return@MqttE2eClient
                            val routeActive = synchronized(transportLock) {
                                when {
                                    mqttClient === cur -> true
                                    stagingRelay === handle && !handle.cancelled.get() -> false
                                    else -> return@MqttE2eClient
                                }
                            }
                            if (routeActive) {
                                handleActiveMqttState(connected, detail)
                                return@MqttE2eClient
                            }
                            if (connected) {
                                emitLog("[MBB] $detail")
                                handle.ready = true
                                handle.readyDeferred.complete(true to "mqtt_ready")
                            } else if (!handle.ready) {
                                if (target.mqttBrokerUrl.isBlank() && mqttFailures.incrementAndGet() == 1 && cur.stepFallbackBroker()) {
                                    emitLog("[MBB] MQTT broker failed ($detail) — trying fallback broker")
                                } else {
                                    handle.readyDeferred.complete(false to detail)
                                }
                            } else {
                                emitLog("[MBB] Staging MQTT closed during handoff: $detail")
                            }
                        },
                        onLog = { msg ->
                            val cur = c
                            if (cur != null && (mqttClient === cur || stagingRelay === handle)) emitLog(msg)
                        }
                    )
                    c = created
                    handle.mqttClient = created
                    created.connect()
                    true
                }
                else -> {
                    stagingRelay = null
                    false
                }
            }
        }
        if (!started) {
            synchronized(transportLock) {
                if (stagingRelay === handle) stopStagingRelayLocked()
            }
            if (pendingSwitchTargetId == target.id) {
                pendingSwitchTargetId = null
                pendingSwitchRollbackProfile = null
                sendPeer("transport.switch_failed", buildTransportSwitchFailedPayload(target, "unsupported_target"))
            }
            return
        }

        val (stageOk, stageDetail) = withTimeoutOrNull(STAGING_READY_TIMEOUT_MS) {
            handle.readyDeferred.await()
        } ?: (false to "timeout")

        val outcome = decideMbbStageOutcome(
            isRunning = isRunning,
            cancelled = handle.cancelled.get() || pendingSwitchTargetId != target.id,
            stagingReady = stageOk,
            clientArrivedEarly = handle.clientArrivedDeferred.isCompleted
        )
        when (outcome) {
            MbbStageOutcome.ABORT_SUPERSEDED -> {
                synchronized(transportLock) {
                    if (stagingRelay === handle) stopStagingRelayLocked()
                }
                return
            }
            MbbStageOutcome.FAIL_KEEP_OLD -> {
                synchronized(transportLock) {
                    if (stagingRelay === handle) stopStagingRelayLocked()
                }
                if (pendingSwitchTargetId == target.id) {
                    pendingSwitchTargetId = null
                    pendingSwitchRollbackProfile = null
                }
                emitLog("MBB switch -> ${target.displayTitle()} failed ($stageDetail) — staying on $activeMode")
                sendPeer("transport.switch_failed", buildTransportSwitchFailedPayload(target, stageDetail))
                return
            }
            MbbStageOutcome.PROMOTE_NOW, MbbStageOutcome.WAIT_GRACE_AND_PROMOTE -> {
                handle.switchingSent.set(true)
                val ackSent = sendPeer("transport.switching", buildTransportSwitchingPayload(target, ready = true, mbb = true))
                if (!ackSent && !handle.clientArrivedDeferred.isCompleted) {
                    synchronized(transportLock) {
                        if (stagingRelay === handle) stopStagingRelayLocked()
                    }
                    if (pendingSwitchTargetId == target.id) {
                        pendingSwitchTargetId = null
                        pendingSwitchRollbackProfile = null
                    }
                    emitLog("MBB switch -> ${target.displayTitle()} aborted: old transport lost before ACK")
                    synchronized(transportLock) { syncPassiveOfflineP2pLocked() }
                    return
                }
                emitLog("MBB staging ${target.displayTitle()} ready ($stageDetail) — sent transport.switching over $activeMode")
                if (target.type == "mqtt") {
                    scope.launch {
                        delay(1_000L)
                        if (stagingRelay === handle && !handle.cancelled.get() && !handle.clientArrivedDeferred.isCompleted) {
                            handle.mqttClient?.send("phone.telemetry", buildTelemetry())
                        }
                    }
                }
                if (outcome == MbbStageOutcome.PROMOTE_NOW) {
                    // Brief flush window so transport.switching leaves the old socket cleanly.
                    delay(150L)
                } else {
                    withTimeoutOrNull(STAGING_HANDOFF_GRACE_MS) {
                        handle.clientArrivedDeferred.await()
                    }
                }
                if (!isRunning || handle.cancelled.get() || pendingSwitchTargetId != target.id) {
                    synchronized(transportLock) {
                        if (stagingRelay === handle) stopStagingRelayLocked()
                    }
                    return
                }
                val promoted = promoteStagingRelay(handle)
                if (!promoted) return
                if (handle.clientVerifiedE2e) return
                delay(FailoverScheduler.MANAGED_SWITCH_ROLLBACK_MS)
                val rb = pendingSwitchRollbackProfile
                if (rb != null && pendingSwitchTargetId == target.id) {
                    emitLog("Switch to ${target.displayTitle()} unconfirmed — rolling back to ${rb.displayTitle()}")
                    pendingSwitchRollbackProfile = null
                    pendingSwitchTargetId = null
                    switchActiveProfile(rb)
                }
            }
        }
    }

    private fun promoteStagingRelay(handle: StagingRelayHandle): Boolean {
        val target = handle.target
        var oldRelay: CfE2eWsClient? = null
        var oldMqtt: MqttE2eClient? = null
        var oldP2p: P2pWsServer? = null
        var oldUpdate: BridgeUpdateServer? = null
        var oldStun: P2pStunServer? = null
        var drained: List<Pair<String, JSONObject>> = emptyList()
        var promotedConnected = false
        val confirmedByE2e = handle.clientVerifiedE2e
        val hasClientPresence = confirmedByE2e || handle.clientPresenceSeen
        synchronized(transportLock) {
            if (!isRunning || stagingRelay !== handle || handle.cancelled.get()) return false
            stagingRelay = null
            oldRelay = relayClient?.takeIf { it !== handle.relayClient }
            oldMqtt = mqttClient?.takeIf { it !== handle.mqttClient }
            oldP2p = p2pServer
            oldUpdate = updateServer
            oldStun = stunServer
            stopOfflineRaceLocked(resetCollapsed = true)
            stopProbeP2pLocked()
            stopPassiveOfflineP2pLocked()
            mqttReconnectJob?.cancel(); mqttReconnectJob = null
            p2pRetryJob?.cancel(); p2pRetryJob = null

            relayClient = handle.relayClient
            mqttClient = handle.mqttClient
            p2pServer = null
            updateServer = null
            stunServer = null
            lastClientCount = 0
            dynamicIceServers = emptyList()

            val winClientTok = handle.relayClientToken
            val enabledTarget = target.copy(
                enabled = true,
                relayClientToken = winClientTok.ifBlank { target.relayClientToken }
            )
            config.upsertProfile(enabledTarget)
            config.applyProfile(enabledTarget)
            activeMode = enabledTarget.type
            activeProfileId = enabledTarget.id
            activeBearerToken = config.bearerToken
            activeRelayClientToken = winClientTok
            when (enabledTarget.type) {
                "cf" -> {
                    activeCfWorkerUrl = config.cfWorkerUrl
                    activeCfPhoneToken = config.cfPhoneToken
                }
                "vps" -> {
                    activeVpsUrl = config.serverBaseUrl
                    activeVpsPhoneToken = config.vpsPhoneToken
                }
                "mqtt" -> activeMqttBrokerUrl = config.mqttBrokerUrl
            }
            handle.lastIceServers?.let { parseIceServers(it) }
            promotedConnected = handle.relayClient?.isConnected == true || handle.mqttClient?.isConnected == true
            wssConnected = promotedConnected
            lastRelayClientSeenMs = monoMs()
            lastMqttClientSeenMs = monoMs()
            drained = handle.bufferedMessages.toList()
            handle.bufferedMessages.clear()
            if (confirmedByE2e) {
                pendingSwitchRollbackProfile = null
                pendingSwitchTargetId = null
                pendingSwitchP2pReady = false
            } else {
                pendingSwitchRollbackProfile = handle.previous
            }
            onClientPresenceChanged(hasClientPresence)
            val uiLabel = getString(
                when (enabledTarget.type) {
                    "mqtt" -> R.string.mode_mqtt
                    "vps" -> R.string.mode_vps
                    else -> R.string.mode_cf
                }
            )
            updateNotification(
                getString(
                    if (promotedConnected) R.string.notif_relay_online else R.string.notif_relay_reconnecting,
                    uiLabel
                )
            )
        }
        emitLog("Transport -> ${target.displayTitle()} (${target.type}, MBB ${if (confirmedByE2e) "verified" else "promoted"})")
        if (!promotedConnected) {
            scheduleMqttReconnect()
        } else if (drained.isEmpty() && (target.type == "mqtt" || hasClientPresence)) {
            sendPeer("phone.telemetry", buildTelemetry())
        }
        for ((msgType, msgPayload) in drained) {
            if (target.type == "mqtt") handleActiveMqttMessage(msgType, msgPayload)
            else handleActiveRelayMessage(msgType, msgPayload)
        }
        scope.launch {
            delay(200L)
            runCatching { oldRelay?.disconnect() }
            runCatching { oldMqtt?.disconnect() }
            runCatching { oldP2p?.stop(400) }
            runCatching { oldUpdate?.stop() }
            runCatching { oldStun?.stop() }
        }
        return true
    }

    private suspend fun handleP2pProbeWakeRetry(target: TransportProfile) {
        if (!isRunning || activeMode == "p2p") return
        probeCleanupJob?.cancel()
        pendingSwitchP2pReady = false
        emitLog("P2P probe round 1 unreachable — hard-restarting Tailscale while keeping $activeMode online...")
        sendPeer("transport.switch_preparing", JSONObject().apply {
            put("profile_id", target.id)
            put("reason", "waking_tailscale")
        })
        ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = true)
        var tsIp: String? = null
        for (i in 0 until 8) {
            if (!isRunning || activeMode == "p2p") return
            tsIp = BridgeConfig.detectTailscaleIp()
            if (tsIp != null) break
            delay(1_000L)
        }
        if (tsIp == null) {
            emitLog("P2P wake retry failed: no Tailscale IP — staying on $activeMode")
            synchronized(transportLock) { stopProbeP2pLocked() }
            pendingSwitchTargetId = null
            pendingSwitchRollbackProfile = null
            sendPeer("transport.switch_rejected", JSONObject().apply {
                put("profile_id", target.id)
                put("reason", "no_tailscale_ip")
            })
            return
        }
        val probeSrv = ensureProbeP2pBound(target)
        if (probeSrv == null || !isRunning || activeMode == "p2p") {
            synchronized(transportLock) { stopProbeP2pLocked() }
            pendingSwitchTargetId = null
            pendingSwitchRollbackProfile = null
            sendPeer("transport.switch_rejected", JSONObject().apply {
                put("profile_id", target.id)
                put("reason", "p2p_bind_failed")
            })
            return
        }
        pendingSwitchP2pReady = true
        armProbeCleanupTimer(target.id, 20_000L)
        emitLog("P2P probe round 2 ready on $tsIp:${probeSrv.port}")
        sendPeer("transport.p2p_probe_ready", JSONObject().apply {
            put("profile_id", target.id)
            put("target", target.type)
            put("addr", "$tsIp:${probeSrv.port}")
            put("p2p_port", probeSrv.port)
            put("round", 2)
            put("ready", true)
            put("mbb", true)
        })
    }

    private fun applySettings(s: JSONObject, fromClient: Boolean = false) {
        if (s.has("routing_mode")) config.routingMode = s.optString("routing_mode")
        if (s.has("charge_limit_enabled")) {
            setChargeLimitEnabled(
                s.optBoolean("charge_limit_enabled", config.chargeLimitEnabled),
                notifyClientAction = fromClient
            )
        }
        if (s.has("oem_killer_disabled")) {
            setOemKillerDisabled(
                s.optBoolean("oem_killer_disabled", config.oemKillerDisabled),
                notifyClientAction = fromClient
            )
        }
    }

    fun setOemKillerDisabled(disabled: Boolean, notifyClientAction: Boolean = false) {
        val prev = config.oemKillerDisabled
        config.oemKillerDisabled = disabled
        scope.launch {
            val info = ServerStabilityHelper.detectOemKiller()
            val (ok, msg) = ServerStabilityHelper.setOemKillerDisabled(disabled)
            if (!ok) config.oemKillerDisabled = prev
            emitLog("OEM killer (${if (disabled) "off" else "on"}): ok=$ok ($msg)")
            sendPeer("settings.updated", settingsJson())
            sendPeer("phone.telemetry", buildTelemetry())
            if (notifyClientAction) {
                sendPeer("server.action_result", JSONObject().apply {
                    put("action", "oem_killer")
                    put("ok", ok)
                    put("enabled", config.oemKillerDisabled)
                    put("name", info?.displayName ?: "OEM PowerKeeper")
                    put("detail", msg.take(120))
                })
            }
        }
    }

    fun setChargeLimitEnabled(enabled: Boolean, notifyClientAction: Boolean = false) {
        config.chargeLimitEnabled = enabled
        scope.launch {
            val b = readBatteryInfo()
            val res = chargeLimit.setEnabled(enabled, b.pct, b.plugged, b.activelyCharging)
            sendPeer("settings.updated", settingsJson())
            sendPeer("phone.telemetry", buildTelemetry(b))
            if (notifyClientAction) {
                sendPeer("server.action_result", JSONObject().apply {
                    put("action", "charge_limit")
                    put("ok", res.ok)
                    put("enabled", res.enabled)
                    put("state", res.state)
                    put("detail", res.detail.take(120))
                })
            }
            if (enabled && res.ok) {
                compat.maybeStartFirstEnableBackgroundAutoTune(
                    plugged = b.plugged,
                    inCall = BridgeInCallService.currentCall != null
                )
            }
        }
    }

    private fun settingsJson(): JSONObject = JSONObject().apply {
        put("routing_mode", config.routingMode)
        put("charge_limit_enabled", config.chargeLimitEnabled)
        put("oem_killer_disabled", config.oemKillerDisabled)
    }

    private data class BatterySnapshot(
        val pct: Int,
        val plugged: Boolean,
        val activelyCharging: Boolean,
        val tempC: Double
    )

    private fun telemetryChangeSignature(t: JSONObject): String = listOf(
        t.optInt("battery_pct", -1),
        t.optBoolean("is_charging", false),
        t.optBoolean("battery_plugged", false),
        t.optString("net_type"),
        t.optString("routing_mode"),
        t.optBoolean("charge_limit_enabled", false),
        t.optBoolean("charge_limit_paused", false),
        t.optBoolean("charge_autotune_running", false),
        t.optString("charge_limit_mode"),
        t.optBoolean("oem_killer_disabled", false),
        t.optString("active_call_id"),
        t.optLong("last_ota_seq", 0L),
        t.optJSONArray("sims")?.toString().orEmpty()
    ).joinToString("|")

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            var lastIceRefreshMonoMs = monoMs()
            var lastTelemetrySentMonoMs = 0L
            var lastTelemetrySig = ""
            while (isActive) {
                val bat = readBatteryInfo()
                if (chargeJob?.isActive != true && !chargeLimit.exclusiveBusy) {
                    chargeJob = scope.launch { chargeLimit.check(bat.pct, bat.plugged, bat.activelyCharging) }
                }
                compat.maybeStartFirstEnableBackgroundAutoTune(
                    plugged = bat.plugged,
                    inCall = BridgeInCallService.currentCall != null
                )
                val monoNow = monoMs()
                // Tailscale watchdog whenever P2P is active or configured as a profile
                if (wantsTailscale() && tsWatchdogJob?.isActive != true) {
                    val hasNet = hasActiveInternet()
                    val hasTs = BridgeConfig.detectTailscaleIp() != null
                    when (tailscaleWatchdog.evaluate(monoNow, hasNet, hasTs)) {
                        TailscaleWatchdog.Action.SOFT_RECONNECT -> {
                            tsWatchdogJob = scope.launch {
                                emitLog("Tailscale watchdog: triggering soft reconnect...")
                                ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = false)
                            }
                        }
                        TailscaleWatchdog.Action.HARD_RESTART -> {
                            tsWatchdogJob = scope.launch {
                                emitLog("Tailscale watchdog: restarting Tailscale service...")
                                ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = true)
                            }
                        }
                        TailscaleWatchdog.Action.NONE -> {}
                    }
                }
                if (activeMode == "mqtt" && pcOnline && lastMqttClientSeenMs > 0L &&
                    monoNow - lastMqttClientSeenMs > 65_000L
                ) {
                    onClientPresenceChanged(false)
                    emitLog("Client offline (MQTT timeout)")
                }
                if ((activeMode == "vps" || activeMode == "cf") && relayClient?.isConnected == true) {
                    // Keep vps-relay's 50s heartbeat watchdog alive even while no client is online.
                    if (activeMode == "vps" && !pcOnline) {
                        relayClient?.sendControl("relay.ping")
                    }
                    // Server-side E2E heartbeat while client is reported online (catches half-open sockets)
                    if (pcOnline && lastRelayClientSeenMs > 0L) {
                        val silenceMs = (monoNow - lastRelayClientSeenMs).coerceAtLeast(0L)
                        if (silenceMs >= 55_000L && lastRelayPingSentMs > 0L) {
                            emitLog("Relay E2E heartbeat timeout ($activeMode, ${silenceMs / 1000}s) — recycling socket")
                            lastRelayClientSeenMs = monoNow
                            lastRelayPingSentMs = 0L
                            relayClient?.connect()
                        } else if (silenceMs >= 20_000L && (lastRelayPingSentMs == 0L || monoNow - lastRelayPingSentMs >= 15_000L)) {
                            lastRelayPingSentMs = monoNow
                            sendPeer("ping", JSONObject())
                        }
                    }
                    // Refresh time-limited TURN credentials while idle (30 min for VPS coturn, 4h for CF 24h TURN).
                    val refreshInterval = if (activeMode == "cf") CF_ICE_BG_REFRESH_MS else ICE_REFRESH_INTERVAL_MS
                    if (monoNow - lastIceRefreshMonoMs >= refreshInterval) {
                        if (relayClient?.requestIceRefresh() == true) {
                            lastIceRefreshMonoMs = monoNow
                        }
                    }
                }
                val shouldSend = when (activeMode) {
                    "p2p" -> p2pServer?.hasClients() == true
                    "mqtt" -> mqttClient?.isConnected == true
                    "cf", "vps" -> relayClient?.isConnected == true && pcOnline
                    else -> false
                }
                if (shouldSend) {
                    val telemetry = buildTelemetry(bat)
                    val sig = telemetryChangeSignature(telemetry)
                    if (shouldSendPeriodicTelemetry(activeMode, lastTelemetrySentMonoMs, monoNow, lastTelemetrySig, sig)) {
                        if (sendPeer("phone.telemetry", telemetry)) {
                            lastTelemetrySentMonoMs = monoNow
                            lastTelemetrySig = sig
                        }
                    }
                }
                delay(20_000)
            }
        }
    }

    private fun hasActiveInternet(): Boolean {
        val cm = applicationContext.getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val nc = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull() ?: return false
        return nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun readBatteryInfo(): BatterySnapshot {
        val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val status = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val tempC = if (temp > 0) temp / 10.0 else 0.0
        return BatterySnapshot(pct, plugged != 0, status == BatteryManager.BATTERY_STATUS_CHARGING, tempC)
    }

    fun startPairSession(mode: String): Pair<String, Long> {
        cancelPairSession()
        synchronized(transportLock) {
            if (raceStartedMonoMs > 0L) stopOfflineRaceLocked(resetCollapsed = false)
        }
        val pairKey = BridgeConfig.generateToken()
        val exp: Long
        val expiryJob: Job
        synchronized(pairLock) {
            exp = pairStore.create(pairKey, mode)
            expiryJob = scope.launch {
                delay(PairQr.QR_TTL_MS)
                cancelPairSession()
            }
            pairExpiryJob = expiryJob
        }
        if (mode == "mqtt") {
            var localPm: MqttE2eClient? = null
            val retryCount = AtomicInteger(0)
            localPm = MqttE2eClient(
                role = "server",
                secret = pairKey,
                customBrokerUrl = config.mqttBrokerUrl,
                onMessage = { type, _ ->
                    if (type == "pair.claim") {
                        val grant = redeemPairSession(pairKey, "mqtt") ?: return@MqttE2eClient
                        localPm?.send("pair.grant", grant)
                        emitLog("MQTT: client claimed key via one-time QR")
                        scope.launch {
                            delay(1_500)
                            if (synchronized(pairLock) { pairMqttClient === localPm }) cancelPairSession()
                            else localPm?.disconnect()
                        }
                    }
                },
                onStateChange = { ok, detail ->
                    if (!ok) {
                        emitLog("Pair MQTT: $detail")
                        if (synchronized(pairLock) { pairMqttClient === localPm } && retryCount.incrementAndGet() <= 3) {
                            scope.launch {
                                delay(400)
                                if (synchronized(pairLock) { pairMqttClient === localPm }) localPm?.connect()
                            }
                        }
                    }
                },
                onLog = { emitLog(it) },
                rotateOnFirstOpenFailure = true
            )
            val attached = synchronized(pairLock) {
                if (pairExpiryJob === expiryJob) {
                    pairMqttClient = localPm
                    true
                } else false
            }
            if (attached) localPm.connect() else localPm.disconnect()
        } else if (mode == "cf" || mode == "vps") {
            val isVps = mode == "vps"
            val label = if (isVps) "VPS" else "Cloudflare"
            val room = MqttE2eCodec.topicId(pairKey)
            val pairKeySpec = MqttE2eCodec.deriveKey(pairKey)
            val pairReplay = ReplayGuard()
            val url = if (isVps) {
                SharedHelpers.buildRelayWsUrl(config.serverBaseUrl, "/ws/bridge/pair?room=$room&role=server")
            } else {
                config.cfWsUrl("/ws/pair?room=$room&role=server")
            }
            val phoneToken = if (isVps) config.vpsPhoneToken else config.cfPhoneToken
            val http = synchronized(pairLock) {
                pairCfHttp ?: OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .pingInterval(20, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build().also { pairCfHttp = it }
            }
            val req = runCatching {
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $phoneToken")
                    .build()
            }.getOrElse { err ->
                emitLog("Pair $label invalid URL or token: ${err.message}")
                synchronized(pairLock) {
                    if (pairExpiryJob === expiryJob) {
                        pairExpiryJob?.cancel()
                        pairExpiryJob = null
                        pairStore.clear()
                    }
                }
                return pairKey to exp
            }
            val ws = runCatching {
                http.newWebSocket(req, object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val (type, _) = MqttE2eCodec.openEnvelope(
                            pairKeySpec, "c2s", pairReplay, text.toByteArray(Charsets.UTF_8)
                        ) ?: return
                        if (type == "pair.claim") {
                            val grant = redeemPairSession(pairKey, mode) ?: run {
                                webSocket.close(1011, "pair_unavailable")
                                val isCurrent = synchronized(pairLock) {
                                    if (pairCfSocket === webSocket) {
                                        pairCfSocket = null
                                        true
                                    } else false
                                }
                                if (isCurrent) cancelPairSession()
                                return
                            }
                            val sealed = MqttE2eCodec.sealEnvelope(pairKeySpec, "s2c", "pair.grant", grant)
                            webSocket.send(String(sealed, Charsets.UTF_8))
                            emitLog("$label: client claimed keys via one-time QR")
                            scope.launch {
                                delay(1_500)
                                if (synchronized(pairLock) { pairCfSocket === webSocket }) cancelPairSession()
                                else webSocket.close(1000, "paired")
                            }
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (synchronized(pairLock) { pairCfSocket === webSocket }) emitLog("Pair $label err: ${t.message}")
                    }
                })
            }.onFailure { err ->
                emitLog("Pair $label connect err: ${err.message}")
            }.getOrNull()
            if (ws != null) {
                val attached = synchronized(pairLock) {
                    if (pairExpiryJob === expiryJob) {
                        pairCfSocket = ws
                        true
                    } else false
                }
                if (!attached) ws.close(1000, "cancelled")
            } else {
                synchronized(pairLock) {
                    if (pairExpiryJob === expiryJob) {
                        pairExpiryJob?.cancel()
                        pairExpiryJob = null
                        pairStore.clear()
                    }
                }
            }
        }
        return pairKey to exp
    }

    fun cancelPairSession() {
        val oldMqtt: MqttE2eClient?
        val oldCf: WebSocket?
        synchronized(pairLock) {
            pairExpiryJob?.cancel()
            pairExpiryJob = null
            pairStore.clear()
            oldMqtt = pairMqttClient
            pairMqttClient = null
            oldCf = pairCfSocket
            pairCfSocket = null
        }
        oldMqtt?.disconnect()
        oldCf?.close(1000, "cancelled")
        if (!pcOnline) clientOfflineSinceMs = monoMs()
    }

    private fun redeemPairSession(candidate: String, mode: String): JSONObject? {
        val relayToken = activeRelayClientToken.ifBlank {
            config.getTransportProfiles().firstOrNull { it.type == mode }?.relayClientToken.orEmpty()
        }
        if ((mode == "cf" || mode == "vps") && relayToken.isBlank()) return null
        synchronized(pairLock) {
            if (!pairStore.redeem(candidate, mode)) return null
            pairExpiryJob?.cancel()
            pairExpiryJob = null
        }
        if (!pcOnline) clientOfflineSinceMs = monoMs()
        val ip = BridgeConfig.detectTailscaleIp()
        val grant = JSONObject().apply {
            put("mode", mode)
            put("token", config.bearerToken)
            put(
                "addr",
                when (mode) {
                    "cf" -> config.cfWorkerUrl
                    "vps" -> config.serverBaseUrl
                    else -> if (ip != null) "$ip:${config.p2pPort}" else ""
                }
            )
            if (mode == "cf") put("cf_client_token", relayToken)
            if (mode == "vps") put("vps_client_token", relayToken)
            put("mqtt_broker", config.mqttBrokerUrl)
            put("turn_url", config.turnUrl)
            put("turn_user", config.turnUser)
            put("turn_pass", config.turnPass)
            put("profiles", config.profilesJsonForClient(relayToken))
        }
        onPairRedeemed?.invoke()
        return grant
    }

    private fun buildTelemetry(snapshot: BatterySnapshot? = null): JSONObject {
        val bat = snapshot ?: readBatteryInfo()

        val cm = applicationContext.getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
        val nc = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val wifiOk = nc?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val cellOk = nc?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val netType = when {
            wifiOk -> "Wi-Fi"
            cellOk -> dualSim.getActiveDataNetworkType() ?: "Mobile"
            else -> ""
        }
        val rssi = nc?.signalStrength?.takeIf { wifiOk && it != Int.MIN_VALUE && it in -127..-1 }

        return JSONObject().apply {
            put("app_version", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?")
            put("relay_ota_v", 2)
            put("device_model", formatDeviceModel(Build.MODEL, Build.DEVICE, Build.MANUFACTURER))
            put("priv_audio_ready", SetupActivity.hasPrivAppAudioPerms(this@BridgeService))
            put("audio_backend", if (SharedHelpers.isMediaTekHal()) "mtk_webrtc_incall" else "aosp_webrtc_incall")
            val isPaused = chargeLimit.paused == true
            val isPausedOrProbing = chargeLimit.isPauseOrProbing
            val chargeProf = config.chargeControlProfile
            val curReading = RootHelper.readBatteryCurrentSnapshot(
                this@BridgeService,
                profile = chargeProf,
                chargeLimitPaused = isPausedOrProbing
            )
            compat.persistBatteryCalibrationIfLearned(curReading)
            val actuallyDischarging = curReading.flow == CurrentFlow.DISCHARGING
            val isBypass = curReading.flow == CurrentFlow.IDLE_BYPASS
            val effectiveCharging = !actuallyDischarging && !isBypass && (
                curReading.flow == CurrentFlow.CHARGING ||
                    bat.activelyCharging ||
                    (bat.plugged && !isPausedOrProbing)
                )
            put("battery_pct", bat.pct)
            put("is_charging", effectiveCharging)
            put("battery_plugged", bat.plugged)
            put("battery_temp_c", bat.tempC)
            put("wifi_connected", wifiOk)
            put("net_type", netType)
            put("wifi_rssi", rssi ?: JSONObject.NULL)
            put("routing_mode", config.routingMode)
            put("charge_limit_enabled", config.chargeLimitEnabled)
            put("charge_limit_paused", isPaused)
            put("charge_autotune_running", compat.isChargeAutoTuneRunning)
            if (chargeLimit.mode.isNotBlank()) put("charge_limit_mode", chargeLimit.mode)
            chargeLimit.lastTarget?.let { put("charge_limit_target", it) }
            put("charge_current_flow", curReading.flow.name)
            put("charge_upper_limit", chargeProf.upperLimitPct)
            put("charge_lower_limit", chargeProf.lowerLimitPct)
            curReading.normalizedMa?.let { ma ->
                put("battery_current_ma", ma)
            }
            put("oem_killer_disabled", config.oemKillerDisabled)
            put("oem_killer_name", ServerStabilityHelper.detectOemKiller()?.displayName ?: "")
            put("active_profile_id", activeProfileId)
            BridgeInCallService.currentCallId?.let { put("active_call_id", it) }
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            put("device_uptime_sec", nowElapsed / 1000L)
            if (serviceStartedElapsedMs > 0L) {
                put("service_uptime_sec", ((nowElapsed - serviceStartedElapsedMs).coerceAtLeast(0L)) / 1000L)
            }
            mqttProbeOk?.let { put("mqtt_probe_ok", it) }
            if (mqttProbeMs >= 0L) put("mqtt_probe_ms", mqttProbeMs)
            if (serverChannelHealth.isNotEmpty()) {
                val healthObj = JSONObject()
                for ((k, v) in serverChannelHealth) healthObj.put(k, v)
                put("server_channel_health", healthObj)
            }
            if (BridgeUpdateServer.lastOtaStatus.isNotBlank()) put("last_ota_status", BridgeUpdateServer.lastOtaStatus)
            if (BridgeUpdateServer.lastOtaSeq > 0L) put("last_ota_seq", BridgeUpdateServer.lastOtaSeq)
            put("sims", dualSim.buildSimsJson())
        }
    }

    private inline fun sendJsonArrayChunked(arr: JSONArray, batchSize: Int, sendBatch: (idx: Int, chunk: JSONArray) -> Unit) {
        if (arr.length() == 0) {
            sendBatch(0, JSONArray())
            return
        }
        var idx = 0
        var offset = 0
        while (offset < arr.length()) {
            val chunk = JSONArray()
            val end = minOf(offset + batchSize, arr.length())
            for (i in offset until end) chunk.put(arr.get(i))
            sendBatch(idx, chunk)
            offset = end
            idx++
        }
    }

    private suspend fun pushSyncOverWs() {
        val isMqtt = activeMode == "mqtt"
        val paceDelayMs = if (activeMode == "p2p") 0L else 40L
        val callsLimit = if (isMqtt) 50 else 100
        val smsLimit = if (isMqtt) 50 else 100
        val contactsLimit = if (isMqtt) 150 else 500
        val calls = telephony.readRecentCalls(callsLimit)
        sendJsonArrayChunked(calls, 50) { idx, chunk ->
            if (paceDelayMs > 0L && idx > 0) delay(paceDelayMs)
            sendPeer("sync.calls", JSONObject().put("items", chunk))
        }
        val readIds = config.readSmsIds()
        val sms = telephony.readRecentSms(smsLimit)
        for (i in 0 until sms.length()) {
            val o = sms.optJSONObject(i) ?: continue
            if (o.optString("external_id") in readIds) o.put("is_read", true)
        }
        sendJsonArrayChunked(sms, 20) { _, chunk ->
            if (paceDelayMs > 0L) delay(paceDelayMs)
            sendPeer("sync.sms", JSONObject().put("items", chunk))
        }
        val contacts = telephony.readContacts(contactsLimit)
        sendJsonArrayChunked(contacts, 100) { idx, chunk ->
            if (paceDelayMs > 0L) delay(paceDelayMs)
            sendPeer("sync.contacts", JSONObject().put("items", chunk).put("is_partial", idx > 0 || isMqtt))
        }
        emitLog("WS/MQTT sync sent: calls=${calls.length()}, SMS=${sms.length()}, contacts=${contacts.length()}")
    }

    private fun matchThreadSmsIds(items: JSONArray, slot: Int, targetAddr: String, upToTs: Long): List<String> {
        fun key(s: String): String {
            val d = s.filter { it.isDigit() }
            return if (d.length >= 7) d.takeLast(10) else s.trim().lowercase()
        }
        val want = key(targetAddr)
        val cutoff = upToTs + 5_000L
        val out = mutableListOf<String>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            if (o.optInt("sim_slot", -1) != slot) continue
            val ts = o.optLong("ts", Long.MAX_VALUE)
            val dateSent = o.optLong("date_sent", 0L)
            if (ts > cutoff && !(dateSent in 1L..cutoff)) continue
            if (key(o.optString("address")) == want) {
                o.optString("external_id").takeIf { it.isNotBlank() }?.let { out.add(it) }
            }
        }
        return out
    }

    private fun acquireLocks() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gsmbridge:wakelock").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(lockMode, "gsmbridge:wifilock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Tone Server", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Tone Server")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notif_server)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun emitLog(msg: String) {
        runCatching { android.util.Log.i("ToneServer", msg) }
        runCatching { if (!logExecutor.isShutdown) logExecutor.execute { serverLogStore.append(msg) } }
        onLog?.invoke(msg)
        if (shouldForwardLogToPeer(activeMode, msg)) {
            sendPeer("bridge.log", JSONObject().put("msg", msg))
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (config.serviceEnabled && config.isConfigured()) {
            ServiceWatchdogReceiver.schedule(this, delayMs = 3_000L)
        }
    }

    override fun onDestroy() {
        isRunning = false
        wssConnected = false
        pcOnline = false
        activeMqttBrokerUrl = ""
        activeCfWorkerUrl = ""
        activeCfPhoneToken = ""
        activeVpsUrl = ""
        activeVpsPhoneToken = ""
        activeRelayClientToken = ""
        activeBearerToken = ""
        BridgeInCallService.onCallEvent = null
        runCatching { unregisterReceiver(smsSentReceiver) }
        networkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        if (!config.serviceEnabled) {
            ServiceWatchdogReceiver.cancel(this)
        } else {
            ServiceWatchdogReceiver.schedule(this, delayMs = 15_000L)
        }
        // Only restore charging when user explicitly stopped the server or disabled charge limit;
        // preserve active 80% -> 60% discharge cycle across OTA updates and service restarts.
        chargeLimit.restoreOnServiceDestroy(config.serviceEnabled)
        shellRunner.kill()
        pendingPreConnect = null
        BridgeInCallService.clearPendingOutgoingCallId()
        cancelPreConnectTimer()
        unackedSmsJobs.values.forEach { it.cancel() }
        unackedSmsJobs.clear()
        synchronized(preOfferIceLock) { preOfferIce.clear() }
        failoverWatchJob?.cancel()
        managedSwitchRollbackJob?.cancel()
        pendingSwitchTargetId = null
        pendingSwitchRollbackProfile = null
        whitelistJob?.cancel()
        telemetryJob?.cancel()
        chargeJob?.cancel()
        tsWatchdogJob?.cancel()
        // Preserve active-call silence if BridgeService is restarted mid-call; restoreRinger() clears it on hangup.
        if (BridgeInCallService.currentCall == null) {
            BridgeInCallService.resetHalMutes(this)
            runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).isMicrophoneMute = false }
        }
        scope.cancel()
        val teardownLatch = CountDownLatch(3)
        Thread({
            try {
                runCatching { cancelPairSession() }
                runCatching { stopCurrentTransport() }
                val cfHttp = synchronized(pairLock) {
                    pairCfHttp.also { pairCfHttp = null }
                }
                runCatching { cfHttp?.dispatcher?.executorService?.shutdown() }
                runCatching { cfHttp?.connectionPool?.evictAll() }
            } finally {
                teardownLatch.countDown()
            }
        }, "tone-destroy-net").apply { isDaemon = true }.start()
        Thread({
            try {
                if (::otaReceiver.isInitialized) runCatching { otaReceiver.release() }
            } finally {
                teardownLatch.countDown()
            }
        }, "tone-destroy-ota").apply { isDaemon = true }.start()
        val rtcSubmitted = runCatching {
            rtcExecutor.submit {
                try {
                    if (::diagEcho.isInitialized) {
                        runCatching { diagEcho.close() }
                        runCatching { diagEcho.clearCallbacks() }
                    }
                    if (::webRtc.isInitialized) runCatching { webRtc.release() }
                } finally {
                    teardownLatch.countDown()
                }
            }
        }.isSuccess
        if (!rtcSubmitted) teardownLatch.countDown()
        val completed = runCatching { teardownLatch.await(1_000L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!completed) {
            runCatching { android.util.Log.w("ToneServer", "onDestroy teardown exceeded 1s; finishing asynchronously") }
            rtcExecutor.shutdown()
        } else {
            rtcExecutor.shutdownNow()
        }
        logExecutor.shutdownNow()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
