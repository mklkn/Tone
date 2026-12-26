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
import ru.gsmbridge.shared.FailoverScheduler
import ru.gsmbridge.shared.MqttE2eClient
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "gsm_bridge_channel"
        const val NOTIF_ID = 1001
        const val ACTION_SMS_INCOMING = "ru.gsmbridge.app.ACTION_SMS_INCOMING"
        const val ACTION_SYNC_NOW = "ru.gsmbridge.app.ACTION_SYNC_NOW"
        const val ACTION_RELOAD_TRANSPORT = "ru.gsmbridge.app.RELOAD_TRANSPORT"
        private const val RECONNECT_DELAY_MS = 5_000L
        private const val ICE_REFRESH_INTERVAL_MS = 30 * 60_000L
        private const val MAX_PENDING_SMS = 50
        private const val PRE_CONNECT_TTL_MS = 15_000L
        private const val PRE_OFFER_ICE_TTL_MS = 30_000L
        private const val PRE_OFFER_ICE_MAX_PER_CALL = 32
        private const val PRE_OFFER_ICE_MAX_CALLS = 8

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

        fun resetChargeLimitSupport() {
            chargeLimitUnsupported = false
            instance?.chargeLimit?.resetSupport()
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
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rtcExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "tone-rtc") }
    private val rtcDispatcher = rtcExecutor.asCoroutineDispatcher()
    private val transportLock = Any()
    private val pairStore = PairQr.OneTimePairStore()
    private var pairMqttClient: MqttE2eClient? = null
    private var pairCfSocket: WebSocket? = null
    private var pairCfHttp: OkHttpClient? = null
    private var pairExpiryJob: Job? = null
    private lateinit var config: BridgeConfig
    private lateinit var dualSim: DualSimManager
    private lateinit var telephony: TelephonyController
    private lateinit var webRtc: WebRtcBridge
    private lateinit var diagEcho: DiagEchoBridge
    private lateinit var chargeLimit: ChargeLimitController

    @Volatile private var relayClient: CfE2eWsClient? = null
    @Volatile private var mqttClient: MqttE2eClient? = null
    @Volatile private var p2pServer: P2pWsServer? = null
    @Volatile private var probeP2pServer: P2pWsServer? = null
    @Volatile private var probeTargetProfile: TransportProfile? = null
    @Volatile private var updateServer: BridgeUpdateServer? = null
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
    private val pendingSmsParts = ConcurrentHashMap<String, AtomicInteger>()
    private val pendingSmsFailed = ConcurrentHashMap.newKeySet<String>()
    private val pendingSmsLock = Any()
    private val flushingPendingSms = AtomicBoolean(false)
    private val pendingSmsFile by lazy { File(filesDir, "pending_sms.json") }

    private fun monoMs(): Long = System.nanoTime() / 1_000_000L

    private fun maskPhone(raw: String): String {
        val clean = raw.trim()
        if (clean.length <= 4) return "***"
        return "***${clean.takeLast(4)}"
    }
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val extId = intent.getStringExtra("external_id") ?: return
            val total = intent.getIntExtra("parts_total", 1).coerceAtLeast(1)
            val failedNow = resultCode != Activity.RESULT_OK
            if (failedNow && pendingSmsFailed.add(extId)) {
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
            val left = pendingSmsParts.computeIfAbsent(extId) { AtomicInteger(total) }.decrementAndGet()
            if (left <= 0) {
                pendingSmsParts.remove(extId)
                if (!pendingSmsFailed.remove(extId) && !failedNow) {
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
        config.migrateLegacyVpsTokenIfNeeded()
        config.syncLegacyFieldsIntoProfiles(makeCurrentPrimary = false)
        chargeLimit = ChargeLimitController(
            isEnabled = { config.chargeLimitEnabled },
            setEnabledConfig = { config.chargeLimitEnabled = it },
            initialPaused = config.chargeLimitPausedState,
            initialMode = config.chargeLimitModeState,
            initialLastTarget = config.lastChargeTargetState,
            initialUnsupported = chargeLimitUnsupported,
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
            isDischargingNow = { RootHelper.isDischargingNow(this, chargeLimitPaused = chargeLimit.paused == true) },
            restoreAllCharging = { RootHelper.restoreAllChargingNodes() },
            onLog = { emitLog(it) }
        )
        lastChargeLimitPaused = chargeLimit.paused
        lastChargeLimitMode = chargeLimit.mode
        if (config.serviceEnabled) ServiceWatchdogReceiver.schedule(this)
        activeMode = config.mode
        activeProfileId = config.activeProfileId.ifBlank { activeMode }
        activeBearerToken = config.bearerToken
        clientOfflineSinceMs = monoMs()
        dualSim = DualSimManager(this)
        telephony = TelephonyController(this, dualSim)
        webRtc = WebRtcBridge(
            context = this,
            sendSignal = { type, payload -> sendPeer(type, payload) },
            onLog = { emitLog(it) },
            onIceConnected = { cid -> scope.launch(rtcDispatcher) { handlePreConnectIceReady(cid) } }
        )
        diagEcho = DiagEchoBridge.acquire(
            context = this,
            sendSignal = { type, payload -> sendPeer(type, payload) },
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
                if (activeMode == "cf" || activeMode == "vps") relayClient?.requestIceRefresh()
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
            emitLog("Tone Relay probe: ok=${res.ok} (${if (res.ok) "${res.rttMs}ms" else res.detail})")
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

    private fun stopCurrentTransportLocked() {
        stopProbeP2pLocked()
        stopNonP2pTransportsLocked()
        p2pRetryJob?.cancel()
        p2pRetryJob = null
        updateServer?.stop()
        updateServer = null
        runCatching { p2pServer?.stop(400) }
        p2pServer = null
        wssConnected = false
        pcOnline = false
        lastClientCount = 0
    }

    private fun switchActiveProfile(profile: TransportProfile) {
        synchronized(transportLock) {
            if (!isRunning) return
            emitLog("Transport -> ${profile.displayTitle()} (${profile.type})")
            stopCurrentTransportLocked()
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
        } else {
            if (clientOfflineSinceMs == 0L) clientOfflineSinceMs = monoMs()
        }
    }

    private fun startFailoverWatcher() {
        failoverWatchJob?.cancel()
        failoverWatchJob = scope.launch {
            var mqttBeaconTick = 0
            while (isActive) {
                delay(2_000L)
                if (!isRunning || managedSwitchRollbackJob?.isActive == true || pairExpiryJob?.isActive == true) continue
                // If Tailscale TUN vanished while P2P was active, drop stale client presence immediately
                // so Server enters the failover slot in lockstep with Client.
                if (activeMode == "p2p" && pcOnline && BridgeConfig.detectTailscaleIp() == null) {
                    emitLog("Tailscale interface down — marking P2P offline for failover")
                    onClientPresenceChanged(false)
                }
                if (pcOnline) {
                    mqttBeaconTick = 0
                    continue
                }
                // While waiting for Client on Tone Relay (E2E), broadcast a telemetry beacon every 4s
                // so both sides converge quickly within the 35s UTC failover slot.
                if (activeMode == "mqtt" && wssConnected) {
                    mqttBeaconTick++
                    if (mqttBeaconTick % 2 == 0) {
                        sendPeer("phone.telemetry", buildTelemetry())
                    }
                } else {
                    mqttBeaconTick = 0
                }
                if (BridgeInCallService.currentCall != null) continue
                val enabled = config.getTransportProfiles().filter { it.enabled && it.isValidForServer() }
                if (enabled.size <= 1) continue
                val monoNow = monoMs()
                if (clientOfflineSinceMs == 0L) clientOfflineSinceMs = monoNow
                val offlineDurationMs = (monoNow - clientOfflineSinceMs).coerceAtLeast(0L)
                if (offlineDurationMs < FailoverScheduler.DEFAULT_GRACE_MS) continue
                val utcNow = System.currentTimeMillis()
                val target = FailoverScheduler.pickFailoverProfile(
                    enabledProfiles = enabled,
                    currentProfileId = activeProfileId,
                    disconnectedSinceMs = utcNow - offlineDurationMs,
                    nowMs = utcNow
                )
                if (target != null && target.id != activeProfileId) {
                    emitLog("Failover slot -> ${target.displayTitle()}")
                    switchActiveProfile(target)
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
                    emitLog("Diag WebRTC ICE timeout (15s) — closing ($callId)")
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
                    emitLog("Pre-connect ICE timeout (15s) — cancelling ($callId)")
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
            }
        }
        if ((activeMode == "vps" || activeMode == "cf") && relayClient?.isConnected != true && relayClient?.shouldReconnect() == true) {
            scheduleMqttReconnect()
        } else if (activeMode == "mqtt" && mqttClient?.hasActiveSocket() != true) {
            scheduleMqttReconnect()
        }
    }

    private fun buildPhoneWelcome(): JSONObject = JSONObject().apply {
        put("settings", settingsJson())
        put("pc_online", true)
        put("phone_online", true)
        BridgeInCallService.currentCallId?.let { put("active_call_id", it) }
        put("profiles", config.profilesJsonForClient(activeRelayClientToken))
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

    private fun createP2pServer(
        port: Int,
        token: String,
        onStartedSignal: (() -> Unit)? = null,
        onFatalSignal: ((Exception) -> Unit)? = null
    ): P2pWsServer {
        var srv: P2pWsServer? = null
        val created = P2pWsServer(
            port = port,
            expectedToken = token,
            onClientMessage = { type, payload ->
                if (srv == null || p2pServer !== srv) return@P2pWsServer
                handlePeerMessage(type, payload)
            },
            onClientCountChange = { count ->
                if (srv == null || p2pServer !== srv) return@P2pWsServer
                if (activeMode != "p2p") return@P2pWsServer
                lastClientCount = count
                onClientPresenceChanged(count > 0)
                updateNotification("P2P :$port | clients: $count")
                if (count > 0) {
                    confirmPendingTransportSwitch("p2p")
                    sendPeer("phone.welcome", buildPhoneWelcome())
                    sendPeer("phone.telemetry", buildTelemetry())
                    scope.launch { flushPendingSms() }
                }
            },
            onLog = { emitLog(it) },
            onPairRedeem = { candidate -> redeemPairSession(candidate, "p2p") },
            onStarted = {
                onStartedSignal?.invoke()
                if (srv == null || p2pServer !== srv) return@P2pWsServer
                if (activeMode == "p2p") wssConnected = true
            },
            onFatalError = { ex ->
                onFatalSignal?.invoke(ex)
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
        val created = createP2pServer(port = config.p2pPort, token = config.bearerToken)
        p2pServer = created
        scope.launch { runCatching { created.start() }.onFailure { emitLog("P2P start err: ${it.message}") } }
        updateServer?.stop()
        updateServer = BridgeUpdateServer(this, config.p2pPort + 1, config.bearerToken) { emitLog(it) }.also { it.start() }
        val ip = BridgeConfig.detectTailscaleIp() ?: "IP not found"
        updateNotification("P2P listening $ip:${config.p2pPort}")
    }

    private fun startMqttServerLocked() {
        activeMqttBrokerUrl = config.mqttBrokerUrl
        var c: MqttE2eClient? = null
        val created = MqttE2eClient(
            role = "server",
            secret = config.bearerToken,
            customBrokerUrl = config.mqttBrokerUrl,
            onMessage = { type, payload ->
                if (c == null || mqttClient !== c) return@MqttE2eClient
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
            },
            onStateChange = { connected, detail ->
                if (c == null || mqttClient !== c) return@MqttE2eClient
                wssConnected = connected
                emitLog(detail)
                updateNotification(if (connected) "Tone Relay (E2E) online" else "Tone Relay: reconnecting (5s)...")
                if (connected) {
                    sendPeer("phone.telemetry", buildTelemetry())
                } else if (isRunning && activeMode == "mqtt") {
                    scheduleMqttReconnect()
                }
            },
            onLog = { emitLog(it) }
        )
        c = created
        mqttClient = created
        created.connect()
        updateNotification("Tone Relay (E2E) connecting...")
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
                            if (!wasOnline) sendPeer("phone.telemetry", buildTelemetry())
                            scope.launch { flushPendingSms() }
                        }
                        emitLog("$label welcome: client=${if (pcOnline) "online" else "offline"}")
                    }
                    "relay.presence" -> {
                        val wasOnline = pcOnline
                        onClientPresenceChanged(p.optBoolean("online", false))
                        if (pcOnline) {
                            if (!wasOnline) sendPeer("phone.telemetry", buildTelemetry())
                            scope.launch { flushPendingSms() }
                        }
                        emitLog("Client presence ($label): ${if (pcOnline) "online" else "offline"}")
                    }
                    "relay.ice" -> p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                }
            },
            onMessage = { type, payload ->
                if (c == null || relayClient !== c) return@CfE2eWsClient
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
            },
            onStateChange = { connected, detail ->
                val cur = c
                if (cur == null || relayClient !== cur) return@CfE2eWsClient
                wssConnected = connected
                emitLog(detail)
                updateNotification(if (connected) "$label E2E online" else "$label: reconnecting (5s)...")
                if (connected) {
                    if (pcOnline) sendPeer("phone.telemetry", buildTelemetry())
                } else {
                    onClientPresenceChanged(false)
                    activeRelayClientToken = ""
                    if (isRunning && (activeMode == "cf" || activeMode == "vps") && cur.shouldReconnect()) {
                        scheduleMqttReconnect()
                    }
                }
            },
            onLog = { emitLog(it) }
        )
        c = created
        relayClient = created
        created.connect()
        updateNotification("$label E2E connecting...")
    }

    private fun scheduleMqttReconnect() {
        if (mqttReconnectJob?.isActive == true) return
        mqttReconnectJob = scope.launch {
            delay(RECONNECT_DELAY_MS)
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
                    }
                    val delivered = if (!pcOnline) false else sendPeer("sms.incoming", payload)
                    if (delivered) {
                        emitLog("Incoming SMS (SIM ${slot + 1}) sent")
                    } else {
                        queuePendingSms(payload)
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
                        e2eKey = config.bearerToken
                    )
                    config.upsertProfile(prof)
                    emitLog("Provisioned $type relay OK (already_connected)")
                    reply(true, "already_connected") {
                        put("addr", url)
                        put("client_token", liveClientTok)
                        put("e2e_key", config.bearerToken)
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
                    e2eKey = config.bearerToken
                )
                config.upsertProfile(prof)
                emitLog("Provisioned $type relay OK ($url)")
                reply(true, "verified") {
                    put("addr", url)
                    put("client_token", clientTok)
                    put("e2e_key", config.bearerToken)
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
                    turnPass = turnPass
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
                    e2eKey = config.bearerToken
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
            "ping" -> sendPeer("pong", JSONObject())
            "settings.updated" -> {
                applySettings(p, fromClient = true)
                if (p.has("routing_mode")) {
                    sendPeer("settings.updated", settingsJson())
                    emitLog("Settings updated: mode=${config.routingMode}")
                }
            }
            "call.dial" -> {
                if (activeMode == "cf" || activeMode == "vps") relayClient?.requestIceRefresh()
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
                    if (!muted || config.hwDlMuteEnabled) {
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
            "sync.request" -> scope.launch { pushSyncOverWs() }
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
            "webrtc.offer" -> {
                val callId = p.optString("call_id")
                val intent = p.optString("intent").trim()
                if (intent == "diag_answer" || intent == "diag_dial" || callId.startsWith("diag:")) {
                    if (BridgeInCallService.currentCall != null) {
                        emitLog("Diag offer ignored: real GSM call active")
                        return
                    }
                    if (activeMode == "cf" || activeMode == "vps") relayClient?.requestIceRefresh()
                    val sdp = p.optString("sdp")
                    val iceServers = defaultIceServers()
                    val playBeeps = intent == "diag_answer"
                    emitLog("Diag WebRTC offer (call=$callId, beeps=$playBeeps)")
                    startPreConnectTimer(callId, isDiag = true)
                    scope.launch(rtcDispatcher) {
                        diagEcho.handleOffer(callId, sdp, iceServers, playIntroBeeps = playBeeps)
                        for (ice in drainPreOfferIce(callId)) {
                            diagEcho.addIceCandidate(ice.candidate, ice.sdpMid, ice.mLineIndex)
                        }
                    }
                    return
                }
                if (callId.isNotBlank() && webRtc.hasActivePeerFor(callId)) {
                    emitLog("WebRTC duplicate offer ignored (call=$callId)")
                    return
                }
                val isPreConnect = intent == "answer" || intent == "dial"
                if (isPreConnect) {
                    if (activeMode == "cf" || activeMode == "vps") relayClient?.requestIceRefresh()
                    pendingPreConnect = PendingPreConnect(
                        callId = callId,
                        intent = intent,
                        simSlot = p.optInt("sim_slot", 0),
                        number = p.optString("remote_number")
                    )
                    startPreConnectTimer(callId, isDiag = false)
                }
                val sdp = p.optString("sdp")
                val iceServers = defaultIceServers()
                emitLog("WebRTC offer received (call=$callId${if (intent.isNotEmpty()) ", intent=$intent" else ""})")
                scope.launch(rtcDispatcher) {
                    if (isPreConnect && pendingPreConnect?.callId != callId) return@launch
                    if (callId.isNotBlank() && webRtc.hasActivePeerFor(callId)) return@launch
                    webRtc.handleOffer(callId, sdp, iceServers, preConnect = isPreConnect)
                    for (ice in drainPreOfferIce(callId)) {
                        webRtc.addIceCandidate(ice.candidate, ice.sdpMid, ice.mLineIndex)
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
                    if (activeMode == "cf" || activeMode == "vps") relayClient?.requestIceRefresh()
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
                    existingTarget != null && incomingProfile != null -> existingTarget.copy(
                        addr = incomingProfile.addr.ifBlank { existingTarget.addr },
                        p2pPort = if (incomingProfile.type == "p2p" && incomingProfile.p2pPort in 1024..65534) {
                            incomingProfile.p2pPort
                        } else existingTarget.p2pPort,
                        e2eKey = incomingProfile.e2eKey.ifBlank { existingTarget.e2eKey },
                        relayClientToken = incomingProfile.relayClientToken.ifBlank { existingTarget.relayClientToken },
                        relayPhoneToken = incomingProfile.relayPhoneToken.ifBlank { existingTarget.relayPhoneToken },
                        mqttBrokerUrl = incomingProfile.mqttBrokerUrl.ifBlank { existingTarget.mqttBrokerUrl },
                        turnUrl = incomingProfile.turnUrl.ifBlank { existingTarget.turnUrl },
                        turnUser = incomingProfile.turnUser.ifBlank { existingTarget.turnUser },
                        turnPass = incomingProfile.turnPass.ifBlank { existingTarget.turnPass }
                    )
                    existingTarget != null -> existingTarget
                    incomingProfile != null && incomingProfile.isValidForServer() -> incomingProfile
                    else -> null
                } ?: return
                if (target.id == activeProfileId && target.type == activeMode) {
                    sendPeer("transport.switching", JSONObject().put("profile_id", target.id))
                    return
                }
                if (pendingSwitchTargetId == target.id && (managedSwitchRollbackJob?.isActive == true || probeP2pServer != null)) {
                    if (target.type == "p2p") {
                        val probeSrv = probeP2pServer
                        val tsIp = BridgeConfig.detectTailscaleIp()
                        if (probeSrv != null && pendingSwitchP2pReady && tsIp != null) {
                            sendPeer("transport.p2p_probe_ready", JSONObject().apply {
                                put("profile_id", target.id)
                                put("addr", "$tsIp:${probeSrv.port}")
                                put("p2p_port", probeSrv.port)
                                put("round", 1)
                            })
                        } else {
                            sendPeer("transport.switch_preparing", JSONObject().apply {
                                put("profile_id", target.id)
                                put("reason", "waking_tailscale")
                            })
                        }
                    } else {
                        sendPeer("transport.switching", JSONObject().put("profile_id", target.id))
                    }
                    return
                }
                val previous = saved.firstOrNull { it.id == activeProfileId } ?: saved.firstOrNull { it.type == activeMode }
                pendingSwitchTargetId = target.id
                pendingSwitchP2pReady = false
                managedSwitchRollbackJob?.cancel()
                if (target.type == "p2p") {
                    managedSwitchRollbackJob = scope.launch {
                        handleManagedSwitchToP2p(target, previous)
                    }
                    return
                }
                sendPeer("transport.switching", JSONObject().put("profile_id", target.id))
                managedSwitchRollbackJob = scope.launch {
                    delay(400L)
                    if (!isRunning || pendingSwitchTargetId != target.id) return@launch
                    pendingSwitchRollbackProfile = previous
                    switchActiveProfile(target)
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

    private fun parseIceServers(arr: JSONArray) {
        val out = SharedHelpers.parseIceServers(arr)
        if (out.isNotEmpty()) dynamicIceServers = out
    }

    private fun defaultIceServers(): List<PeerConnection.IceServer> {
        if ((activeMode == "cf" || activeMode == "vps") && dynamicIceServers.isNotEmpty()) {
            return dynamicIceServers
        }
        val stunUrls = when (activeMode) {
            "p2p" -> emptyList()
            "cf" -> listOf("stun:stun.cloudflare.com:3478")
            "mqtt" -> listOf(
                "stun:stun.cloudflare.com:3478",
                "stun:stun.l.google.com:19302",
                "stun:stun.sipnet.ru:3478"
            )
            else -> listOf("stun:stun.l.google.com:19302")
        }
        val out = stunUrls.map { PeerConnection.IceServer.builder(it).createIceServer() }.toMutableList()
        if (activeMode == "mqtt") {
            SharedHelpers.sanitizeTurnUrl(config.turnUrl)?.let { cleanTurn ->
                val b = PeerConnection.IceServer.builder(cleanTurn)
                if (config.turnUser.isNotBlank() && config.turnPass.isNotBlank()) {
                    b.setUsername(config.turnUser).setPassword(config.turnPass)
                }
                out.add(b.createIceServer())
            }
        }
        return out
    }

    private fun queuePendingSms(payload: JSONObject) {
        synchronized(pendingSmsLock) {
            val arr = runCatching {
                if (pendingSmsFile.exists()) JSONArray(pendingSmsFile.readText()) else JSONArray()
            }.getOrDefault(JSONArray())
            arr.put(payload)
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
            for (i in 0 until items.length()) {
                if (!pcOnline) break
                val obj = items.optJSONObject(i) ?: continue
                val extId = obj.optString("external_id")
                if (sendPeer("sms.incoming", obj) && extId.isNotBlank()) sentIds.add(extId)
            }
            if (sentIds.isEmpty()) return
            // Re-read under lock so SMS queued while flushing are never dropped
            synchronized(pendingSmsLock) {
                val latest = runCatching {
                    if (pendingSmsFile.exists()) JSONArray(pendingSmsFile.readText()) else JSONArray()
                }.getOrDefault(JSONArray())
                val remaining = JSONArray()
                for (i in 0 until latest.length()) {
                    val obj = latest.optJSONObject(i) ?: continue
                    if (obj.optString("external_id") !in sentIds) remaining.put(obj)
                }
                runCatching {
                    if (remaining.length() == 0) pendingSmsFile.delete()
                    else writePendingSmsAtomic(remaining.toString())
                }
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
                    lastClientCount = count
                    onClientPresenceChanged(count > 0)
                    updateNotification("P2P :$bindPort | clients: $count")
                    if (count > 0) {
                        confirmPendingTransportSwitch("p2p")
                        sendPeer("phone.welcome", buildPhoneWelcome())
                        sendPeer("phone.telemetry", buildTelemetry())
                        scope.launch { flushPendingSms() }
                    }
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
                runCatching { srv.start() }.onFailure {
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
            managedSwitchRollbackJob?.cancel()
            managedSwitchRollbackJob = null
            pendingSwitchRollbackProfile = null
            pendingSwitchTargetId = null
            pendingSwitchP2pReady = false

            p2pServer = srv
            config.applyProfile(target)
            activeMode = "p2p"
            activeProfileId = target.id
            activeBearerToken = config.bearerToken
            wssConnected = true
            lastClientCount = 1
            onClientPresenceChanged(true)
            updateServer?.stop()
            updateServer = BridgeUpdateServer(this, config.p2pPort + 1, config.bearerToken) { emitLog(it) }.also { it.start() }
            updateNotification("P2P :${config.p2pPort} | clients: 1")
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
            put("addr", "$tsIp:${probeSrv.port}")
            put("p2p_port", probeSrv.port)
            put("round", 1)
        })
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
            put("addr", "$tsIp:${probeSrv.port}")
            put("p2p_port", probeSrv.port)
            put("round", 2)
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

    private fun startTelemetryLoop() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            var lastIceRefreshMonoMs = monoMs()
            while (isActive) {
                val bat = readBatteryInfo()
                if (chargeJob?.isActive != true) {
                    chargeJob = scope.launch { chargeLimit.check(bat.pct, bat.plugged, bat.activelyCharging) }
                }
                val now = System.currentTimeMillis()
                val monoNow = monoMs()
                // Tailscale watchdog whenever P2P is active or configured as a profile
                if (wantsTailscale() && tsWatchdogJob?.isActive != true) {
                    val hasNet = hasActiveInternet()
                    val hasTs = BridgeConfig.detectTailscaleIp() != null
                    when (tailscaleWatchdog.evaluate(now, hasNet, hasTs)) {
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
                    // Refresh time-limited coturn TURN credentials every 30 min while idle.
                    if (monoNow - lastIceRefreshMonoMs >= ICE_REFRESH_INTERVAL_MS) {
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
                if (shouldSend) sendPeer("phone.telemetry", buildTelemetry(bat))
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
        val pairKey = BridgeConfig.generateToken()
        val exp = pairStore.create(pairKey, mode)
        pairExpiryJob = scope.launch {
            delay(PairQr.QR_TTL_MS)
            cancelPairSession()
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
                            if (pairMqttClient === localPm) cancelPairSession()
                            else localPm?.disconnect()
                        }
                    }
                },
                onStateChange = { ok, detail ->
                    if (!ok) {
                        emitLog("Pair MQTT: $detail")
                        if (pairMqttClient === localPm && retryCount.incrementAndGet() <= 3) {
                            scope.launch {
                                delay(400)
                                if (pairMqttClient === localPm) localPm?.connect()
                            }
                        }
                    }
                },
                onLog = { emitLog(it) },
                rotateOnFirstOpenFailure = true
            )
            pairMqttClient = localPm
            localPm.connect()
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
            val http = pairCfHttp ?: OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build().also { pairCfHttp = it }
            val req = runCatching {
                Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $phoneToken")
                    .build()
            }.getOrElse { err ->
                emitLog("Pair $label invalid URL or token: ${err.message}")
                return pairKey to exp
            }
            pairCfSocket = runCatching {
                http.newWebSocket(req, object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val (type, _) = MqttE2eCodec.openEnvelope(
                            pairKeySpec, "c2s", pairReplay, text.toByteArray(Charsets.UTF_8)
                        ) ?: return
                        if (type == "pair.claim") {
                            val grant = redeemPairSession(pairKey, mode) ?: run {
                                webSocket.close(1011, "pair_unavailable")
                                if (pairCfSocket === webSocket) {
                                    pairCfSocket = null
                                    cancelPairSession()
                                }
                                return
                            }
                            val sealed = MqttE2eCodec.sealEnvelope(pairKeySpec, "s2c", "pair.grant", grant)
                            webSocket.send(String(sealed, Charsets.UTF_8))
                            emitLog("$label: client claimed keys via one-time QR")
                            scope.launch {
                                delay(1_500)
                                if (pairCfSocket === webSocket) cancelPairSession()
                                else webSocket.close(1000, "paired")
                            }
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (pairCfSocket === webSocket) emitLog("Pair $label err: ${t.message}")
                    }
                })
            }.onFailure { err ->
                emitLog("Pair $label connect err: ${err.message}")
            }.getOrNull()
        }
        return pairKey to exp
    }

    fun cancelPairSession() {
        pairExpiryJob?.cancel()
        pairExpiryJob = null
        pairStore.clear()
        pairMqttClient?.disconnect()
        pairMqttClient = null
        pairCfSocket?.close(1000, "cancelled")
        pairCfSocket = null
        if (!pcOnline) clientOfflineSinceMs = monoMs()
    }

    private fun redeemPairSession(candidate: String, mode: String): JSONObject? {
        val relayToken = activeRelayClientToken
        if ((mode == "cf" || mode == "vps") && relayToken.isBlank()) return null
        if (!pairStore.redeem(candidate, mode)) return null
        pairExpiryJob?.cancel()
        pairExpiryJob = null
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
            put("device_model", formatDeviceModel(Build.MODEL, Build.DEVICE, Build.MANUFACTURER))
            put("priv_audio_ready", SetupActivity.hasPrivAppAudioPerms(this@BridgeService))
            put("audio_backend", if (SharedHelpers.isMediaTekHal()) "mtk_webrtc_incall" else "aosp_webrtc_incall")
            val isPaused = chargeLimit.paused == true
            val rawCurrentMa = RootHelper.readBatteryCurrentMa(this@BridgeService, chargeLimitPaused = isPaused)
            val actuallyDischarging = RootHelper.isDischargingNow(this@BridgeService, chargeLimitPaused = isPaused)
            val effectiveCharging = !actuallyDischarging && (bat.activelyCharging || (bat.plugged && !isPaused))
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
            if (chargeLimit.mode.isNotBlank()) put("charge_limit_mode", chargeLimit.mode)
            chargeLimit.lastTarget?.let { put("charge_limit_target", it) }
            rawCurrentMa?.let { rawMa ->
                put(
                    "battery_current_ma",
                    SharedHelpers.normalizeBatteryCurrentWithPolarity(
                        rawMa,
                        RootHelper.chargingCurrentSign(),
                        effectiveCharging,
                        actuallyDischarging
                    )
                )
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
            if (BridgeUpdateServer.lastOtaStatus.isNotBlank()) put("last_ota_status", BridgeUpdateServer.lastOtaStatus)
            if (BridgeUpdateServer.lastOtaSeq > 0L) put("last_ota_seq", BridgeUpdateServer.lastOtaSeq)
            put("sims", dualSim.buildSimsJson())
        }
    }

    private fun sendJsonArrayChunked(arr: JSONArray, batchSize: Int, sendBatch: (idx: Int, chunk: JSONArray) -> Unit) {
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

    private fun pushSyncOverWs() {
        val isMqtt = activeMode == "mqtt"
        val callsLimit = if (isMqtt) 50 else 100
        val smsLimit = if (isMqtt) 50 else 100
        val contactsLimit = if (isMqtt) 150 else 500
        val calls = telephony.readRecentCalls(callsLimit)
        sendJsonArrayChunked(calls, 50) { _, chunk ->
            sendPeer("sync.calls", JSONObject().put("items", chunk))
        }
        val readIds = config.readSmsIds()
        val sms = telephony.readRecentSms(smsLimit)
        for (i in 0 until sms.length()) {
            val o = sms.optJSONObject(i) ?: continue
            if (o.optString("external_id") in readIds) o.put("is_read", true)
        }
        sendJsonArrayChunked(sms, 20) { _, chunk ->
            sendPeer("sync.sms", JSONObject().put("items", chunk))
        }
        val contacts = telephony.readContacts(contactsLimit)
        sendJsonArrayChunked(contacts, 100) { idx, chunk ->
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
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "gsmbridge:wifilock").apply {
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
        onLog?.invoke(msg)
        if (activeMode == "p2p" && msg.contains("WebRTC", ignoreCase = true)) {
            p2pServer?.sendToClients("bridge.log", JSONObject().put("msg", msg))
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
        cancelPairSession()
        stopCurrentTransport()
        pairCfHttp?.dispatcher?.executorService?.shutdown()
        pairCfHttp?.connectionPool?.evictAll()
        pairCfHttp = null
        scope.cancel()
        runCatching {
            rtcExecutor.submit {
                diagEcho.close()
                diagEcho.clearCallbacks()
                webRtc.release()
            }.get(2, TimeUnit.SECONDS)
        }.onFailure {
            diagEcho.close()
            diagEcho.clearCallbacks()
            webRtc.release()
        }
        rtcExecutor.shutdownNow()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
