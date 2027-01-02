package ru.gsmbridge.client

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteDatabase
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import ru.gsmbridge.shared.ChannelProbeResult
import ru.gsmbridge.shared.ChannelProbes
import ru.gsmbridge.shared.FailoverScheduler
import ru.gsmbridge.shared.MqttE2eClient
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import ru.gsmbridge.shared.TurnProbe
import ru.gsmbridge.shared.TurnProbeResult
import ru.gsmbridge.shared.TurnProfile
import java.io.IOException
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/** Immutable snapshot of active call state so UI readers never observe half-updated fields. */
data class CallSnapshot(
    val callId: String? = null,
    val number: String = "",
    val contact: String = "",
    val simSlot: Int = 0,
    val state: String = "idle",
    val direction: String = "",
    val startedAtMs: Long = 0L,
    val connectedAtMs: Long = 0L,
    val holdStartedAtMs: Long = 0L,
    val heldTotalMs: Long = 0L,
    val muted: Boolean = false,
    val held: Boolean = false,
    val redmiMicMuted: Boolean = true
) {
    fun callerName(context: Context): String =
        contact.ifBlank { number.ifBlank { context.getString(R.string.call_unknown) } }

    fun effectiveState(): String = if (held && state == "active") "holding" else state

    fun effectiveConnectedBaseMs(nowMs: Long = System.currentTimeMillis()): Long =
        ClientLogic.callChronometerBaseMs(connectedAtMs, heldTotalMs, holdStartedAtMs, nowMs)

    fun withHold(nowHeld: Boolean, nowMs: Long = System.currentTimeMillis()): CallSnapshot = when {
        nowHeld -> copy(
            held = true,
            holdStartedAtMs = if (connectedAtMs > 0L && holdStartedAtMs == 0L) nowMs else holdStartedAtMs
        )
        holdStartedAtMs > 0L -> copy(
            held = false,
            heldTotalMs = if (connectedAtMs > 0L) {
                heldTotalMs + (nowMs - holdStartedAtMs).coerceAtLeast(0L)
            } else heldTotalMs,
            holdStartedAtMs = 0L
        )
        else -> copy(held = false)
    }
}

class ClientService : Service() {

    companion object {
        const val CHANNEL_SERVICE = ClientNotifications.CHANNEL_SERVICE
        const val CHANNEL_ALERTS = ClientNotifications.CHANNEL_ALERTS
        const val NOTIF_SVC = ClientNotifications.NOTIF_SVC
        const val NOTIF_ALERT_OFFLINE = ClientNotifications.NOTIF_ALERT_OFFLINE
        const val NOTIF_ALERT_BATTERY = ClientNotifications.NOTIF_ALERT_BATTERY
        const val NOTIF_ALERT_TEMP = ClientNotifications.NOTIF_ALERT_TEMP

        fun cancelSmsNotification(context: Context, slot: Int, address: String) =
            ClientNotifications.cancelSms(context, slot, address)

        @Volatile var instance: ClientService? = null
        @Volatile var connected = false
        @Volatile var phoneOnline = false
        @Volatile var lastTelemetry: JSONObject? = null

        private val callStateLock = Any()
        @Volatile var callSnapshot: CallSnapshot = CallSnapshot()
            private set

        internal fun updateCallState(transform: (CallSnapshot) -> CallSnapshot): CallSnapshot =
            synchronized(callStateLock) { transform(callSnapshot).also { callSnapshot = it } }

        val activeCallId: String? get() = callSnapshot.callId
        val activeCallState: String get() = callSnapshot.state
        val activeCallMuted: Boolean get() = callSnapshot.muted
        val activeCallHeld: Boolean get() = callSnapshot.held
        val activeCallRedmiMicMuted: Boolean get() = callSnapshot.redmiMicMuted

        @Volatile var lastStatsText: String = ""
        @Volatile var lastMetricsSnapshot: ClientLogic.CallMetricsSnapshot? = null
        @Volatile var webrtcInitiatedByThisClient: Boolean = false
        @Volatile private var serverUpdatingUntilMs: Long = 0L
        @Volatile private var serverRestartObserved: Boolean = false
        @Volatile private var prevOtaStatusBeforeUpdate: String = ""
        @Volatile private var prevServerVersionBeforeUpdate: String = ""
        @Volatile private var prevOtaSeqBeforeUpdate: Long = 0L
        @Volatile var lastOtaNotice: String = ""
        val channelProbes = ConcurrentHashMap<String, ChannelProbeResult>()
        @Volatile var pendingSwitchTargetType: String? = null
        @Volatile var pendingSwitchPinToTop: Boolean = true
        @Volatile var pendingSwitchProfilesOverride: List<TransportProfile>? = null
        @Volatile var serverRelayOtaVersion: Int = 0
        @Volatile var cfDynamicHasTurn: Boolean? = null
        @Volatile var vpsDynamicHasTurn: Boolean? = null
        @Volatile var localTailscaleVpnActive: Boolean? = null
        @Volatile var callConnectingHint: String = ""
        @Volatile var serverAudioCapabilities: ru.gsmbridge.shared.DeviceAudioCapabilities? = null
        @Volatile var serverAudioProfile: ru.gsmbridge.shared.ServerAudioProfile = ru.gsmbridge.shared.ServerAudioProfile()
        @Volatile var lastMergedCallReport: ru.gsmbridge.shared.CallAudioReport? = null
        @Volatile var pendingHardAudioFailure: Boolean = false
        @Volatile var dismissedAudioReportTs: Long = 0L
        val triedAudioPairKeys: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet())
        @Volatile var serverChargeCapabilities: ru.gsmbridge.shared.ChargeCapabilities? = null
        @Volatile var serverChargeProfile: ru.gsmbridge.shared.ChargeControlProfile = ru.gsmbridge.shared.ChargeControlProfile()
        @Volatile var serverChargeDiagState: ru.gsmbridge.shared.ChargeDiagState? = null
        val turnProbes = ConcurrentHashMap<String, TurnProbeResult>()
        private val lastServerActionNoticeRef = AtomicReference<String?>(null)
        var lastServerActionNotice: String
            get() = lastServerActionNoticeRef.get().orEmpty()
            set(value) { lastServerActionNoticeRef.set(value.takeIf { it.isNotBlank() }) }

        fun isToneRelayCallBlocked(prefs: ClientPrefs): Boolean =
            prefs.connectionMode == "mqtt" && !prefs.hasEnabledTurnForChannel("mqtt", cfDynamicHasTurn)
        @Volatile var pendingChargeLimitAction: Boolean = false
        @Volatile var pendingOemKillerAction: Boolean = false
        private val lastProvisionResultRef = AtomicReference<JSONObject?>(null)
        private val lastDiagSmsStatusRef = AtomicReference<JSONObject?>(null)
        private val lastServerLogsTextRef = AtomicReference<String?>(null)
        private val pendingSwitchNotice = AtomicReference<String?>(null)
        private val pendingUssdResults = ConcurrentLinkedQueue<JSONObject>()

        fun serverSupportsRelayOta(): Boolean = serverRelayOtaVersion >= 2

        fun consumeServerActionNotice(): String? =
            lastServerActionNoticeRef.getAndSet(null)?.takeIf { it.isNotBlank() }

        fun consumeSwitchNotice(): String? = pendingSwitchNotice.getAndSet(null)
        fun consumeProvisionResult(): JSONObject? = lastProvisionResultRef.getAndSet(null)
        fun consumeDiagSmsStatus(): JSONObject? = lastDiagSmsStatusRef.getAndSet(null)
        fun consumeServerLogs(): String? = lastServerLogsTextRef.getAndSet(null)
        fun consumePendingUssdResult(): JSONObject? = pendingUssdResults.poll()
        internal fun notifySmsUpdated() { notifyEvent("sms") }

        fun markServerUpdating(nowMs: Long = System.currentTimeMillis()) {
            prevOtaStatusBeforeUpdate = lastTelemetry?.optString("last_ota_status")?.trim().orEmpty()
            prevServerVersionBeforeUpdate = lastTelemetry?.optString("app_version")?.trim().orEmpty()
            prevOtaSeqBeforeUpdate = lastTelemetry?.optLong("last_ota_seq", 0L) ?: 0L
            serverUpdatingUntilMs = nowMs + 90_000L
            serverRestartObserved = !phoneOnline
            lastOtaNotice = ""
            instance?.scheduleOtaTimeout()
        }

        fun isServerUpdating(nowMs: Long = System.currentTimeMillis()): Boolean =
            serverUpdatingUntilMs > 0L && nowMs < serverUpdatingUntilMs

        fun notifyOtaProgress() {
            notifyEvent("ota_progress")
        }

        /** Evaluates post-OTA telemetry; returns notice text when update finished or failed with a new error. */
        internal fun evaluateOtaTelemetry(
            updatingUntilMs: Long,
            restartObserved: Boolean,
            prevOtaStatus: String,
            nowMs: Long,
            appVersion: String,
            otaStatus: String,
            installedFmt: (String) -> String = { ver -> "Обновление установлено: Tone Server v$ver" },
            failedFmt: (String, String) -> String = { ver, ota -> "Обновление не установлено (Tone Server v$ver; OTA: $ota)" },
            prevServerVersion: String = "",
            otaSeq: Long = 0L,
            prevOtaSeq: Long = 0L
        ): String? {
            if (updatingUntilMs <= 0L || nowMs >= updatingUntilMs) return null
            val ver = appVersion.trim().ifBlank { "?" }
            val ota = otaStatus.trim()
            val hasNewOtaSeq = otaSeq > 0L && otaSeq > prevOtaSeq
            if (ota.isNotEmpty() && !ota.startsWith("exit=0") && (hasNewOtaSeq || ota != prevOtaStatus)) {
                return failedFmt(ver, ota)
            }
            if (hasNewOtaSeq && ota.startsWith("exit=0")) {
                return installedFmt(ver)
            }
            val prevVer = prevServerVersion.trim()
            val versionChanged = prevVer.isNotEmpty() && ver != "?" && ver != prevVer
            if (!restartObserved && !versionChanged) return null
            return installedFmt(ver)
        }

        private val eventListeners = CopyOnWriteArraySet<(String) -> Unit>()
        fun addEventListener(l: (String) -> Unit) { eventListeners.add(l) }
        fun removeEventListener(l: (String) -> Unit) { eventListeners.remove(l) }
        private fun notifyEvent(type: String) { for (l in eventListeners) l(type) }

        private val shellListeners = CopyOnWriteArraySet<(String, String, Boolean, Int?, Boolean, Boolean) -> Unit>()
        fun addShellListener(l: (String, String, Boolean, Int?, Boolean, Boolean) -> Unit) { shellListeners.add(l) }
        fun removeShellListener(l: (String, String, Boolean, Int?, Boolean, Boolean) -> Unit) { shellListeners.remove(l) }
        private fun notifyShell(
            execId: String,
            chunk: String,
            isExit: Boolean,
            exitCode: Int? = null,
            timedOut: Boolean = false,
            truncated: Boolean = false
        ) {
            for (l in shellListeners) l(execId, chunk, isExit, exitCode, timedOut, truncated)
        }

        val DEFAULT_MQTT_STUN_URLS = listOf(
            "stun:stun.cloudflare.com:3478",
            "stun:stun.l.google.com:19302",
            "stun:stun.sipnet.ru:3478"
        )

        fun formatCallState(context: Context, state: String, connectedAtMs: Long = 0L): String = when (state) {
            "ringing" -> context.getString(R.string.call_state_ringing)
            "dialing" -> context.getString(R.string.call_state_dialing)
            "connecting" -> context.getString(R.string.call_state_connecting)
            "holding" -> context.getString(R.string.call_state_holding)
            "active" -> if (connectedAtMs > 0L) {
                val s = ((System.currentTimeMillis() - connectedAtMs) / 1000L).coerceAtLeast(0L)
                "%02d:%02d".format(s / 60, s % 60)
            } else context.getString(R.string.call_state_active)
            else -> state
        }

        const val ACTION_CALL_ANSWER = "ru.gsmbridge.client.ACTION_CALL_ANSWER"
        const val ACTION_CALL_HANGUP = "ru.gsmbridge.client.ACTION_CALL_HANGUP"
        const val ACTION_CALL_TOGGLE_MUTE = "ru.gsmbridge.client.ACTION_CALL_TOGGLE_MUTE"
        const val ACTION_CALL_CYCLE_ROUTE = "ru.gsmbridge.client.ACTION_CALL_CYCLE_ROUTE"
        const val EXTRA_AUTO_ANSWER = "auto_answer"

        fun openCallIntent(context: android.content.Context, autoAnswer: Boolean = false): Intent =
            Intent(context, IncomingCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                if (autoAnswer) putExtra(EXTRA_AUTO_ANSWER, true)
            }

        var onLog: ((String) -> Unit)? = null
    }

    private data class BoundWs(val ws: WebSocket, val mode: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val cfHttp = http.newBuilder()
        .pingInterval(10, TimeUnit.SECONDS)
        .build()
    private val cfIceHttp = cfHttp.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()
    private val p2pFastHttp = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()
    private val dbSyncExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "tone-db-sync") }
    private val compat by lazy {
        ClientCompatController(
            prefsProvider = { prefs },
            isServerOnline = { connected && phoneOnline },
            send = { t, payload -> send(t, payload) },
            snapshotClientRtp = { webRtc.snapshotRtpSummary() },
            applyClientWebRtcProfile = { prof -> webRtc.applyAudioProfile(prof) },
            notifyEvent = { ev -> notifyEvent(ev) }
        )
    }
    private val dbSyncDispatcher = dbSyncExecutor.asCoroutineDispatcher()

    lateinit var db: ClientDb
        private set
    lateinit var prefs: ClientPrefs
        private set
    private lateinit var webRtc: ClientWebRtc
    private data class QueuedCfFrame(val text: String, val priority: Boolean)
    private val wsLock = Any()
    private val ringLock = Any()
    @Volatile private var boundWs: BoundWs? = null
    @Volatile private var rotatingCfWs: WebSocket? = null
    @Volatile private var drainingCfWs: WebSocket? = null
    @Volatile private var cfSocketBytes: Long = 0L
    @Volatile private var cfSocketOpenedMonoMs: Long = 0L
    @Volatile private var cfCallSetupFreezeUntilMonoMs: Long = 0L
    @Volatile private var pendingCfRotateDeferred: CompletableDeferred<Boolean>? = null
    @Volatile private var pendingRelayIceDeferred: CompletableDeferred<Boolean>? = null
    private val cfHandoffQueue = ArrayDeque<QueuedCfFrame>()
    @Volatile private var lastCfRotateAttemptMonoMs: Long = 0L
    @Volatile private var lastCfRotateFailMonoMs: Long = 0L
    @Volatile private var lastCfWsReq: Request? = null
    @Volatile private var lastCfRotateWsReq: Request? = null
    @Volatile private var reconnectAttempts: Int = 0
    @Volatile private var earlyConnectFails: Int = 0
    @Volatile private var lastEarlyConnectFailMonoMs: Long = 0L
    @Volatile private var activeNetworkHandle: Long = -1L
    @Volatile private var lastNetworkKind: String = ""
    @Volatile private var iceRestartCallId: String? = null
    @Volatile private var iceRestartCount: Int = 0
    @Volatile private var answerReceivedForCallId: String? = null
    private val offerSeq = AtomicLong(0L)
    @Volatile private var activeOfferSeq: Long = 0L
    @Volatile private var activeCallTurnBatch: Int = 0
    @Volatile private var activePreConnectOfferMeta: JSONObject? = null
    @Volatile private var cachedCfTurnIce: List<PeerConnection.IceServer> = emptyList()
    @Volatile private var lastBgCfIceRefreshMonoMs: Long = 0L
    @Volatile private var lastAutoPriorityPeriodicMonoMs: Long = 0L
    private var callStartJob: Job? = null
    private var preConnectRecoveryJob: Job? = null
    private var cfHandoffSafeguardJob: Job? = null
    @Volatile private var pendingOtaReturnProfile: TransportProfile? = null
    private val recentDropTimestamps = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private var networkLivenessJob: Job? = null
    private var autoPriorityJob: Job? = null
    private var failbackPreProbeJob: Job? = null
    @Volatile private var activeMode = "p2p"
    @Volatile private var activeProfileId = ""
    @Volatile private var activeTargetKey = ""
    @Volatile private var mqttClient: MqttE2eClient? = null
    @Volatile private var mqttConfigKey: String? = null
    @Volatile private var lastPeerSeenMonoMs = 0L
    @Volatile private var lastPeerPingSentMonoMs = 0L
    @Volatile private var mqttWaitingSinceMonoMs = 0L
    @Volatile private var lastMqttBeaconMonoMs = 0L
    @Volatile private var lastMqttBrokerStepMonoMs = 0L
    @Volatile private var mqttBrokerStepCount = 0
    @Volatile private var hasCompletedFullSync = false
    @Volatile private var cachedHasLocalData = false
    @Volatile private var relayWelcomeReceived = false
    @Volatile private var lastRelaySyncReqMonoMs = 0L
    private val relayReplay = ReplayGuard()
    @Volatile private var cachedRelayKeyPair: Pair<String, javax.crypto.spec.SecretKeySpec>? = null
    @Volatile private var lastDecryptWarnMs = 0L
    private var reconnectJob: Job? = null
    private var p2pResolveJob: Job? = null
    private var relayFastSyncJob: Job? = null
    private var offlineWatchJob: Job? = null
    private var preConnectJob: Job? = null
    private var managedSwitchJob: Job? = null
    private var p2pProbeJob: Job? = null
    @Volatile private var activeProbeWs: WebSocket? = null
    @Volatile private var p2pProbeWakeRequested = false
    private var otaTimeoutJob: Job? = null
    private var chargeLimitTimeoutJob: Job? = null
    private var oemKillerTimeoutJob: Job? = null
    private var diagSmsTimeoutJob: Job? = null
    @Volatile private var lastAllChannelsProbeMonoMs = 0L
    private val pendingPingProbes = ConcurrentHashMap<String, Pair<String, Long>>()
    private val otaManifestWaiters = ConcurrentHashMap<String, Pair<CountDownLatch, AtomicReference<String?>>>()
    private val otaSignalListeners = ConcurrentHashMap<String, (String, JSONObject) -> Unit>()
    @Volatile private var pendingSwitchRollbackProfile: TransportProfile? = null
    @Volatile private var pendingSwitchTargetProfile: TransportProfile? = null
    @Volatile private var pendingSwitchProfilesToCommit: List<TransportProfile>? = null
    @Volatile private var pendingSwitchTriedIds: Set<String> = emptySet()
    @Volatile private var pendingSwitchAcked = false
    @Volatile private var pendingSwitchManual = false
    @Volatile private var lastOnlineChannelKey: String? = null
    @Volatile private var lastSwitchedChannelKey: String? = null
    @Volatile private var lastNoTurnNotifiedChannelKey: String? = null
    @Volatile private var lastActiveTurnBatch: List<TurnProfile> = emptyList()
    @Volatile private var lastTurnUsageNotifyMonoMs: Long = 0L
    @Volatile private var callHadCustomTurnUsage: Boolean = false
    private val failoverController = FailoverController()
    @Volatile private var lastIceRefreshMs = 0L
    @Volatile private var pendingActionType = ""
    @Volatile private var pendingActionSinceMs = 0L
    @Volatile private var uptimeBeforeRebootSec = -1L
    @Volatile private var sawDisconnectAfterAction = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var vpnNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastKnownVpnUp: Boolean = true
    @Volatile private var currentAttemptStartedMonoMs: Long = 0L
    @Volatile private var pendingProfileSyncOnOnline: Boolean = false
    private val channelCooldownUntilMonoMs = ConcurrentHashMap<String, Long>()
    private val consecutiveWssFailsByType = ConcurrentHashMap<String, Int>()
    private val serverChannelHealth = ConcurrentHashMap<String, Boolean>()
    @Volatile private var stoppedByUser = false
    @Volatile private var dynamicIceServers: List<PeerConnection.IceServer> = emptyList()
    @Volatile private var dynamicIceUpdatedMonoMs: Long = 0L
    @Volatile private var webRtcStartedForCallId: String? = null
    @Volatile private var lastRejectedCallId: String? = null
    private val recentEndedCallIds = LinkedHashSet<String>()
    private fun rememberEndedCall(callId: String) {
        if (callId.isBlank()) return
        synchronized(recentEndedCallIds) {
            recentEndedCallIds.add(callId)
            while (recentEndedCallIds.size > 20) {
                val it = recentEndedCallIds.iterator()
                if (it.hasNext()) { it.next(); it.remove() } else break
            }
        }
    }
    @Volatile private var lastOfflineAlertMs = 0L
    @Volatile private var lastBatteryAlertMs = 0L
    @Volatile private var lastTempAlertMs = 0L
    @Volatile private var lastAutoUpdateAttemptMs = 0L
    @Volatile private var offlineSinceMs = 0L
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private val pendingUssdMeta = ConcurrentHashMap<String, Pair<Int, String>>()
    private val pendingUssdTimeouts = ConcurrentHashMap<String, Job>()

    private fun monoMs(): Long = SharedHelpers.monoMs()

    private fun isSwitchInProgress(): Boolean =
        managedSwitchJob?.isActive == true || p2pProbeJob?.isActive == true || pendingSwitchTargetProfile != null

    private fun cancelPendingCfRotateLocked(): CompletableDeferred<Boolean>? =
        pendingCfRotateDeferred.also { pendingCfRotateDeferred = null }

    private fun recordEarlyConnectFailure() {
        earlyConnectFails = (earlyConnectFails + 1).coerceAtMost(20)
        lastEarlyConnectFailMonoMs = monoMs()
    }

    private fun emitSwitchNotice(msg: String) {
        pendingSwitchNotice.set(msg)
        notifyEvent("switch_notice")
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        ClientProfileManager.ensureInitialized(this)
        db = ClientDb.getInstance(applicationContext)
        prefs = ClientPrefs(this)
        prefs.clearLegacyRelayPhoneTokens()
        webRtc = ClientWebRtc(
            context = this,
            sendSignal = { type, payload ->
                if (type == "webrtc.ice" && SharedHelpers.shouldSkipIceCandidateForRelay(activeMode, payload.optString("candidate"))) {
                    return@ClientWebRtc
                }
                val ok = send(type, payload)
                if (type == "webrtc.offer") log("WebRTC offer sent (ok=$ok, mode=$activeMode)")
            },
            onStats = { s ->
                lastStatsText = s
                notifyEvent("stats")
            },
            onLog = { log(it) },
            onRouteChanged = {
                if (callSnapshot.state != "idle" && callSnapshot.state != "ringing") updateServiceNotif("")
                notifyEvent("route")
            },
            onIceConnected = { cid -> log("Client ICE connected ($cid), waiting for server webrtc.ready") },
            onIceFailed = { cid -> scope.launch { onWebRtcIceFailed(cid) } },
            onIceDisconnectedLong = { cid -> scope.launch { maybeRestartWebRtcIce(cid, "disconnected") } },
            activeChannelTitleProvider = { TransportProfile.shortTitle(activeMode) },
            resolveTurnDisplayTitle = { url ->
                val batch = lastActiveTurnBatch
                val matched = TurnProfile.matchRelayUrl(url, batch)
                    ?: if (url == null) batch.firstOrNull() else null
                matched?.displayTitle(getString(R.string.turn_profile_builtin_name))
            },
            onRelayBytesDelta = { url, delta ->
                if (delta > 0L) {
                    val matched = TurnProfile.matchRelayUrl(url, lastActiveTurnBatch)
                        ?: if (url == null) {
                            lastActiveTurnBatch.singleOrNull { !it.isBuiltInCf } ?: lastActiveTurnBatch.firstOrNull()
                        } else null
                    if (matched != null && !matched.isBuiltInCf) {
                        prefs.addTurnCycleBytes(matched.id, matched.resetDayOfMonth, delta)
                        callHadCustomTurnUsage = true
                        val now = monoMs()
                        if (lastTurnUsageNotifyMonoMs == 0L || (now - lastTurnUsageNotifyMonoMs) >= 10_000L) {
                            lastTurnUsageNotifyMonoMs = now
                            notifyEvent("turn_usage")
                        }
                    }
                }
            },
            profileProvider = { prefs.clientAudioProfile },
            onMetrics = { snap -> lastMetricsSnapshot = snap }
        )
        webRtc.warmUp()
        ClientNotifications.createChannels(this)
        activeMode = prefs.connectionMode
        loadCachedCfTurnFromPrefs()
        startForegroundSafe(currentServiceStatusText(), withMicrophone = false)
        if (!prefs.clientEnabled) {
            stoppedByUser = true
            stopSelf()
            return
        }
        if (!phoneOnline && offlineSinceMs == 0L) offlineSinceMs = monoMs()
        registerNetworkWatcher()
        startOfflineWatchdog()
        connect()
    }

    private fun startForegroundSafe(text: String, withMicrophone: Boolean) {
        val notif = buildServiceNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (withMicrophone && !hasMicPerm) {
                log("RECORD_AUDIO permission not granted — microphone capture unavailable")
            }
            val targetType = if (withMicrophone && hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching { startForeground(NOTIF_SVC, notif, targetType) }
                .onFailure { err ->
                    if (withMicrophone) {
                        log("Foreground microphone service upgrade denied (${err.javaClass.simpleName}): ${err.message}")
                        if (err is SecurityException) {
                            Handler(Looper.getMainLooper()).post {
                                Toast.makeText(
                                    applicationContext,
                                    getString(R.string.toast_mic_fgs_denied),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            if (callSnapshot.state != "idle") {
                                runCatching { startActivity(openCallIntent(this)) }
                            }
                        }
                        runCatching { startForeground(NOTIF_SVC, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
                    }
                }
        } else {
            startForeground(NOTIF_SVC, notif)
        }
    }

    private fun currentClientNetworkKind(): String {
        val cm = connectivityManager ?: (getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager) ?: return ""
        val nc = runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull() ?: return ""
        return when {
            nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> ""
        }
    }

    private fun preferredTypeForCurrentNetwork(): String = when (currentClientNetworkKind()) {
        "wifi" -> prefs.autoPriorityBestWifi
        "cellular" -> prefs.autoPriorityBestCellular
        else -> ""
    }

    private fun rememberBestChannelForCurrentNetwork(type: String) {
        when (currentClientNetworkKind()) {
            "wifi" -> if (prefs.autoPriorityBestWifi != type) prefs.autoPriorityBestWifi = type
            "cellular" -> if (prefs.autoPriorityBestCellular != type) prefs.autoPriorityBestCellular = type
        }
    }

    private fun activeCooldownTypes(nowMono: Long = monoMs()): Set<String> {
        val out = HashSet<String>()
        val it = channelCooldownUntilMonoMs.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value > nowMono) out.add(e.key) else it.remove()
        }
        return out
    }

    private fun putChannelCooldown(
        type: String,
        reason: String,
        durationMs: Long = FailoverScheduler.CHANNEL_COOLDOWN_MS
    ) {
        if (type.isBlank()) return
        val until = monoMs() + durationMs
        val prev = channelCooldownUntilMonoMs.put(type, until)
        if (prev == null || prev < monoMs()) {
            log("Channel cooldown: $type (${durationMs / 1000L}s, reason=$reason)")
        }
    }

    private fun clearChannelCooldown(type: String) {
        channelCooldownUntilMonoMs.remove(type)
        consecutiveWssFailsByType.remove(type)
    }

    fun clearAllChannelCooldowns() {
        channelCooldownUntilMonoMs.clear()
        consecutiveWssFailsByType.clear()
    }

    fun markPendingProfileSync() {
        pendingProfileSyncOnOnline = true
    }

    private fun refreshLocalTailscaleVpnActive(): Boolean =
        ClientLogic.hasLocalTailscaleInterface(this).also { localTailscaleVpnActive = it }

    private fun currentSkippedTypes(): Set<String> =
        if (!refreshLocalTailscaleVpnActive()) setOf("p2p") else emptySet()

    private fun switchAwayFromDeadP2p(reason: String) {
        if (stoppedByUser || !prefs.clientEnabled || activeMode != "p2p" || callSnapshot.state != "idle") return
        val enabled = prefs.getTransportProfiles().filter { it.enabled && it.isValidForClient() }
        val next = FailoverScheduler.selectClientOfflineSweepProfile(
            enabledProfiles = enabled,
            currentProfileId = activeProfileId,
            attemptStartedMs = 0L,
            nowMs = monoMs(),
            skippedTypes = setOf("p2p"),
            cooldownTypes = activeCooldownTypes()
        )
        if (next != null && next.type != "p2p") {
            log("Tailscale VPN down ($reason) — skipping P2P -> ${next.displayTitle()}")
            applyPhoneOnline(false)
            prefs.applyProfile(next)
            connect()
            notifyEvent("connection")
        }
    }

    private fun recordChannelDrop(type: String) {
        if (type.isBlank()) return
        if (type == "p2p" && !refreshLocalTailscaleVpnActive()) {
            switchAwayFromDeadP2p("vpn_absent")
            if (prefs.autoPriorityEnabled && callSnapshot.state == "idle" &&
                !isSwitchInProgress() && !isServerUpdating()
            ) {
                evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = false)
            }
            return
        }
        val now = monoMs()
        val dq = recentDropTimestamps.computeIfAbsent(type) { ArrayDeque() }
        val count = synchronized(dq) {
            dq.addLast(now)
            while (dq.isNotEmpty() && now - dq.first() > 5 * 60_000L) dq.removeFirst()
            dq.size
        }
        if (prefs.autoPriorityEnabled && count >= 2 && callSnapshot.state == "idle" &&
            !isSwitchInProgress() && !isServerUpdating()
        ) {
            evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = false)
        }
    }

    private fun snapshotRecentDropCounts(): Map<String, Int> {
        val now = monoMs()
        val out = HashMap<String, Int>()
        for ((k, dq) in recentDropTimestamps) {
            val n = synchronized(dq) {
                while (dq.isNotEmpty() && now - dq.first() > 5 * 60_000L) dq.removeFirst()
                dq.size
            }
            if (n > 0) out[k] = n
        }
        return out
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        lastNetworkKind = currentClientNetworkKind()
        activeNetworkHandle = runCatching { cm.activeNetwork?.networkHandle ?: -1L }.getOrDefault(-1L)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (stoppedByUser || !prefs.clientEnabled) return
                val handle = network.networkHandle
                val prevHandle = activeNetworkHandle
                activeNetworkHandle = handle
                val newKind = currentClientNetworkKind()
                val kindChanged = newKind.isNotEmpty() && lastNetworkKind.isNotEmpty() && newKind != lastNetworkKind
                if (newKind.isNotEmpty()) lastNetworkKind = newKind
                scope.launch { refreshLocalTailscaleVpnActive() }

                if (!connected) {
                    scheduleReconnect(immediate = true)
                } else if (prevHandle != -1L && prevHandle != handle) {
                    triggerFastNetworkLivenessCheck(waitMs = 2_500L, reason = "network switch")
                }
                if (kindChanged && prefs.autoPriorityEnabled && callSnapshot.state == "idle") {
                    scope.launch {
                        delay(1_500L)
                        if (!stoppedByUser && prefs.clientEnabled && prefs.autoPriorityEnabled && callSnapshot.state == "idle") {
                            evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = false)
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                if (stoppedByUser || !prefs.clientEnabled) return
                scope.launch { refreshLocalTailscaleVpnActive() }
                if (network.networkHandle == activeNetworkHandle && connected) {
                    triggerFastNetworkLivenessCheck(waitMs = 1_500L, reason = "network lost")
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onFailure { networkCallback = null }

        scope.launch {
            val up = refreshLocalTailscaleVpnActive()
            lastKnownVpnUp = up
            if (!up && activeMode == "p2p") {
                switchAwayFromDeadP2p("vpn_absent")
            }
        }
        val vpnCb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (stoppedByUser || !prefs.clientEnabled) return
                scope.launch {
                    delay(600L)
                    if (stoppedByUser || !prefs.clientEnabled) return@launch
                    val nowUp = refreshLocalTailscaleVpnActive()
                    if (nowUp && !lastKnownVpnUp) {
                        lastKnownVpnUp = true
                        clearChannelCooldown("p2p")
                        log("Tailscale VPN restored — probing channels")
                        probeAllChannelsAsync(force = true)
                        if (callSnapshot.state == "idle" && !isSwitchInProgress() && !isServerUpdating()) {
                            if (prefs.autoPriorityEnabled) {
                                evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = false)
                            } else {
                                val top = prefs.getTransportProfiles().firstOrNull { it.enabled && it.isValidForClient() }
                                if (top != null && top.type == "p2p" && activeMode != "p2p") {
                                    if (connected && phoneOnline) {
                                        requestManagedSwitch(top)
                                    } else {
                                        prefs.applyProfile(top)
                                        connect()
                                    }
                                }
                            }
                        }
                    }
                }
            }

            override fun onLost(network: Network) {
                if (stoppedByUser || !prefs.clientEnabled) return
                scope.launch {
                    delay(250L)
                    if (stoppedByUser || !prefs.clientEnabled) return@launch
                    if (!refreshLocalTailscaleVpnActive()) {
                        lastKnownVpnUp = false
                        if (activeMode == "p2p") {
                            switchAwayFromDeadP2p("vpn_lost")
                        }
                    }
                }
            }
        }
        val vpnReq = runCatching {
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
        }.getOrNull()
        if (vpnReq != null) {
            vpnNetworkCallback = vpnCb
            runCatching { cm.registerNetworkCallback(vpnReq, vpnCb) }
                .onFailure { vpnNetworkCallback = null }
        }
    }

    private fun triggerFastNetworkLivenessCheck(waitMs: Long, reason: String) {
        networkLivenessJob?.cancel()
        val beforeSeen = lastPeerSeenMonoMs
        networkLivenessJob = scope.launch {
            if (connected && phoneOnline) {
                send("ping", JSONObject())
            }
            delay(waitMs)
            if (stoppedByUser || !prefs.clientEnabled || !connected) return@launch
            if (lastPeerSeenMonoMs <= beforeSeen) {
                log("Fast handover ($reason): socket unresponsive — reconnecting")
                reconnectAttempts = 0
                if (activeMode == "mqtt") {
                    mqttClient?.connect()
                } else {
                    synchronized(wsLock) { boundWs?.ws }?.cancel()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.clientEnabled) {
            stoppedByUser = true
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            "RECONNECT" -> {
                earlyConnectFails = 0
                lastEarlyConnectFailMonoMs = 0L
                connect()
            }
            ACTION_CALL_ANSWER -> handleNotificationCallAnswer()
            ACTION_CALL_HANGUP -> if (callSnapshot.state != "idle") rejectOrHangup()
            ACTION_CALL_TOGGLE_MUTE -> {
                val st = callSnapshot.state
                if (st != "idle" && st != "ringing") setMuted(!callSnapshot.muted)
            }
            ACTION_CALL_CYCLE_ROUTE -> {
                val st = callSnapshot.state
                if (st != "idle" && st != "ringing") cycleAudioRoute()
            }
        }
        return START_STICKY
    }

    private fun handleNotificationCallAnswer() {
        val snap = callSnapshot
        if (snap.state != "ringing") return
        val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val isLocked = getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true
        when (ClientLogic.resolveNotificationAnswerAction(isLocked, hasMicPerm, isCallBlockedByToneRelay())) {
            ClientLogic.NotificationAnswerAction.ANSWER_BLOCKED_SHOW_UI -> {
                answerCurrent()
                runCatching { startActivity(openCallIntent(this)) }
            }
            ClientLogic.NotificationAnswerAction.ANSWER_DIRECT -> answerCurrent()
            ClientLogic.NotificationAnswerAction.OPEN_UI_AUTO_ANSWER ->
                runCatching { startActivity(openCallIntent(this, autoAnswer = true)) }
            ClientLogic.NotificationAnswerAction.OPEN_UI_ONLY ->
                runCatching { startActivity(openCallIntent(this, autoAnswer = false)) }
        }
    }

    private fun isRelayE2eMode(mode: String = activeMode): Boolean = mode == "cf" || mode == "vps"

    private fun relayE2eSecret(mode: String = activeMode): String =
        if (mode == "vps") prefs.vpsE2eKey else prefs.cfE2eKey

    private fun isNumericIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        return host.isNotEmpty() && host.all { it.isDigit() || it == '.' }
    }

    private fun handleWsDisconnect(
        webSocket: WebSocket,
        mode: String,
        logMessage: String,
        recordDrop: Boolean
    ) {
        var handoffPending = false
        var failedRotateWaiter: CompletableDeferred<Boolean>? = null
        val skipDisconnect = synchronized(wsLock) {
            if (mode == "cf" && drainingCfWs === webSocket) {
                drainingCfWs = null
                if (boundWs == null && rotatingCfWs != null) {
                    handoffPending = true
                }
                true
            } else if (rotatingCfWs === webSocket) {
                rotatingCfWs = null
                lastCfRotateFailMonoMs = monoMs()
                failedRotateWaiter = cancelPendingCfRotateLocked()
                if (boundWs == null && mode == "cf") {
                    cfHandoffQueue.clear()
                    connected = false
                    phoneOnline = false
                    relayWelcomeReceived = false
                    false
                } else {
                    true
                }
            } else if (boundWs?.ws !== webSocket) {
                true
            } else if (mode == "cf" && rotatingCfWs != null) {
                boundWs = null
                handoffPending = true
                true
            } else {
                boundWs = null
                cfHandoffQueue.clear()
                connected = false
                phoneOnline = false
                relayWelcomeReceived = false
                false
            }
        }
        failedRotateWaiter?.complete(false)
        if (handoffPending) {
            scheduleCfHandoffSafeguard()
            return
        }
        if (skipDisconnect) return
        if (stoppedByUser || !prefs.clientEnabled) return
        if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
        if (System.currentTimeMillis() < serverUpdatingUntilMs) {
            serverRestartObserved = true
            log("Server rebooting (installing update)...")
            updateServiceNotif(getString(R.string.upd_server_rebooting))
        } else {
            log(logMessage)
            if (recordDrop) recordChannelDrop(mode)
            updateServiceNotif(currentServiceStatusText())
        }
        notifyEvent("connection")
        scheduleReconnect()
    }

    private fun createBoundWsListener(
        mode: String,
        addr: String,
        isRelayE2e: Boolean,
        isRotation: Boolean
    ): WebSocketListener = object : WebSocketListener() {
        private fun isCurrent(webSocket: WebSocket): Boolean = synchronized(wsLock) { boundWs?.ws === webSocket }
        private fun isCurrentOrDraining(webSocket: WebSocket): Boolean =
            synchronized(wsLock) { boundWs?.ws === webSocket || (mode == "cf" && drainingCfWs === webSocket) }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (isRotation) {
                var replaced: WebSocket? = null
                var drainedBytes = 0L
                var rotateWaiter: CompletableDeferred<Boolean>? = null
                val promoted = synchronized(wsLock) {
                    if (rotatingCfWs !== webSocket || stoppedByUser || !prefs.clientEnabled || activeMode != mode) {
                        if (rotatingCfWs === webSocket) rotatingCfWs = null
                        false
                    } else {
                        replaced = boundWs?.ws
                        if (replaced != null) drainingCfWs = replaced
                        boundWs = BoundWs(webSocket, mode)
                        rotatingCfWs = null
                        cfSocketBytes = 0L
                        cfSocketOpenedMonoMs = monoMs()
                        connected = true
                        relayWelcomeReceived = false
                        rotateWaiter = cancelPendingCfRotateLocked()
                        while (cfHandoffQueue.isNotEmpty()) {
                            val queuedFrame = cfHandoffQueue.removeFirst()
                            if (webSocket.send(queuedFrame.text)) {
                                drainedBytes += queuedFrame.text.length.toLong() + 128L
                            }
                        }
                        true
                    }
                }
                if (!promoted) {
                    runCatching { webSocket.cancel() }
                    return
                }
                if (drainedBytes > 0L) accountCfBytes(drainedBytes)
                cfHandoffSafeguardJob?.cancel()
                cfHandoffSafeguardJob = null
                rotateWaiter?.complete(true)
                runCatching { replaced?.close(1000, "rotated") }
                return
            }
            if (!isCurrent(webSocket)) return
            earlyConnectFails = 0
            lastEarlyConnectFailMonoMs = 0L
            connected = true
            relayWelcomeReceived = false
            lastRelaySyncReqMonoMs = 0L
            if (mode == "cf") {
                cfSocketBytes = 0L
                cfSocketOpenedMonoMs = monoMs()
                synchronized(wsLock) {
                    drainingCfWs = null
                    cfHandoffQueue.clear()
                }
            }
            log("Connected (${mode.uppercase()}: $addr)")
            if (isRelayE2e) {
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                updateServiceNotif(currentServiceStatusText())
                scheduleFastRelaySyncRetries()
            } else if (pendingSwitchTargetProfile != null && activeProfileId == pendingSwitchTargetProfile?.id) {
                // During a managed P2P switch, wait for server's phone.welcome before confirming online.
                sendSyncRequest(forceFull = false)
            } else {
                applyPhoneOnline(true)
                sendSyncRequest(forceFull = false)
            }
            notifyEvent("connection")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrentOrDraining(webSocket)) return
            val countBytes = mode == "cf" && isCurrent(webSocket)
            try {
                if (isRelayE2e) {
                    val ctrl = SharedHelpers.parseRelayControl(text)
                    if (ctrl != null) {
                        handleRelayControl(ctrl.first, ctrl.second)
                        return
                    }
                    val secret = relayE2eSecret(mode)
                    if (secret.isBlank()) return
                    val opened = MqttE2eCodec.openEnvelope(
                        getRelayKey(secret), "s2c", relayReplay, text.toByteArray(Charsets.UTF_8)
                    )
                    if (opened == null) {
                        val now = monoMs()
                        if (lastDecryptWarnMs == 0L || now - lastDecryptWarnMs >= 10_000L) {
                            lastDecryptWarnMs = now
                            log("${mode.uppercase()} E2E decrypt failed — re-scan QR if key changed")
                        }
                        return
                    }
                    if (!phoneOnline) applyPhoneOnline(true)
                    runCatching { handleMessage(opened.first, opened.second) }
                        .onFailure { err -> log("${mode.uppercase()} message error (${opened.first}): ${err.message ?: err.javaClass.simpleName}") }
                    return
                }
                runCatching {
                    val env = JSONObject(text)
                    handleMessage(env.optString("type"), env.optJSONObject("payload") ?: JSONObject())
                }
            } finally {
                if (countBytes) accountCfBytes(text.length.toLong() + 128L)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            var handoffPending = false
            synchronized(wsLock) {
                if (mode == "cf" && boundWs?.ws === webSocket && rotatingCfWs != null) {
                    drainingCfWs = webSocket
                    boundWs = null
                    handoffPending = true
                }
            }
            if (handoffPending) scheduleCfHandoffSafeguard()
            runCatching { webSocket.close(code, reason) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handleWsDisconnect(
                webSocket = webSocket,
                mode = mode,
                logMessage = "Disconnected ($code): $reason",
                recordDrop = code != 1000
            )
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            val httpSuffix = if (code != null) " (HTTP $code)" else ""
            if (isRelayE2e && !isRotation) {
                if (code == 401 || code == 403) {
                    putChannelCooldown(mode, "http_$code")
                } else if (!phoneOnline) {
                    val fails = (consecutiveWssFailsByType[mode] ?: 0) + 1
                    consecutiveWssFailsByType[mode] = fails
                    if (fails >= 2) putChannelCooldown(mode, "wss_error")
                }
            }
            handleWsDisconnect(
                webSocket = webSocket,
                mode = mode,
                logMessage = "WS error$httpSuffix: ${t.message ?: t.javaClass.simpleName}",
                recordDrop = true
            )
        }
    }

    private fun scheduleCfHandoffSafeguard() {
        if (cfHandoffSafeguardJob?.isActive == true) return
        cfHandoffSafeguardJob = scope.launch {
            delay(4_000L)
            var dropped = false
            var staleRot: WebSocket? = null
            var failedWaiter: CompletableDeferred<Boolean>? = null
            synchronized(wsLock) {
                if (!stoppedByUser && prefs.clientEnabled && activeMode == "cf" && boundWs == null) {
                    staleRot = rotatingCfWs
                    rotatingCfWs = null
                    drainingCfWs = null
                    cfHandoffQueue.clear()
                    failedWaiter = cancelPendingCfRotateLocked()
                    connected = false
                    phoneOnline = false
                    relayWelcomeReceived = false
                    dropped = true
                }
            }
            staleRot?.cancel()
            failedWaiter?.complete(false)
            if (dropped) {
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                log("CF rotation handoff timed out — reconnecting")
                updateServiceNotif(currentServiceStatusText())
                notifyEvent("connection")
                scheduleReconnect()
            }
        }
    }

    private fun scheduleFastRelaySyncRetries() {
        relayFastSyncJob?.cancel()
        val expectedMode = activeMode
        val expectedProfile = activeProfileId
        relayFastSyncJob = scope.launch {
            for (waitMs in listOf(1_200L, 1_300L)) {
                delay(waitMs)
                if (stoppedByUser || !prefs.clientEnabled || phoneOnline || !connected ||
                    activeMode != expectedMode || activeProfileId != expectedProfile
                ) return@launch
                sendSyncRequest(forceFull = false)
            }
        }
    }

    private fun accountCfBytes(delta: Long) {
        if (delta <= 0L || activeMode != "cf") return
        val total = synchronized(wsLock) {
            cfSocketBytes += delta
            cfSocketBytes
        }
        if (total >= ClientLogic.CF_ROTATE_THRESHOLD_BYTES) {
            maybeRotateCfSocket(ClientLogic.CF_ROTATE_THRESHOLD_BYTES)
        }
    }

    private fun maybeRotateCfSocket(
        minBytes: Long = ClientLogic.CF_ROTATE_THRESHOLD_BYTES,
        forceIgnoreThreshold: Boolean = false
    ): CompletableDeferred<Boolean>? {
        val now = monoMs()
        val addr = prefs.cfWorkerUrl
        val listener = createBoundWsListener("cf", addr, isRelayE2e = true, isRotation = true)
        return synchronized(wsLock) {
            if (stoppedByUser || !prefs.clientEnabled || !connected || !phoneOnline || boundWs?.mode != "cf") {
                return@synchronized null
            }
            if (rotatingCfWs != null) {
                return@synchronized pendingCfRotateDeferred ?: CompletableDeferred<Boolean>().also { pendingCfRotateDeferred = it }
            }
            if (!forceIgnoreThreshold && !ClientLogic.shouldRotateCfSocket(
                    mode = activeMode,
                    currentBytes = cfSocketBytes,
                    minBytes = minBytes,
                    lastAttemptMonoMs = lastCfRotateAttemptMonoMs,
                    lastFailMonoMs = lastCfRotateFailMonoMs,
                    nowMonoMs = now,
                    socketOpenedMonoMs = cfSocketOpenedMonoMs,
                    freezeUntilMonoMs = cfCallSetupFreezeUntilMonoMs
                )
            ) {
                return@synchronized null
            }
            val r = lastCfRotateWsReq ?: lastCfWsReq ?: return@synchronized null
            lastCfRotateAttemptMonoMs = now
            val d = CompletableDeferred<Boolean>()
            pendingCfRotateDeferred = d
            runCatching {
                rotatingCfWs = cfHttp.newWebSocket(r, listener)
            }.onFailure {
                lastCfRotateFailMonoMs = monoMs()
                if (pendingCfRotateDeferred === d) pendingCfRotateDeferred = null
                d.complete(false)
            }
            d
        }
    }

    private suspend fun awaitPreCallCfRotation(timeoutMs: Long = 1_200L) {
        if (activeMode != "cf" || !connected || !phoneOnline) return
        val needsPreRotate = synchronized(wsLock) {
            rotatingCfWs != null ||
                cfSocketBytes >= ClientLogic.CF_ROTATE_PRECALL_BYTES ||
                (cfSocketOpenedMonoMs > 0L && (monoMs() - cfSocketOpenedMonoMs) >= 30_000L)
        }
        if (needsPreRotate) {
            val d = maybeRotateCfSocket(ClientLogic.CF_ROTATE_PRECALL_BYTES, forceIgnoreThreshold = true)
            if (d != null) withTimeoutOrNull(timeoutMs) { d.await() }
        }
        cfCallSetupFreezeUntilMonoMs = monoMs() + 12_000L
    }

    private suspend fun forceFreshCfSocketForRetry(timeoutMs: Long = 2_200L): Boolean {
        if (activeMode != "cf") return true
        val d = maybeRotateCfSocket(0L, forceIgnoreThreshold = true)
        val ok = if (d != null) withTimeoutOrNull(timeoutMs) { d.await() } == true else false
        if (!ok && activeMode == "cf") {
            // Current socket may be half-open; force clean reconnect so the retry offer gets a fresh TCP/TLS pipe.
            synchronized(wsLock) { boundWs?.ws }?.cancel()
            for (step in 0 until 8) {
                delay(250L)
                if (connected && phoneOnline && activeMode == "cf") break
            }
        }
        cfCallSetupFreezeUntilMonoMs = monoMs() + 12_000L
        return connected && phoneOnline
    }

    private fun openBoundWebSocket(mode: String, addr: String, url: String, token: String, expectedProfileId: String) {
        val isRelayE2e = isRelayE2eMode(mode)
        val wsUrl = if (mode == "cf") {
            val sep = if ('?' in url) "&" else "?"
            "$url${sep}cid=${prefs.clientInstanceId}"
        } else url
        val req = runCatching {
            val builder = Request.Builder()
                .url(wsUrl)
                .header("Authorization", "Bearer $token")
            if (isRelayE2e) builder.header("X-Web-Token", token)
            builder.build()
        }.getOrElse { err ->
            log("Invalid WS URL ($wsUrl): ${err.message ?: err.javaClass.simpleName}")
            recordEarlyConnectFailure()
            if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
            notifyEvent("connection")
            return
        }
        val rotReq = if (mode == "cf") {
            val rotUrl = if ('?' in wsUrl) "$wsUrl&rotate=1" else "$wsUrl?rotate=1"
            runCatching {
                Request.Builder()
                    .url(rotUrl)
                    .header("Authorization", "Bearer $token")
                    .header("X-Web-Token", token)
                    .build()
            }.getOrNull() ?: req
        } else null
        val listener = createBoundWsListener(mode, addr, isRelayE2e, isRotation = false)
        var prevRot: WebSocket? = null
        var prevDrain: WebSocket? = null
        var prevRotateWaiter: CompletableDeferred<Boolean>? = null
        val opened = runCatching {
            val wsClient = when (mode) {
                "p2p" -> p2pFastHttp
                "cf" -> cfHttp
                else -> http
            }
            synchronized(wsLock) {
                if (stoppedByUser || !prefs.clientEnabled || activeMode != mode || activeProfileId != expectedProfileId) {
                    return@synchronized null
                }
                val prev = boundWs?.ws
                prevRot = rotatingCfWs
                rotatingCfWs = null
                prevDrain = drainingCfWs
                drainingCfWs = null
                prevRotateWaiter = cancelPendingCfRotateLocked()
                cfSocketBytes = 0L
                lastCfWsReq = if (mode == "cf") req else null
                lastCfRotateWsReq = rotReq
                boundWs = BoundWs(wsClient.newWebSocket(req, listener), mode)
                prev
            }
        }.getOrElse { err ->
            log("WS connect failed: ${err.message ?: err.javaClass.simpleName}")
            recordEarlyConnectFailure()
            if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
            notifyEvent("connection")
            return
        }
        prevRotateWaiter?.complete(false)
        opened?.cancel()
        prevRot?.cancel()
        prevDrain?.cancel()
    }

    fun connect(preservePendingSwitch: Boolean = false) {
        if (!prefs.clientEnabled) {
            stoppedByUser = true
            return
        }
        stoppedByUser = false
        currentAttemptStartedMonoMs = monoMs()
        if (!phoneOnline && offlineSinceMs == 0L) offlineSinceMs = currentAttemptStartedMonoMs
        reconnectJob?.cancel()
        reconnectJob = null
        p2pResolveJob?.cancel()
        p2pResolveJob = null
        relayFastSyncJob?.cancel()
        relayFastSyncJob = null
        pendingPingProbes.clear()
        mqttWaitingSinceMonoMs = 0L
        lastMqttBeaconMonoMs = 0L
        mqttBrokerStepCount = 0
        if (!preservePendingSwitch) {
            managedSwitchJob?.cancel()
            managedSwitchJob = null
            clearPendingSwitch()
        } else {
            cancelActiveP2pProbe()
        }

        var mode = prefs.connectionMode
        var profileId = prefs.activeProfileId.ifBlank { mode }
        if (mode == "p2p" && !preservePendingSwitch && localTailscaleVpnActive == false) {
            val enabled = prefs.getTransportProfiles().filter { it.enabled && it.isValidForClient() }
            val fallback = FailoverScheduler.selectClientOfflineSweepProfile(
                enabledProfiles = enabled,
                currentProfileId = profileId,
                attemptStartedMs = 0L,
                nowMs = monoMs(),
                skippedTypes = setOf("p2p"),
                cooldownTypes = activeCooldownTypes()
            )
            if (fallback != null && fallback.type != "p2p") {
                log("Tailscale VPN down — skipping P2P -> ${fallback.displayTitle()}")
                prefs.applyProfile(fallback)
                mode = fallback.type
                profileId = fallback.id
            }
        }
        if (mode == "mqtt") {
            val secret = prefs.mqttToken
            val cfgKey = "$secret|${prefs.mqttBrokerUrl}"
            val targetKey = "mqtt|$cfgKey"
            val existing = mqttClient
            if (activeMode == "mqtt" && existing != null && mqttConfigKey == cfgKey && existing.isConnected) {
                activeProfileId = profileId
                activeTargetKey = targetKey
                if (!phoneOnline) sendSyncRequest(forceFull = false)
                return
            }
            var prevRot: WebSocket? = null
            var prevDrain: WebSocket? = null
            var prevRotateWaiter: CompletableDeferred<Boolean>? = null
            val prevWs = synchronized(wsLock) {
                val old = boundWs?.ws
                boundWs = null
                prevRot = rotatingCfWs
                rotatingCfWs = null
                prevDrain = drainingCfWs
                drainingCfWs = null
                prevRotateWaiter = cancelPendingCfRotateLocked()
                cfSocketBytes = 0L
                cfSocketOpenedMonoMs = 0L
                cfHandoffQueue.clear()
                lastCfWsReq = null
                lastCfRotateWsReq = null
                connected = false
                phoneOnline = false
                relayWelcomeReceived = false
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                old
            }
            prevRotateWaiter?.complete(false)
            prevWs?.cancel()
            prevRot?.cancel()
            prevDrain?.cancel()
            mqttClient = null
            mqttConfigKey = null
            existing?.disconnect()
            activeMode = "mqtt"
            activeProfileId = profileId
            if (secret.isBlank()) {
                log("Scan QR or set MQTT key in Settings")
                recordEarlyConnectFailure()
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                notifyEvent("connection")
                return
            }
            if (activeTargetKey != targetKey) {
                activeTargetKey = targetKey
                dynamicIceServers = emptyList()
            }
            mqttConfigKey = cfgKey
            lastPeerSeenMonoMs = 0L
            lastPeerPingSentMonoMs = 0L
            var clientRef: MqttE2eClient? = null
            val c = MqttE2eClient(
                role = "client",
                secret = secret,
                customBrokerUrl = prefs.mqttBrokerUrl,
                initialBrokerIdx = prefs.lastWorkingMqttBrokerIdx,
                onBrokerConfirmed = { idx -> prefs.lastWorkingMqttBrokerIdx = idx },
                onMessage = { type, payload ->
                    if (clientRef == null || mqttClient !== clientRef) return@MqttE2eClient
                    lastPeerSeenMonoMs = monoMs()
                    if (!phoneOnline) applyPhoneOnline(true)
                    runCatching { handleMessage(type, payload) }
                        .onFailure { err -> log("MQTT message error ($type): ${err.message ?: err.javaClass.simpleName}") }
                },
                onStateChange = { isOk, detail ->
                    if (clientRef == null || mqttClient !== clientRef) return@MqttE2eClient
                    connected = isOk
                    log(detail)
                    if (isOk) {
                        reconnectAttempts = 0
                        earlyConnectFails = 0
                        lastEarlyConnectFailMonoMs = 0L
                        if (!phoneOnline && offlineSinceMs == 0L) offlineSinceMs = monoMs()
                        updateServiceNotif(currentServiceStatusText())
                        sendSyncRequest(forceFull = false)
                        scheduleFastRelaySyncRetries()
                        notifyEvent("connection")
                    } else {
                        phoneOnline = false
                        lastPeerPingSentMonoMs = 0L
                        mqttWaitingSinceMonoMs = 0L
                        lastMqttBeaconMonoMs = 0L
                        if (stoppedByUser || !prefs.clientEnabled) return@MqttE2eClient
                        recordChannelDrop("mqtt")
                        if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                        updateServiceNotif(currentServiceStatusText())
                        notifyEvent("connection")
                        scheduleReconnect()
                    }
                },
                onLog = { log(it) }
            )
            clientRef = c
            mqttClient = c
            c.connect()
            return
        }

        var prevRot: WebSocket? = null
        var prevDrain: WebSocket? = null
        var prevRotateWaiter: CompletableDeferred<Boolean>? = null
        val prevWs = synchronized(wsLock) {
            val old = boundWs?.ws
            boundWs = null
            prevRot = rotatingCfWs
            rotatingCfWs = null
            prevDrain = drainingCfWs
            drainingCfWs = null
            prevRotateWaiter = cancelPendingCfRotateLocked()
            cfSocketBytes = 0L
            cfSocketOpenedMonoMs = 0L
            cfHandoffQueue.clear()
            lastCfWsReq = null
            lastCfRotateWsReq = null
            connected = false
            phoneOnline = false
            relayWelcomeReceived = false
            if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
            old
        }
        prevRotateWaiter?.complete(false)
        prevWs?.cancel()
        prevRot?.cancel()
        prevDrain?.cancel()
        val prevMqtt = mqttClient
        mqttClient = null
        mqttConfigKey = null
        prevMqtt?.disconnect()

        activeMode = mode
        activeProfileId = profileId

        val addr = prefs.activeAddr()
        val token = prefs.activeToken()
        val isRelayE2e = isRelayE2eMode(mode)
        if (addr.isBlank() || token.isBlank() || (isRelayE2e && relayE2eSecret(mode).isBlank())) {
            log("Configure connection in Settings")
            recordEarlyConnectFailure()
            if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
            notifyEvent("connection")
            return
        }
        val targetKey = "$mode|$addr"
        if (activeTargetKey != targetKey) {
            activeTargetKey = targetKey
            dynamicIceServers = emptyList()
        }
        if (mode == "p2p") {
            if (pendingSwitchTargetProfile?.type == "p2p" || isSwitchInProgress()) {
                wakeClientTailscaleIfInstalled()
            }
            val parsed = SharedHelpers.normalizeP2pHostPort(addr)
            if (parsed == null) {
                log("Invalid P2P server address ($addr)")
                recordEarlyConnectFailure()
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                notifyEvent("connection")
                return
            }
            val rawHost = parsed.first.trim('[', ']')
            val p2pPort = parsed.second
            if (SharedHelpers.isTailscaleOrLoopback(rawHost)) {
                openBoundWebSocket(mode, addr, "ws://${parsed.first}:$p2pPort/", token, profileId)
                return
            }
            if (isNumericIpLiteral(rawHost)) {
                log("Refused non-Tailscale P2P host ($rawHost) — only 100.64.0.0/10 or loopback allowed")
                recordEarlyConnectFailure()
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                notifyEvent("connection")
                return
            }
            p2pResolveJob = scope.launch {
                val resolvedIp = runCatching { InetAddress.getByName(rawHost).hostAddress }.getOrNull()
                if (stoppedByUser || !prefs.clientEnabled || activeMode != "p2p" || activeProfileId != profileId) return@launch
                if (resolvedIp == null || !SharedHelpers.isTailscaleOrLoopback(resolvedIp)) {
                    log("Refused P2P host $rawHost (resolved=${resolvedIp ?: "unresolved"}) — only Tailscale 100.64.0.0/10 or loopback allowed")
                    recordEarlyConnectFailure()
                    if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                    notifyEvent("connection")
                    return@launch
                }
                val pinnedHost = if (':' in resolvedIp) "[$resolvedIp]" else resolvedIp
                openBoundWebSocket(mode, addr, "ws://$pinnedHost:$p2pPort/", token, profileId)
            }
            return
        }
        val url = ClientLogic.buildWsUrl(mode, addr)
        openBoundWebSocket(mode, addr, url, token, profileId)
    }

    private fun handleRelayControl(type: String, p: JSONObject) {
        when (type) {
            "relay.welcome" -> {
                if (relayWelcomeReceived) return
                relayWelcomeReceived = true
                p.optJSONArray("ice_servers")?.let { arr ->
                    parseIceServers(arr)
                    if (callSnapshot.state != "idle") webRtc.updateIceServers(effectiveIceServers())
                }
                val online = p.optBoolean("phone_online", false)
                if (!online) applyPhoneOnline(false) else if (!phoneOnline) sendSyncRequest(forceFull = false)
                notifyEvent("connection")
            }
            "relay.presence" -> {
                val online = p.optBoolean("online", false)
                if (!online) applyPhoneOnline(false) else if (!phoneOnline) sendSyncRequest(forceFull = false)
                notifyEvent("connection")
            }
            "relay.ice" -> p.optJSONArray("ice_servers")?.let { arr ->
                parseIceServers(arr)
                if (callSnapshot.state != "idle") webRtc.updateIceServers(effectiveIceServers())
            }
        }
    }

    private fun handleMessage(type: String, p: JSONObject) {
        lastPeerSeenMonoMs = monoMs()
        when (type) {
            "ping" -> {
                val pid = p.optString("probe_id").trim()
                val pong = JSONObject()
                if (pid.isNotEmpty()) pong.put("probe_id", pid)
                send("pong", pong)
                return
            }
            "pong" -> {
                val probeId = p.optString("probe_id").trim()
                if (probeId.isNotEmpty()) {
                    pendingPingProbes.remove(probeId)?.let { (mode, startedAt) ->
                        val rtt = (monoMs() - startedAt).coerceAtLeast(1L)
                        recordChannelProbe(mode, ChannelProbeResult(ok = true, rttMs = rtt, detail = "e2e_ping"))
                    }
                }
                return
            }
            "diag.sms_status" -> {
                diagSmsTimeoutJob?.cancel()
                diagSmsTimeoutJob = null
                lastDiagSmsStatusRef.set(p)
                notifyEvent("diag_sms")
                return
            }
            "ota.manifest_resp" -> {
                val reqId = p.optString("request_id")
                otaManifestWaiters.remove(reqId)?.let { (latch, ref) ->
                    val ok = p.optBoolean("ok", true)
                    ref.set(if (ok) p.optString("manifest").takeIf { it.isNotBlank() } else null)
                    latch.countDown()
                }
                return
            }
            "ota.rtc_answer", "ota.rtc_ice", "ota.chunk_ack", "ota.result" -> {
                val sid = p.optString("session_id")
                if (sid.isNotBlank()) otaSignalListeners[sid]?.invoke(type, p)
                return
            }
            "server.logs_resp" -> {
                lastServerLogsTextRef.set(p.optString("logs").ifBlank { p.optString("text", "") })
                notifyEvent("server_logs")
                return
            }
            "audio.compat_state", "charge.compat_state" -> {
                compat.handleServerMessage(type, p)
                return
            }
            "phone.welcome" -> {
                if (p.has("relay_ota_v")) serverRelayOtaVersion = p.optInt("relay_ota_v", 0)
                p.optJSONObject("settings")?.let { s ->
                    prefs.routingMode = s.optString("routing_mode", prefs.routingMode)
                    if (s.has("charge_limit_enabled")) prefs.serverChargeLimitEnabled = s.optBoolean("charge_limit_enabled", prefs.serverChargeLimitEnabled)
                    if (s.has("oem_killer_disabled")) prefs.serverOemKillerDisabled = s.optBoolean("oem_killer_disabled", prefs.serverOemKillerDisabled)
                }
                prefs.mergeRemoteBackupProfiles(
                    profilesArr = p.optJSONArray("profiles"),
                    mqttBackupKey = p.optString("mqtt_backup_key")
                )
                p.optJSONArray("turn_profiles")?.let { turnArr ->
                    if (prefs.getTurnProfiles().isEmpty()) {
                        val decoded = TurnProfile.decodeList(turnArr.toString())
                        if (decoded.isNotEmpty()) prefs.saveTurnProfiles(decoded)
                    }
                }
                probeAllChannelsAsync(force = false)
                p.optJSONArray("ice_servers")?.let { arr ->
                    parseIceServers(arr)
                    if (callSnapshot.state != "idle") webRtc.updateIceServers(effectiveIceServers())
                }
                applyPhoneOnline(p.optBoolean("phone_online", true))
                reconcileServerActiveCall(p)
                notifyEvent("connection")
                notifyEvent("telemetry")
            }
            "transport.switch_preparing" -> {
                val targetId = p.optString("profile_id").trim()
                val reason = p.optString("reason").trim()
                val pendingTarget = pendingSwitchTargetProfile
                if (pendingTarget != null && pendingTarget.id == targetId && !pendingSwitchAcked) {
                    val stayLabel = pendingSwitchRollbackProfile?.displayTitle() ?: TransportProfile.shortTitle(activeMode)
                    log("Server preparing ${pendingTarget.displayTitle()} ($reason)...")
                    managedSwitchJob?.cancel()
                    managedSwitchJob = scope.launch {
                        delay(15_000L)
                        if (!pendingSwitchAcked && pendingSwitchTargetProfile?.id == targetId) {
                            log("Server did not finish preparing ${pendingTarget.displayTitle()} within 15s — staying on $stayLabel")
                            handleSwitchFailure(
                                failedTarget = pendingTarget,
                                rollback = pendingSwitchRollbackProfile,
                                finalNotice = getString(R.string.toast_switch_ack_timeout, stayLabel),
                                reconnectRollback = false
                            )
                        }
                    }
                }
            }
            "transport.switch_rejected" -> {
                val targetId = p.optString("profile_id").trim()
                val reason = p.optString("reason").trim()
                val pendingTarget = pendingSwitchTargetProfile
                if (pendingTarget == null || pendingTarget.id == targetId) {
                    val stayLabel = pendingSwitchRollbackProfile?.displayTitle() ?: TransportProfile.shortTitle(activeMode)
                    val targetLabel = pendingTarget?.displayTitle() ?: TransportProfile.shortTitle(targetId)
                    log("Server rejected switch to $targetLabel ($reason) — staying on $stayLabel")
                    val msg = if (reason == "no_tailscale_ip") {
                        getString(R.string.toast_switch_rejected_no_tailscale, stayLabel)
                    } else {
                        getString(R.string.toast_switch_rejected_generic, targetLabel, stayLabel)
                    }
                    handleSwitchFailure(
                        failedTarget = pendingTarget,
                        rollback = pendingSwitchRollbackProfile,
                        finalNotice = msg,
                        reconnectRollback = false
                    )
                }
            }
            "transport.switch_failed" -> {
                val targetKey = p.optString("target").trim()
                    .ifBlank { p.optString("profile_id").trim() }
                val reason = p.optString("reason").trim()
                val pendingTarget = pendingSwitchTargetProfile
                val matchesPending = pendingTarget != null &&
                    (targetKey.isEmpty() || pendingTarget.id == targetKey || pendingTarget.type == targetKey)
                if (pendingTarget == null || matchesPending) {
                    val stayLabel = pendingSwitchRollbackProfile?.displayTitle() ?: TransportProfile.shortTitle(activeMode)
                    val targetProfile = pendingTarget
                        ?: prefs.getTransportProfiles().firstOrNull { it.id == targetKey || it.type == targetKey }
                    val targetType = targetProfile?.type
                        ?: targetKey.takeIf { it in TransportProfile.VALID_TYPES }.orEmpty()
                    val targetLabel = targetProfile?.displayTitle()
                        ?: if (targetKey.isNotBlank()) TransportProfile.shortTitle(targetKey) else activeMode.uppercase()
                    if (targetType.isNotEmpty() && targetType != activeMode) {
                        putChannelCooldown(targetType, "switch_failed:${reason.ifBlank { "error" }}")
                        val rLower = reason.lowercase()
                        if (targetType in setOf("cf", "vps") && ("401" in rLower || "403" in rLower || "unauthorized" in rLower)) {
                            serverChannelHealth[targetType] = false
                            recordChannelProbe(
                                targetType,
                                ChannelProbeResult(ok = false, rttMs = -1L, detail = "auth_401", authOk = false, serverListening = false)
                            )
                        }
                    }
                    log("Server failed switch to $targetLabel (${reason.ifBlank { "error" }}) — staying on $stayLabel")
                    handleSwitchFailure(
                        failedTarget = targetProfile,
                        rollback = pendingSwitchRollbackProfile,
                        finalNotice = getString(R.string.toast_switch_rejected_generic, targetLabel, stayLabel),
                        reconnectRollback = false
                    )
                }
            }
            "transport.p2p_probe_ready" -> {
                val targetId = p.optString("profile_id").trim()
                val serverAddr = p.optString("addr").trim()
                val round = p.optInt("round", 1)
                val pendingTarget = pendingSwitchTargetProfile
                val baseTarget = pendingTarget?.takeIf { targetId.isBlank() || it.id == targetId }
                    ?: prefs.getTransportProfiles().firstOrNull { it.id == targetId || it.type == "p2p" }
                    ?: return
                val effectiveAddr = serverAddr.ifBlank { baseTarget.addr }.ifBlank { prefs.redmiAddr }
                val effectivePort = p.optInt("p2p_port", baseTarget.p2pPort).coerceIn(1024, 65534)
                val effectiveTarget = baseTarget.copy(addr = effectiveAddr, p2pPort = effectivePort)
                if (pendingTarget != null && pendingTarget.id == effectiveTarget.id) {
                    pendingSwitchTargetProfile = effectiveTarget
                    pendingSwitchAcked = true
                }
                startMakeBeforeBreakP2pProbe(effectiveTarget, round)
            }
            "transport.switching" -> {
                val targetId = p.optString("profile_id").trim()
                val pendingTarget = pendingSwitchTargetProfile
                val target = pendingTarget?.takeIf { it.id == targetId }
                    ?: prefs.getTransportProfiles().firstOrNull { it.id == targetId }
                    ?: return
                if (pendingTarget != null && pendingTarget.id == target.id) {
                    if (pendingSwitchAcked) return
                    pendingSwitchAcked = true
                }
                val serverReady = p.optBoolean("ready", false)
                val handoffDelayMs = when {
                    target.type == "p2p" -> {
                        wakeClientTailscaleIfInstalled()
                        if (serverReady) 80L else 150L
                    }
                    serverReady -> 80L
                    else -> 650L
                }
                log("Server ready on ${target.displayTitle()} (ready=$serverReady), switching in ${handoffDelayMs}ms...")
                managedSwitchJob?.cancel()
                managedSwitchJob = scope.launch {
                    delay(handoffDelayMs)
                    if (stoppedByUser || !prefs.clientEnabled) return@launch
                    val curPending = pendingSwitchTargetProfile
                    if (curPending != null && curPending.id != target.id) return@launch
                    prefs.applyProfile(target)
                    connect(preservePendingSwitch = true)
                    delay(18_000L)
                    val rb = pendingSwitchRollbackProfile
                    val tgt = pendingSwitchTargetProfile
                    if (rb != null && tgt?.id == target.id && !(phoneOnline && activeProfileId == target.id)) {
                        log("Switch to ${target.displayTitle()} failed — rolling back to ${rb.displayTitle()}")
                        handleSwitchFailure(
                            failedTarget = target,
                            rollback = rb,
                            finalNotice = getString(R.string.toast_switch_rollback, target.displayTitle(), rb.displayTitle()),
                            reconnectRollback = true
                        )
                    }
                }
            }
            "profiles.synced" -> {
                log("Server profiles updated (${p.optInt("count", 0)})")
                notifyEvent("profiles")
            }
            "profile.provisioned" -> {
                val pType = p.optString("type").trim().lowercase()
                val ok = p.optBoolean("ok", false)
                val detail = p.optString("detail").trim()
                log("Provision $pType: ok=$ok ($detail)")
                if (ok) {
                    val existing = prefs.getTransportProfiles()
                    val prev = existing.firstOrNull { it.type == pType }
                    val nextPrio = prev?.priority ?: existing.size
                    val e2eKey = p.optString("e2e_key").trim()
                    when (pType) {
                        "cf" -> {
                            val url = p.optString("addr").trim().trimEnd('/')
                            val cTok = p.optString("client_token").trim()
                            val cfTurnUrl = if (p.has("turn_url")) p.optString("turn_url").trim() else prev?.turnUrl.orEmpty()
                            val cfTurnUser = if (p.has("turn_user")) p.optString("turn_user").trim() else prev?.turnUser.orEmpty()
                            val cfTurnPass = if (p.has("turn_pass")) p.optString("turn_pass").trim() else prev?.turnPass.orEmpty()
                            if (url.isNotBlank() && cTok.isNotBlank() && e2eKey.isNotBlank()) {
                                prefs.cfWorkerUrl = url
                                prefs.cfClientToken = cTok
                                prefs.cfE2eKey = e2eKey
                                prefs.upsertProfile(
                                    TransportProfile(
                                        id = prev?.id ?: "cf",
                                        type = "cf",
                                        label = prev?.label.orEmpty(),
                                        enabled = prev?.enabled ?: true,
                                        priority = nextPrio,
                                        addr = url,
                                        relayClientToken = cTok,
                                        e2eKey = e2eKey,
                                        turnUrl = cfTurnUrl,
                                        turnUser = cfTurnUser,
                                        turnPass = cfTurnPass,
                                        turnOrder = prev?.turnOrder ?: emptyList(),
                                        disabledTurnIds = prev?.disabledTurnIds ?: emptySet(),
                                        autoTurnPriority = prev?.autoTurnPriority ?: true
                                    )
                                )
                            }
                        }
                        "vps" -> {
                            val url = p.optString("addr").trim().trimEnd('/')
                            val cTok = p.optString("client_token").trim()
                            if (url.isNotBlank() && cTok.isNotBlank() && e2eKey.isNotBlank()) {
                                prefs.vpsUrl = url
                                prefs.vpsToken = cTok
                                prefs.vpsE2eKey = e2eKey
                                prefs.upsertProfile(
                                    TransportProfile(
                                        id = prev?.id ?: "vps",
                                        type = "vps",
                                        label = prev?.label.orEmpty(),
                                        enabled = prev?.enabled ?: true,
                                        priority = nextPrio,
                                        addr = url,
                                        relayClientToken = cTok,
                                        e2eKey = e2eKey,
                                        turnOrder = prev?.turnOrder ?: emptyList(),
                                        disabledTurnIds = prev?.disabledTurnIds ?: emptySet(),
                                        autoTurnPriority = prev?.autoTurnPriority ?: true
                                    )
                                )
                            }
                        }
                        "mqtt" -> {
                            val broker = p.optString("mqtt_broker").trim()
                            val turnUrl = p.optString("turn_url").trim()
                            val turnUser = p.optString("turn_user").trim()
                            val turnPass = p.optString("turn_pass").trim()
                            if (e2eKey.isNotBlank()) prefs.mqttToken = e2eKey
                            prefs.mqttBrokerUrl = broker
                            prefs.turnUrl = turnUrl
                            prefs.turnUser = turnUser
                            prefs.turnPass = turnPass
                            prefs.upsertProfile(
                                TransportProfile(
                                    id = prev?.id ?: "mqtt",
                                    type = "mqtt",
                                    label = prev?.label.orEmpty(),
                                    enabled = prev?.enabled ?: true,
                                    priority = nextPrio,
                                    e2eKey = prefs.mqttToken,
                                    mqttBrokerUrl = broker,
                                    turnUrl = turnUrl,
                                    turnUser = turnUser,
                                    turnPass = turnPass,
                                    turnOrder = prev?.turnOrder ?: emptyList(),
                                    disabledTurnIds = prev?.disabledTurnIds ?: emptySet(),
                                    autoTurnPriority = prev?.autoTurnPriority ?: true
                                )
                            )
                            probeAllChannelsAsync(force = true)
                        }
                        "p2p" -> {
                            val addr = p.optString("addr").trim()
                            val port = p.optInt("p2p_port", 8765).coerceIn(1024, 65534)
                            if (addr.isNotBlank() && e2eKey.isNotBlank()) {
                                prefs.redmiAddr = addr
                                prefs.token = e2eKey
                                prefs.upsertProfile(
                                    TransportProfile(
                                        id = prev?.id ?: "p2p",
                                        type = "p2p",
                                        label = prev?.label.orEmpty(),
                                        enabled = prev?.enabled ?: true,
                                        priority = nextPrio,
                                        addr = addr,
                                        p2pPort = port,
                                        e2eKey = e2eKey,
                                        turnOrder = prev?.turnOrder ?: emptyList(),
                                        disabledTurnIds = prev?.disabledTurnIds ?: emptySet(),
                                        autoTurnPriority = prev?.autoTurnPriority ?: true
                                    )
                                )
                            }
                        }
                    }
                }
                lastProvisionResultRef.set(p)
                notifyEvent("profile_provisioned")
                notifyEvent("profiles")
            }
            "server.action_result" -> {
                val act = p.optString("action")
                val ok = p.optBoolean("ok", false)
                val detail = p.optString("detail").trim()
                log("Server action $act: ok=$ok${if (detail.isNotBlank()) " ($detail)" else ""}")
                when (act) {
                    "restart_tailscale" -> {
                        pendingActionType = ""
                        lastServerActionNotice = if (ok) {
                            getString(R.string.toast_tailscale_restarted_ok, if (detail.isNotBlank()) " ($detail)" else "")
                        } else {
                            getString(R.string.toast_tailscale_restart_err, detail.ifBlank { "error" })
                        }
                        notifyEvent("server_action")
                    }
                    "restart_service" -> {
                        if (!ok) {
                            pendingActionType = ""
                            lastServerActionNotice = getString(R.string.toast_reboot_server_err, detail.ifBlank { "error" })
                            notifyEvent("server_action")
                        }
                    }
                    "charge_limit" -> {
                        chargeLimitTimeoutJob?.cancel()
                        chargeLimitTimeoutJob = null
                        pendingChargeLimitAction = false
                        val enabled = p.optBoolean("enabled", prefs.serverChargeLimitEnabled)
                        val state = p.optString("state").trim()
                        prefs.serverChargeLimitEnabled = enabled
                        lastServerActionNotice = when {
                            ok && enabled && state == "discharge" -> getString(R.string.toast_charge_limit_on_discharge)
                            ok && enabled && state == "idle" -> getString(R.string.toast_charge_limit_on_idle)
                            ok && enabled -> getString(R.string.toast_charge_limit_on_armed)
                            ok && !enabled -> getString(R.string.toast_charge_limit_off)
                            else -> getString(R.string.toast_charge_limit_err, detail.ifBlank { state.ifBlank { "error" } })
                        }
                        notifyEvent("telemetry")
                        notifyEvent("server_action")
                    }
                    "oem_killer" -> {
                        oemKillerTimeoutJob?.cancel()
                        oemKillerTimeoutJob = null
                        pendingOemKillerAction = false
                        val enabled = p.optBoolean("enabled", prefs.serverOemKillerDisabled)
                        val name = p.optString("name").trim().ifBlank { "MIUI PowerKeeper" }
                        prefs.serverOemKillerDisabled = enabled
                        lastServerActionNotice = when {
                            ok && enabled -> getString(R.string.toast_oem_killer_disabled_ok, name)
                            ok && !enabled -> getString(R.string.toast_oem_killer_enabled_ok, name)
                            else -> getString(R.string.toast_oem_killer_err, name, detail.ifBlank { "error" })
                        }
                        notifyEvent("telemetry")
                        notifyEvent("server_action")
                    }
                }
            }
            "shell.chunk" -> {
                val execId = p.optString("exec_id")
                val data = p.optString("data")
                if (execId.isNotBlank()) notifyShell(execId, data, isExit = false)
            }
            "shell.exit" -> {
                val execId = p.optString("exec_id")
                if (execId.isNotBlank()) {
                    notifyShell(
                        execId = execId,
                        chunk = "",
                        isExit = true,
                        exitCode = p.optInt("exit_code", -1),
                        timedOut = p.optBoolean("timed_out", false),
                        truncated = p.optBoolean("truncated", false)
                    )
                }
            }
            "webrtc.ready" -> {
                val cid = p.optString("call_id")
                if (cid.isNotBlank()) onPreConnectReady(cid)
            }
            "phone.status" -> {
                applyPhoneOnline(p.optBoolean("online", false))
                notifyEvent("connection")
            }
            "phone.telemetry" -> {
                lastTelemetry = p
                if (p.has("relay_ota_v")) serverRelayOtaVersion = p.optInt("relay_ota_v", serverRelayOtaVersion)
                p.optJSONObject("server_channel_health")?.let { h ->
                    val keys = h.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val reachable = h.optBoolean(k, true)
                        val prev = serverChannelHealth.put(k, reachable)
                        if (!reachable && prev != false) {
                            log("Server reports $k unreachable from server network")
                        }
                    }
                }
                prefs.updateFromTelemetry(p)
                val devModel = p.optString("device_model").trim()
                if (devModel.isNotEmpty()) {
                    if (prefs.serverDeviceModel != devModel) prefs.serverDeviceModel = devModel
                    if (ClientProfileManager.onServerDeviceModelObserved(this, devModel) != null) {
                        notifyEvent("profile")
                    }
                }
                prefs.routingMode = p.optString("routing_mode", prefs.routingMode)
                if (p.has("charge_limit_enabled")) prefs.serverChargeLimitEnabled = p.optBoolean("charge_limit_enabled", prefs.serverChargeLimitEnabled)
                if (p.has("oem_killer_disabled")) prefs.serverOemKillerDisabled = p.optBoolean("oem_killer_disabled", prefs.serverOemKillerDisabled)
                if (!phoneOnline) applyPhoneOnline(true) else updateOnlineNotification()
                reconcileServerActiveCall(p)
                checkPendingServerActionOnTelemetry(p)
                if (serverUpdatingUntilMs > 0L) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs >= serverUpdatingUntilMs) {
                        finishServerOtaTimeout()
                    } else {
                        val msg = evaluateOtaTelemetry(
                            updatingUntilMs = serverUpdatingUntilMs,
                            restartObserved = serverRestartObserved,
                            prevOtaStatus = prevOtaStatusBeforeUpdate,
                            nowMs = nowMs,
                            appVersion = p.optString("app_version"),
                            otaStatus = p.optString("last_ota_status"),
                            installedFmt = { ver -> getString(R.string.ota_installed_fmt, ver) },
                            failedFmt = { ver, ota -> getString(R.string.ota_failed_fmt, ver, ota) },
                            prevServerVersion = prevServerVersionBeforeUpdate,
                            otaSeq = p.optLong("last_ota_seq", 0L),
                            prevOtaSeq = prevOtaSeqBeforeUpdate
                        )
                        if (msg != null) {
                            otaTimeoutJob?.cancel()
                            otaTimeoutJob = null
                            serverUpdatingUntilMs = 0L
                            serverRestartObserved = false
                            lastOtaNotice = msg
                            AppUpdater.updateOtaUiState(
                                active = false,
                                percent = null,
                                status = msg,
                                target = OtaTarget.NONE,
                                toast = msg,
                                autoHideAfterMs = AppUpdater.STATUS_AUTO_HIDE_MS
                            )
                            AppUpdater.showUpdateNotification(
                                this,
                                getString(R.string.upd_notif_server),
                                msg,
                                progress = null,
                                ongoing = false
                            )
                            log(msg)
                            notifyEvent("ota_done")
                            triggerOtaReturnIfNeeded(delayMs = 1_500L)
                        }
                    }
                }
                checkHealthAlerts(p)
                notifyEvent("telemetry")
            }
            "settings.updated" -> {
                prefs.routingMode = p.optString("routing_mode", prefs.routingMode)
                if (p.has("charge_limit_enabled")) prefs.serverChargeLimitEnabled = p.optBoolean("charge_limit_enabled", prefs.serverChargeLimitEnabled)
                if (p.has("oem_killer_disabled")) prefs.serverOemKillerDisabled = p.optBoolean("oem_killer_disabled", prefs.serverOemKillerDisabled)
                notifyEvent("telemetry")
            }
            "call.incoming" -> {
                val incId = p.optString("call_id")
                if (incId.isBlank() || synchronized(recentEndedCallIds) { incId in recentEndedCallIds }) return
                val preCur = callSnapshot
                if (preCur.callId == incId && preCur.state != "idle") return
                val incSlot = p.optInt("sim_slot", 0)
                val incNumber = p.optString("remote_number")
                val incContact = db.lookupContactName(incNumber)
                    ?: ClientLogic.optCleanString(p, "contact_name")
                    ?: ""
                val incTs = System.currentTimeMillis()
                val initialCur = callSnapshot
                if (!incId.startsWith("diag:") && initialCur.callId?.startsWith("diag:") == true && initialCur.state != "idle") {
                    val diagId = initialCur.callId
                    log("Preempting diagnostic call ($diagId) for real incoming call ($incId)")
                    send("diag.call_end", JSONObject().put("call_id", diagId))
                    rememberEndedCall(diagId)
                    cleanupCall()
                }
                val cur = callSnapshot
                // Guard active call from being clobbered by call-waiting on the other SIM
                if (ClientLogic.shouldIgnoreReplaceActiveCall(cur.callId, cur.state) && incId != cur.callId) {
                    db.upsertCall(JSONObject().apply {
                        put("call_id", incId)
                        put("direction", "incoming")
                        put("sim_slot", incSlot)
                        put("remote_number", incNumber)
                        if (incContact.isNotBlank()) put("contact_name", incContact)
                        put("status", "missed")
                        put("started_at", incTs)
                    })
                    ClientNotifications.showMissedCall(this, prefs, incSlot, incNumber, incContact)
                    notifyEvent("calls")
                    return
                }
                webrtcInitiatedByThisClient = false
                val snap = updateCallState {
                    CallSnapshot(
                        callId = incId,
                        simSlot = incSlot,
                        number = incNumber,
                        contact = incContact,
                        direction = "incoming",
                        state = "ringing",
                        startedAtMs = incTs,
                        redmiMicMuted = p.optBoolean("phone_mic_muted", true)
                    )
                }
                if (!incId.startsWith("diag:")) {
                    db.upsertCall(JSONObject().apply {
                        put("call_id", snap.callId)
                        put("direction", "incoming")
                        put("sim_slot", snap.simSlot)
                        put("remote_number", snap.number)
                        if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
                        put("status", "ringing")
                        put("started_at", incTs)
                    })
                }
                startRinging()
                maybeRequestRelayIceRefresh()
                openCallScreen(incoming = true)
                notifyEvent("call")
            }
            "call.state" -> {
                val cid = p.optString("call_id")
                val st = p.optString("state")
                val isTerminal = st in listOf("ended", "missed", "rejected", "failed")
                val endedSnapshot = synchronized(recentEndedCallIds) { recentEndedCallIds.toSet() }
                val cur = callSnapshot
                if (ClientLogic.shouldIgnoreStaleCallState(cid, isTerminal, cur.callId, endedSnapshot)) {
                    if (isTerminal) rememberEndedCall(cid)
                    return
                }
                if (cur.callId == null || cid == cur.callId) {
                    val wasIdle = cur.callId == null
                    val hasMicFlag = p.has("phone_mic_muted")
                    val micFlagVal = p.optBoolean("phone_mic_muted", cur.redmiMicMuted)
                    if (isTerminal) {
                        val snap = if (hasMicFlag) updateCallState { it.copy(redmiMicMuted = micFlagVal) } else cur
                        val finalCid = snap.callId ?: return
                        rememberEndedCall(finalCid)
                        val isUnansweredIncoming = ClientLogic.isUnansweredIncoming(
                            snap.direction, snap.connectedAtMs, st, finalCid, lastRejectedCallId
                        )
                        val savedStatus = if (isUnansweredIncoming) "missed" else st
                        val dur = if (snap.connectedAtMs > 0L) ((System.currentTimeMillis() - snap.connectedAtMs) / 1000L).toInt() else 0
                        val started = if (snap.startedAtMs > 0L) snap.startedAtMs else (System.currentTimeMillis() - dur * 1000L)
                        if (!finalCid.startsWith("diag:")) {
                            db.upsertCall(JSONObject().apply {
                                put("call_id", finalCid)
                                put("direction", snap.direction)
                                put("sim_slot", snap.simSlot)
                                put("remote_number", snap.number)
                                if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
                                put("status", savedStatus)
                                put("started_at", started)
                                put("duration_sec", dur)
                            })
                            if (isUnansweredIncoming) {
                                ClientNotifications.showMissedCall(this, prefs, snap.simSlot, snap.number, snap.contact)
                            }
                        }
                        cleanupCall()
                    } else {
                        val lookupName = if (wasIdle) db.lookupContactName(p.optString("remote_number")) ?: "" else ""
                        val snap = updateCallState { prev ->
                            val seeded = if (prev.callId == null) {
                                prev.copy(
                                    callId = cid,
                                    simSlot = p.optInt("sim_slot", prev.simSlot),
                                    number = p.optString("remote_number"),
                                    contact = lookupName,
                                    direction = if (st == "ringing") "incoming" else "outgoing",
                                    startedAtMs = System.currentTimeMillis()
                                )
                            } else prev
                            val withMic = if (hasMicFlag) seeded.copy(redmiMicMuted = micFlagVal) else seeded
                            when (st) {
                                "holding" -> withMic.copy(state = st).withHold(true)
                                "active" -> withMic.copy(
                                    state = st,
                                    connectedAtMs = if (withMic.connectedAtMs == 0L) System.currentTimeMillis() else withMic.connectedAtMs
                                ).withHold(false)
                                else -> withMic.copy(state = st)
                            }
                        }
                        var notifAlreadyUpdated = false
                        if (st == "dialing" || st == "active") {
                            preConnectJob?.cancel()
                            preConnectJob = null
                        }
                        if (wasIdle && st == "ringing") {
                            webrtcInitiatedByThisClient = false
                            if (!cid.startsWith("diag:")) {
                                db.upsertCall(JSONObject().apply {
                                    put("call_id", snap.callId)
                                    put("direction", "incoming")
                                    put("sim_slot", snap.simSlot)
                                    put("remote_number", snap.number)
                                    if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
                                    put("status", "ringing")
                                    put("started_at", snap.startedAtMs)
                                })
                            }
                            startRinging()
                            maybeRequestRelayIceRefresh()
                            openCallScreen(incoming = true)
                            notifAlreadyUpdated = true
                        } else if (st == "active") {
                            stopRinging()
                            ClientNotifications.cancelCall(this)
                            ClientNotifications.cancelMissedCall(this, snap.number)
                            if (webrtcInitiatedByThisClient) {
                                notifAlreadyUpdated = startWebRtcOnce(snap.callId ?: cid)
                            }
                        }
                        if (!notifAlreadyUpdated) updateServiceNotif("")
                    }
                    notifyEvent("call")
                }
            }
            "bridge.log" -> log("[Server] ${p.optString("msg")}")
            "webrtc.answer" -> {
                val cid = p.optString("call_id")
                if (cid.isNotBlank() && cid != activeCallId) return
                val respSeq = p.optLong("offer_seq", 0L)
                if (respSeq > 0L && activeOfferSeq > 0L && respSeq != activeOfferSeq) return
                answerReceivedForCallId = cid.ifBlank { activeCallId }
                log("WebRTC answer received ($cid)")
                webRtc.handleAnswer(p.optString("sdp"))
            }
            "webrtc.ice" -> {
                val cid = p.optString("call_id")
                if (cid.isNotBlank() && cid != activeCallId) return
                webRtc.addIceCandidate(
                    p.optString("candidate"),
                    p.optString("sdp_mid").ifBlank { null },
                    p.optInt("sdp_m_line_index", 0)
                )
            }
            "sms.incoming" -> {
                val slot = p.optInt("sim_slot", 0)
                val addr = p.optString("address")
                val body = p.optString("body")
                val rawExtId = p.optString("external_id").trim()
                val extId = rawExtId.ifBlank { UUID.randomUUID().toString() }
                val ts = p.optLong("ts", System.currentTimeMillis())
                val item = JSONObject().apply {
                    put("external_id", extId)
                    put("direction", "incoming")
                    put("sim_slot", slot)
                    put("address", addr)
                    put("body", body)
                    put("status", "received")
                    put("ts", ts)
                }
                val isViewing = ClientNotifications.isActiveSmsThread(slot, addr)
                val inserted = db.upsertSms(item, isRead = if (isViewing) 1 else 0)
                if (rawExtId.isNotBlank()) {
                    send("sms.ack", JSONObject().put("external_id", rawExtId))
                }
                if (isViewing) {
                    markSmsRead(listOfNotNull(rawExtId.takeIf { it.startsWith("android:") }), slot, addr, ts)
                } else if (inserted) {
                    ClientNotifications.showSms(this, prefs, db, slot, addr, body)
                }
                notifyEvent("sms")
            }
            "sms.status" -> {
                db.updateSmsStatus(p.optString("external_id"), p.optString("status"))
                notifyEvent("sms")
            }
            "ussd.result" -> {
                val rid = p.optString("request_id")
                val st = p.optString("status")
                val resp = p.optString("response")
                pendingUssdTimeouts.remove(rid)?.cancel()
                val meta = pendingUssdMeta.remove(rid)
                if (rid.isNotBlank()) {
                    scope.launch {
                        upsertUssdRow(rid, meta?.first ?: 0, meta?.second ?: "", st.ifBlank { "done" }, resp, System.currentTimeMillis())
                    }
                }
                pendingUssdResults.add(JSONObject().apply {
                    put("code", meta?.second ?: "")
                    put("sim_slot", meta?.first ?: 0)
                    put("status", st)
                    put("response", resp)
                })
                notifyEvent("ussd")
            }
            "sync.calls" -> {
                hasCompletedFullSync = true
                cachedHasLocalData = true
                val items = p.optJSONArray("items") ?: return
                scope.launch(dbSyncDispatcher) {
                    runCatching { db.upsertCalls(items) }
                        .onFailure { err -> log("sync.calls DB error: ${err.message}") }
                    notifyEvent("calls")
                }
            }
            "sync.sms" -> {
                hasCompletedFullSync = true
                cachedHasLocalData = true
                val items = p.optJSONArray("items") ?: return
                scope.launch(dbSyncDispatcher) {
                    runCatching { db.upsertSmsBatch(items) }
                        .onFailure { err -> log("sync.sms DB error: ${err.message}") }
                    notifyEvent("sms")
                }
            }
            "sync.contacts" -> {
                hasCompletedFullSync = true
                cachedHasLocalData = true
                val isPartial = p.optBoolean("is_partial", false)
                val items = p.optJSONArray("items") ?: return
                scope.launch(dbSyncDispatcher) {
                    runCatching { db.replaceContacts(items, isPartial = isPartial) }
                        .onFailure { err -> log("sync.contacts DB error: ${err.message}") }
                    notifyEvent("contacts")
                }
            }
        }
    }

    private fun maybeRequestRelayIceRefresh() {
        if (!isRelayE2eMode(activeMode)) return
        val maxAge = if (activeMode == "cf") 4 * 3600_000L else 15 * 60_000L
        val stale = dynamicIceServers.isEmpty() ||
            (activeMode == "cf" && !hasTurnServer(dynamicIceServers)) ||
            (monoMs() - dynamicIceUpdatedMonoMs) >= maxAge
        if (stale) sendRelayControl("relay.ice_request")
    }

    private fun sendRelayControl(type: String) {
        val cur = synchronized(wsLock) { if (connected) boundWs else null } ?: return
        if (!isRelayE2eMode(cur.mode)) return
        val msg = JSONObject().put("type", type).toString()
        if (cur.ws.send(msg) && cur.mode == "cf") accountCfBytes(msg.length.toLong() + 128L)
    }

    private fun cancelActiveP2pProbe() {
        p2pProbeJob?.cancel()
        p2pProbeJob = null
        val ws = activeProbeWs
        activeProbeWs = null
        ws?.cancel()
    }

    private fun startMakeBeforeBreakP2pProbe(target: TransportProfile, round: Int) {
        managedSwitchJob?.cancel()
        managedSwitchJob = null
        cancelActiveP2pProbe()
        val probeAddr = target.addr.trim().ifBlank { prefs.redmiAddr.trim() }
        val token = target.e2eKey.ifBlank { prefs.token }.trim()
        val stayLabel = pendingSwitchRollbackProfile?.displayTitle() ?: TransportProfile.shortTitle(activeMode)
        if (probeAddr.isBlank() || token.isBlank()) {
            send("transport.p2p_probe_abort", JSONObject().put("profile_id", target.id))
            handleSwitchFailure(
                failedTarget = target,
                rollback = pendingSwitchRollbackProfile,
                finalNotice = getString(R.string.toast_switch_p2p_unreachable, stayLabel),
                reconnectRollback = false
            )
            return
        }
        log("P2P make-before-break probe round $round -> $probeAddr (keeping ${activeMode.uppercase()} online)")
        p2pProbeJob = scope.launch {
            wakeClientTailscaleIfInstalled()
            val parsed = SharedHelpers.normalizeP2pHostPort(probeAddr, target.p2pPort)
            val resolvedUrl = if (parsed != null) {
                val rawHost = parsed.first.trim('[', ']')
                val port = parsed.second
                when {
                    SharedHelpers.isTailscaleOrLoopback(rawHost) -> "ws://${parsed.first}:$port/"
                    isNumericIpLiteral(rawHost) -> null
                    else -> {
                        val ip = runCatching { InetAddress.getByName(rawHost).hostAddress }.getOrNull()
                        if (ip != null && SharedHelpers.isTailscaleOrLoopback(ip)) {
                            val pinned = if (':' in ip) "[$ip]" else ip
                            "ws://$pinned:$port/"
                        } else null
                    }
                }
            } else null

            if (resolvedUrl == null) {
                log("P2P probe aborted: non-Tailscale or invalid addr ($probeAddr)")
                send("transport.p2p_probe_abort", JSONObject().put("profile_id", target.id))
                handleSwitchFailure(
                    failedTarget = target,
                    rollback = pendingSwitchRollbackProfile,
                    finalNotice = getString(R.string.toast_switch_p2p_unreachable, stayLabel),
                    reconnectRollback = false
                )
                return@launch
            }

            var promotedWs: WebSocket? = null
            for (attempt in 1..2) {
                if (stoppedByUser || !prefs.clientEnabled) return@launch
                if (attempt > 1) delay(600L)
                val probeOk = CompletableDeferred<Boolean>()
                val promoted = AtomicBoolean(false)
                val probeClosed = AtomicBoolean(false)
                val req = runCatching {
                    Request.Builder()
                        .url(resolvedUrl)
                        .header("Authorization", "Bearer $token")
                        .build()
                }.getOrNull() ?: break

                val listener = object : WebSocketListener() {
                    private fun isCurrentBound(ws: WebSocket): Boolean =
                        synchronized(wsLock) { boundWs?.ws === ws }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val env = runCatching { JSONObject(text) }.getOrNull() ?: return
                        val msgType = env.optString("type")
                        val msgPayload = env.optJSONObject("payload") ?: JSONObject()
                        if (!promoted.get()) {
                            if (msgType == "p2p.probe_ok") {
                                probeOk.complete(true)
                            }
                            return
                        }
                        if (!isCurrentBound(webSocket)) return
                        runCatching { handleMessage(msgType, msgPayload) }
                            .onFailure { err -> log("P2P message error ($msgType): ${err.message ?: err.javaClass.simpleName}") }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        runCatching { webSocket.close(code, reason) }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        val wasPromoted = synchronized(wsLock) {
                            if (!promoted.get()) {
                                probeClosed.set(true)
                                false
                            } else true
                        }
                        if (!wasPromoted) {
                            probeOk.complete(false)
                            return
                        }
                        handleWsDisconnect(
                            webSocket = webSocket,
                            mode = "p2p",
                            logMessage = "Disconnected ($code): $reason",
                            recordDrop = code != 1000
                        )
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val wasPromoted = synchronized(wsLock) {
                            if (!promoted.get()) {
                                probeClosed.set(true)
                                false
                            } else true
                        }
                        if (!wasPromoted) {
                            log("P2P probe attempt $attempt failed: ${t.message ?: t.javaClass.simpleName}")
                            probeOk.complete(false)
                            return
                        }
                        handleWsDisconnect(
                            webSocket = webSocket,
                            mode = "p2p",
                            logMessage = "WS error: ${t.message ?: t.javaClass.simpleName}",
                            recordDrop = true
                        )
                    }
                }

                val ws = runCatching { p2pFastHttp.newWebSocket(req, listener) }.getOrNull()
                if (ws == null) continue
                activeProbeWs = ws
                val ok = withTimeoutOrNull(4_500L) { probeOk.await() } == true
                if (ok && !stoppedByUser && prefs.clientEnabled) {
                    // Promote verified probe socket atomically under wsLock if still open.
                    var prevWs: WebSocket? = null
                    var prevRot: WebSocket? = null
                    var prevDrain: WebSocket? = null
                    var prevRotateWaiter: CompletableDeferred<Boolean>? = null
                    val didPromote = synchronized(wsLock) {
                        if (probeClosed.get() || stoppedByUser || !prefs.clientEnabled) {
                            false
                        } else {
                            promoted.set(true)
                            prevWs = boundWs?.ws
                            boundWs = BoundWs(ws, "p2p")
                            prevRot = rotatingCfWs
                            rotatingCfWs = null
                            prevDrain = drainingCfWs
                            drainingCfWs = null
                            prevRotateWaiter = cancelPendingCfRotateLocked()
                            cfHandoffQueue.clear()
                            cfSocketBytes = 0L
                            cfSocketOpenedMonoMs = 0L
                            connected = true
                            relayWelcomeReceived = false
                            true
                        }
                    }
                    if (!didPromote) {
                        if (activeProbeWs === ws) activeProbeWs = null
                        ws.cancel()
                        continue
                    }
                    prevRotateWaiter?.complete(false)
                    pendingPingProbes.clear()
                    activeProbeWs = null
                    val prevMqtt = mqttClient
                    mqttClient = null
                    mqttConfigKey = null
                    activeMode = "p2p"
                    activeProfileId = target.id
                    activeTargetKey = "p2p|$probeAddr"
                    dynamicIceServers = emptyList()
                    prefs.applyProfile(target)
                    // Commit switch on the verified P2P socket first; abort cleanly if send fails.
                    val commitOk = send("transport.p2p_commit", JSONObject().put("profile_id", target.id))
                    prevWs?.cancel()
                    prevRot?.cancel()
                    prevDrain?.cancel()
                    prevMqtt?.disconnect()
                    p2pProbeJob = null
                    if (!commitOk) {
                        log("P2P probe commit send failed — reconnecting")
                        ws.cancel()
                        scheduleReconnect(immediate = true)
                        return@launch
                    }
                    log("P2P probe verified -> switched atomically to Tailscale ($probeAddr)")
                    applyPhoneOnline(true)
                    notifyEvent("connection")
                    promotedWs = ws
                    break
                } else {
                    if (activeProbeWs === ws) activeProbeWs = null
                    ws.cancel()
                }
            }

            if (promotedWs != null) return@launch

            if (round == 1 && !p2pProbeWakeRequested && connected && phoneOnline) {
                p2pProbeWakeRequested = true
                log("P2P probe round 1 timed out — asking server to restart Tailscale over live ${activeMode.uppercase()}")
                send("transport.p2p_probe_retry_wake", JSONObject().put("profile_id", target.id))
                managedSwitchJob?.cancel()
                managedSwitchJob = scope.launch {
                    delay(16_000L)
                    if (pendingSwitchTargetProfile?.id == target.id && activeMode != "p2p") {
                        log("Server Tailscale wake timed out — staying on $stayLabel")
                        send("transport.p2p_probe_abort", JSONObject().put("profile_id", target.id))
                        handleSwitchFailure(
                            failedTarget = target,
                            rollback = pendingSwitchRollbackProfile,
                            finalNotice = getString(R.string.toast_switch_p2p_unreachable, stayLabel),
                            reconnectRollback = false
                        )
                    }
                }
            } else {
                log("P2P probe round $round failed — staying online on $stayLabel")
                send("transport.p2p_probe_abort", JSONObject().put("profile_id", target.id))
                handleSwitchFailure(
                    failedTarget = target,
                    rollback = pendingSwitchRollbackProfile,
                    finalNotice = getString(R.string.toast_switch_p2p_unreachable, stayLabel),
                    reconnectRollback = false
                )
            }
        }
    }

    private fun clearPendingSwitch() {
        cancelActiveP2pProbe()
        p2pProbeWakeRequested = false
        pendingSwitchRollbackProfile = null
        pendingSwitchTargetProfile = null
        pendingSwitchTargetType = null
        pendingSwitchPinToTop = true
        pendingSwitchProfilesOverride = null
        pendingSwitchProfilesToCommit = null
        pendingSwitchTriedIds = emptySet()
        pendingSwitchAcked = false
        pendingSwitchManual = false
    }

    private fun scheduleOtaTimeout() {
        otaTimeoutJob?.cancel()
        otaTimeoutJob = scope.launch {
            delay(90_000L)
            if (serverUpdatingUntilMs > 0L && System.currentTimeMillis() >= serverUpdatingUntilMs) {
                finishServerOtaTimeout()
            }
        }
    }

    private fun finishServerOtaTimeout() {
        otaTimeoutJob?.cancel()
        otaTimeoutJob = null
        serverUpdatingUntilMs = 0L
        serverRestartObserved = false
        val msg = getString(R.string.upd_server_timeout)
        lastOtaNotice = msg
        AppUpdater.updateOtaUiState(active = false, percent = null, status = msg, target = OtaTarget.NONE, toast = msg)
        AppUpdater.showUpdateNotification(
            this,
            getString(R.string.upd_notif_server),
            msg,
            progress = null,
            ongoing = false
        )
        log(msg)
        notifyEvent("ota_done")
        triggerOtaReturnIfNeeded(delayMs = 500L)
    }

    private fun upsertUssdRow(
        requestId: String,
        simSlot: Int,
        code: String,
        status: String,
        response: String,
        createdAt: Long
    ) {
        runCatching {
            val cv = ContentValues().apply {
                put("request_id", requestId)
                put("sim_slot", simSlot)
                put("code", code)
                put("status", status)
                put("response", response)
                put("created_at", createdAt)
            }
            db.writableDatabase.insertWithOnConflict("ussd", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun reconcileServerActiveCall(p: JSONObject) {
        val serverActiveId = if (p.has("active_call_id")) ClientLogic.optCleanString(p, "active_call_id") else null
        val snap = callSnapshot
        val localId = snap.callId ?: return
        if (snap.state == "idle" || localId.startsWith("diag:")) return
        if (serverActiveId == null) {
            val ageMs = (System.currentTimeMillis() - snap.startedAtMs).coerceAtLeast(0L)
            if (snap.state == "connecting" && ageMs < ClientLogic.preConnectTimeoutMs(activeMode) + 2_000L) {
                return
            }
            if (snap.direction == "outgoing" && snap.state == "dialing" && ageMs < 6_000L) {
                return
            }
            if (snap.state == "connecting") {
                send("call.preconnect_cancel", JSONObject().put("call_id", localId))
            }
            log("Server reports no active call — clearing stale local call ($localId)")
            rememberEndedCall(localId)
            val isUnansweredIncoming = ClientLogic.isUnansweredIncoming(
                snap.direction, snap.connectedAtMs, "ended", localId, lastRejectedCallId
            )
            val savedStatus = if (isUnansweredIncoming) "missed" else "ended"
            val dur = if (snap.connectedAtMs > 0L) ((System.currentTimeMillis() - snap.connectedAtMs) / 1000L).toInt() else 0
            val started = if (snap.startedAtMs > 0L) snap.startedAtMs else (System.currentTimeMillis() - dur * 1000L)
            scope.launch {
                db.upsertCall(JSONObject().apply {
                    put("call_id", localId)
                    put("direction", snap.direction.ifBlank { "incoming" })
                    put("sim_slot", snap.simSlot)
                    put("remote_number", snap.number)
                    if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
                    put("status", savedStatus)
                    put("started_at", started)
                    put("duration_sec", dur)
                })
                notifyEvent("calls")
            }
            if (isUnansweredIncoming) {
                ClientNotifications.showMissedCall(this, prefs, snap.simSlot, snap.number, snap.contact)
            }
            cleanupCall()
            notifyEvent("call")
        }
    }

    private fun maybeRestartWebRtcIce(callId: String, trigger: String): Boolean {
        val snap = callSnapshot
        if (snap.callId != callId || snap.state !in listOf("dialing", "active", "holding") || callId.startsWith("diag:")) return false
        if (!connected || !phoneOnline) return false
        if (iceRestartCallId != callId) {
            iceRestartCallId = callId
            iceRestartCount = 0
        }
        if (iceRestartCount >= 2) return false
        iceRestartCount++
        val nextBatch = if (hasEnabledTurnBatch(activeMode, activeCallTurnBatch + 1)) activeCallTurnBatch + 1 else activeCallTurnBatch
        val switchedBatch = nextBatch != activeCallTurnBatch
        activeCallTurnBatch = nextBatch
        val seq = offerSeq.incrementAndGet()
        activeOfferSeq = seq
        log("WebRTC ICE $trigger during ${snap.state} call — attempting ICE restart #$iceRestartCount (batch=$nextBatch, $callId)")
        val extra = JSONObject()
            .put("offer_seq", seq)
            .put("turn_batch", nextBatch)
        cachedCfIceJsonArrayIfNeeded(activeMode, nextBatch)?.let { extra.put("cf_ice_servers", it) }
        val newServers = if (switchedBatch) effectiveIceServers(nextBatch) else null
        return webRtc.restartIce(callId, newServers, extra)
    }

    private fun onWebRtcIceFailed(callId: String) {
        val snap = callSnapshot
        if (snap.callId != callId || snap.state == "idle") return
        if (snap.state in listOf("dialing", "active", "holding") && maybeRestartWebRtcIce(callId, "failed")) {
            return
        }
        log("WebRTC ICE failed for call=$callId (state=${snap.state})")
        if (snap.state == "connecting") {
            if (connected && phoneOnline && hasEnabledTurnBatch(activeMode, activeCallTurnBatch + 1)) {
                activeCallTurnBatch++
                log("Pre-connect ICE failed — escalating to TURN batch #$activeCallTurnBatch ($callId)")
                callConnectingHint = getString(R.string.call_state_backup_turn)
                notifyEvent("call")
                val seq = offerSeq.incrementAndGet()
                activeOfferSeq = seq
                val nextServers = effectiveIceServers(activeCallTurnBatch)
                val extra = JSONObject()
                    .put("offer_seq", seq)
                    .put("turn_batch", activeCallTurnBatch)
                cachedCfIceJsonArrayIfNeeded(activeMode, activeCallTurnBatch)?.let { extra.put("cf_ice_servers", it) }
                if (answerReceivedForCallId == callId && webRtc.restartIce(callId, nextServers, extra)) {
                    return
                }
                val baseMeta = activePreConnectOfferMeta?.let { JSONObject(it.toString()) } ?: JSONObject().apply {
                    val intentName = when {
                        snap.direction == "incoming" -> if (callId.startsWith("diag:")) "diag_answer" else "answer"
                        callId.startsWith("diag:") -> "diag_dial"
                        else -> "dial"
                    }
                    put("intent", intentName)
                    if (intentName == "dial") {
                        put("sim_slot", snap.simSlot)
                        put("remote_number", snap.number)
                    }
                }
                baseMeta.put("retry_offer", true)
                baseMeta.put("offer_seq", seq)
                baseMeta.put("turn_batch", activeCallTurnBatch)
                cachedCfIceJsonArrayIfNeeded(activeMode, activeCallTurnBatch)?.let { baseMeta.put("cf_ice_servers", it) }
                webRtcStartedForCallId = null
                startWebRtcOnce(callId, baseMeta)
                return
            }
            callStartJob?.cancel()
            callStartJob = null
            preConnectRecoveryJob?.cancel()
            preConnectRecoveryJob = null
            preConnectJob?.cancel()
            preConnectJob = null
            callConnectingHint = ""
            activePreConnectOfferMeta = null
            send("call.preconnect_cancel", JSONObject().put("call_id", callId))
            webRtc.close()
            webRtcStartedForCallId = null
            if (snap.direction == "incoming") {
                webrtcInitiatedByThisClient = false
                val updated = updateCallState { it.copy(state = "ringing") }
                startForegroundSafe(currentServiceStatusText(), withMicrophone = false)
                ClientNotifications.showIncomingCall(this, prefs, updated)
                startRinging()
                notifyEvent("preconnect_failed")
                notifyEvent("call")
            } else {
                rememberEndedCall(callId)
                if (!callId.startsWith("diag:")) {
                    scope.launch {
                        db.upsertCall(JSONObject().apply {
                            put("call_id", callId)
                            put("direction", "outgoing")
                            put("sim_slot", snap.simSlot)
                            put("remote_number", snap.number)
                            if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
                            put("status", "failed")
                            put("started_at", snap.startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
                            put("duration_sec", 0)
                        })
                        notifyEvent("calls")
                    }
                }
                cleanupCall()
                notifyEvent("preconnect_failed")
                notifyEvent("call")
            }
            return
        }
        if (callId.startsWith("diag:")) {
            send("diag.call_end", JSONObject().put("call_id", callId))
            rememberEndedCall(callId)
            cleanupCall()
            notifyEvent("call")
            return
        }
        // Release proximity lock & audio resources on dead media; hang up if server link is also gone.
        webRtc.close()
        webRtcStartedForCallId = null
        lastMetricsSnapshot = null
        lastStatsText = "ICE failed"
        notifyEvent("stats")
        if (!phoneOnline) {
            rejectOrHangup()
        }
    }

    private fun enqueueCfHandoffLocked(frame: String, priority: Boolean) {
        if (cfHandoffQueue.size >= 64) {
            val dropIdx = cfHandoffQueue.indexOfFirst { !it.priority }
            if (dropIdx >= 0) {
                cfHandoffQueue.removeAt(dropIdx)
            } else if (!priority) {
                return
            } else {
                cfHandoffQueue.removeFirst()
            }
        }
        cfHandoffQueue.addLast(QueuedCfFrame(frame, priority))
    }

    fun send(type: String, payload: JSONObject): Boolean {
        if (activeMode == "mqtt") {
            val c = mqttClient
            return if (c != null && c.isConnected) c.send(type, payload) else false
        }
        val isHighPrio = type != "webrtc.ice" ||
            payload.optString("candidate").contains("typ relay", ignoreCase = true)
        val (cur, queued) = synchronized(wsLock) {
            val b = if (connected) boundWs else null
            if (b != null) {
                b to false
            } else if (connected && activeMode == "cf" && rotatingCfWs != null) {
                val secret = relayE2eSecret("cf")
                if (secret.isNotBlank()) {
                    val sealed = MqttE2eCodec.sealEnvelope(getRelayKey(secret), "c2s", type, payload)
                    enqueueCfHandoffLocked(String(sealed, Charsets.UTF_8), isHighPrio)
                    null to true
                } else {
                    null to false
                }
            } else {
                null to false
            }
        }
        if (queued) return true
        if (cur == null) return false
        if (isRelayE2eMode(cur.mode)) {
            val secret = relayE2eSecret(cur.mode)
            if (secret.isBlank()) return false
            val sealed = MqttE2eCodec.sealEnvelope(getRelayKey(secret), "c2s", type, payload)
            val ok = cur.ws.send(String(sealed, Charsets.UTF_8))
            if (ok && cur.mode == "cf") accountCfBytes(sealed.size.toLong() + 128L)
            return ok
        }
        if (cur.mode != "p2p") return false
        val env = JSONObject().apply {
            put("type", type)
            put("id", UUID.randomUUID().toString())
            put("ts", System.currentTimeMillis())
            put("payload", payload)
        }
        return cur.ws.send(env.toString())
    }

    fun currentEffectiveIceServers(batchIndex: Int = 0): List<PeerConnection.IceServer> =
        effectiveIceServers(batchIndex)

    fun otaOfferIceExtras(batchIndex: Int = 0): JSONObject = JSONObject().apply {
        put("turn_batch", batchIndex)
        cachedCfIceJsonArrayIfNeeded(activeMode, batchIndex)?.let { put("cf_ice_servers", it) }
    }

    fun hasOtaSecondaryTurnBatch(): Boolean = hasEnabledTurnBatch(activeMode, 1)

    fun finishRelayOta() {
        cfCallSetupFreezeUntilMonoMs = 0L
    }

    fun registerOtaSignalListener(sessionId: String, listener: (String, JSONObject) -> Unit) {
        otaSignalListeners[sessionId] = listener
    }

    fun unregisterOtaSignalListener(sessionId: String) {
        otaSignalListeners.remove(sessionId)
    }

    fun requestOtaManifestSync(timeoutMs: Long = 8_000L): String? {
        if (!connected || !phoneOnline) return null
        val reqId = UUID.randomUUID().toString()
        val latch = CountDownLatch(1)
        val ref = AtomicReference<String?>(null)
        otaManifestWaiters[reqId] = latch to ref
        try {
            if (!send("ota.manifest_req", JSONObject().put("request_id", reqId))) return null
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return ref.get()
        } finally {
            otaManifestWaiters.remove(reqId)
        }
    }

    fun requestServerLogs(maxLines: Int = 80): Boolean {
        if (!connected || !phoneOnline) return false
        return send("server.logs_req", JSONObject().put("max_lines", maxLines))
    }

    fun requestAudioCompatState(): Boolean = compat.requestAudioCompatState()

    fun requestAudioCompatProbe(): Boolean = compat.requestAudioCompatProbe()

    fun applyAudioCompatProfiles(
        nextServer: ru.gsmbridge.shared.ServerAudioProfile?,
        nextClient: ru.gsmbridge.shared.ClientAudioProfile?
    ): Boolean = compat.applyAudioCompatProfiles(nextServer, nextClient)

    fun resetAudioCompatProfiles(): Boolean = compat.resetAudioCompatProfiles()

    fun dismissAudioCompatAlert() = compat.dismissAudioCompatAlert()

    fun requestChargeCompatState(): Boolean = compat.requestChargeCompatState()

    fun requestChargeCompatProbe(): Boolean = compat.requestChargeCompatProbe()

    fun applyChargeCompatProfile(profile: ru.gsmbridge.shared.ChargeControlProfile): Boolean =
        compat.applyChargeCompatProfile(profile)

    fun resetChargeCompatProfile(): Boolean = compat.resetChargeCompatProfile()

    fun requestChargeCompatAutoTune(): Boolean = compat.requestChargeCompatAutoTune()

    fun forceRestoreServerCharging(): Boolean = compat.forceRestoreServerCharging()

    /** Prepares a clean, fresh relay socket + TURN ICE before WebRTC DataChannel OTA signaling starts. */
    fun prepareForRelayOta(forceRotate: Boolean = false) {
        val mode = activeMode
        if (mode == "cf") {
            cfCallSetupFreezeUntilMonoMs = 0L
            val minBytes = if (forceRotate) 1L else ClientLogic.CF_ROTATE_PRECALL_BYTES
            val d = maybeRotateCfSocket(minBytes)
            if (d != null) {
                runCatching { runBlocking { withTimeoutOrNull(2_000L) { d.await() } } }
            }
            cfCallSetupFreezeUntilMonoMs = monoMs() + 18_000L
        }
        if (mode == "cf" || mode == "mqtt") {
            val needsCfTurn = isCfBuiltInEnabledForChannel(mode) && (
                !hasTurnServer(if (mode == "cf") dynamicIceServers else cachedCfTurnIce) ||
                    !prefs.hasFreshCachedCfTurn()
                )
            if (needsCfTurn) {
                val fetched = runCatching {
                    runBlocking { withTimeoutOrNull(1_500L) { fetchCfIceServersHttpSuspend(force = false) } }
                }.getOrNull()
                if (fetched == null && mode == "cf") {
                    val d = CompletableDeferred<Boolean>()
                    pendingRelayIceDeferred = d
                    sendRelayControl("relay.ice_request")
                    runCatching { runBlocking { withTimeoutOrNull(1_000L) { d.await() } } }
                    if (pendingRelayIceDeferred === d) pendingRelayIceDeferred = null
                }
            }
        }
        if (isRelayE2eMode(mode)) {
            val hadIce = dynamicIceServers.isNotEmpty()
            if (!hadIce) {
                val d = CompletableDeferred<Boolean>()
                pendingRelayIceDeferred = d
                maybeRequestRelayIceRefresh()
                runCatching { runBlocking { withTimeoutOrNull(600L) { d.await() } } }
                if (pendingRelayIceDeferred === d) pendingRelayIceDeferred = null
            } else {
                maybeRequestRelayIceRefresh()
            }
        }
    }

    /** Temporarily switches to [target] for fast APK upload without altering user priority order; remembers [returnProfile]. */
    fun switchTemporarilyForOtaAndAwait(
        target: TransportProfile,
        returnProfile: TransportProfile,
        timeoutMs: Long = 20_000L
    ): Boolean {
        pendingOtaReturnProfile = returnProfile
        val requested = requestManagedSwitch(target, profilesToCommit = null, pinToTop = false)
        if (!requested) {
            pendingOtaReturnProfile = null
            return false
        }
        val deadline = monoMs() + timeoutMs
        while (monoMs() < deadline) {
            if (stoppedByUser || !prefs.clientEnabled) break
            if (phoneOnline && activeProfileId == target.id && activeMode == target.type) {
                return true
            }
            if (pendingSwitchTargetProfile == null && activeMode != target.type) {
                break
            }
            runCatching { Thread.sleep(200L) }
        }
        pendingOtaReturnProfile = null
        return false
    }

    /** Returns back to the original Tone Relay profile after a temporary fast-channel OTA finishes or aborts. */
    fun triggerOtaReturnIfNeeded(delayMs: Long = 0L) {
        val back = pendingOtaReturnProfile ?: return
        pendingOtaReturnProfile = null
        if (activeMode == back.type && activeProfileId == back.id) return
        scope.launch {
            if (delayMs > 0L) delay(delayMs)
            if (stoppedByUser || !prefs.clientEnabled) return@launch
            if (activeMode == back.type && activeProfileId == back.id) return@launch
            log("OTA complete — returning to ${back.displayTitle()}...")
            requestManagedSwitch(back, profilesToCommit = null, pinToTop = false)
        }
    }

    fun isCallBlockedByToneRelay(): Boolean = isToneRelayCallBlocked(prefs)

    fun dial(number: String, simSlot: Int): Boolean {
        if (!ClientLogic.isDialablePhone(number)) {
            log("Invalid/non-dialable number")
            return false
        }
        if (isCallBlockedByToneRelay()) {
            log("Voice calls disabled on Tone Relay without TURN")
            return false
        }
        val cleanNumber = ClientLogic.normalizeDialNumber(number)
        if (cleanNumber.isEmpty()) {
            log("Invalid number")
            return false
        }
        if (!connected || !phoneOnline) {
            log("Server is offline")
            return false
        }
        if (ClientLogic.shouldIgnoreReplaceActiveCall(activeCallId, activeCallState)) {
            log("Call already in progress")
            return false
        }
        val cid = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        ClientNotifications.cancelMissedCall(this, cleanNumber)
        updateCallState {
            CallSnapshot(
                callId = cid,
                simSlot = simSlot,
                number = cleanNumber,
                contact = "",
                direction = "outgoing",
                state = "connecting",
                startedAtMs = now,
                redmiMicMuted = true
            )
        }
        scope.launch {
            val contactName = db.lookupContactName(cleanNumber) ?: ""
            if (contactName.isNotBlank()) {
                val updated = updateCallState { prev ->
                    if (prev.callId == cid && prev.contact.isBlank()) prev.copy(contact = contactName) else prev
                }
                if (updated.callId == cid) {
                    updateServiceNotif("")
                    notifyEvent("call")
                }
            }
            db.upsertCall(JSONObject().apply {
                put("call_id", cid)
                put("direction", "outgoing")
                put("sim_slot", simSlot)
                put("remote_number", cleanNumber)
                if (contactName.isNotBlank()) put("contact_name", contactName)
                put("status", "dialing")
                put("started_at", now)
            })
            notifyEvent("calls")
        }
        webrtcInitiatedByThisClient = true
        callConnectingHint = ""
        answerReceivedForCallId = null
        activeCallTurnBatch = 0
        val offerMeta = JSONObject().apply {
            put("intent", "dial")
            put("sim_slot", simSlot)
            put("remote_number", cleanNumber)
        }
        openCallScreen(incoming = false)
        startPreConnectTimeout(cid, isIncoming = false)
        prepareAndStartCallWebRtc(cid, offerMeta, isIncoming = false)
        notifyEvent("call")
        return true
    }

    fun startDiagIncomingCall(): Boolean {
        if (!connected || !phoneOnline) return false
        if (isCallBlockedByToneRelay()) {
            log("Diagnostic calls disabled on Tone Relay without TURN")
            return false
        }
        if (ClientLogic.shouldIgnoreReplaceActiveCall(activeCallId, activeCallState)) return false
        val cid = "diag:${UUID.randomUUID()}"
        val slot = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots)
        return send("diag.call_start", JSONObject().apply {
            put("direction", "incoming")
            put("call_id", cid)
            put("sim_slot", slot)
            put("label", getString(R.string.diag_call_in_title))
        })
    }

    fun startDiagOutgoingCall(): Boolean {
        if (!connected || !phoneOnline) return false
        if (isCallBlockedByToneRelay()) {
            log("Diagnostic calls disabled on Tone Relay without TURN")
            return false
        }
        if (ClientLogic.shouldIgnoreReplaceActiveCall(activeCallId, activeCallState)) return false
        val cid = "diag:${UUID.randomUUID()}"
        val slot = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots)
        val now = System.currentTimeMillis()
        updateCallState {
            CallSnapshot(
                callId = cid,
                simSlot = slot,
                number = "Tone Echo Test",
                contact = getString(R.string.diag_call_out_title),
                direction = "outgoing",
                state = "connecting",
                startedAtMs = now,
                redmiMicMuted = true
            )
        }
        webrtcInitiatedByThisClient = true
        callConnectingHint = ""
        answerReceivedForCallId = null
        activeCallTurnBatch = 0
        openCallScreen(incoming = false)
        startPreConnectTimeout(cid, isIncoming = false)
        prepareAndStartCallWebRtc(cid, JSONObject().put("intent", "diag_dial"), isIncoming = false)
        notifyEvent("call")
        return true
    }

    fun answerCurrent() {
        val snap = callSnapshot
        val cid = snap.callId ?: return
        if (snap.state == "connecting") return
        if (isCallBlockedByToneRelay()) {
            log("Answer blocked on Tone Relay without TURN")
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(applicationContext, getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
            }
            return
        }
        stopRinging()
        ClientNotifications.cancelCall(this)
        webrtcInitiatedByThisClient = true
        callConnectingHint = ""
        answerReceivedForCallId = null
        activeCallTurnBatch = 0
        updateCallState { it.copy(state = "connecting") }
        startForegroundSafe("", withMicrophone = true)
        val intentName = if (cid.startsWith("diag:")) "diag_answer" else "answer"
        val offerMeta = JSONObject().put("intent", intentName)
        startPreConnectTimeout(cid, isIncoming = true)
        prepareAndStartCallWebRtc(cid, offerMeta, isIncoming = true)
        notifyEvent("call")
    }

    private fun onPreConnectReady(callId: String) {
        val cur = callSnapshot
        if (cur.callId != callId) return
        callStartJob?.cancel()
        callStartJob = null
        preConnectRecoveryJob?.cancel()
        preConnectRecoveryJob = null
        preConnectJob?.cancel()
        preConnectJob = null
        callConnectingHint = ""
        activePreConnectOfferMeta = null
        if (cur.state == "connecting" && cur.direction == "outgoing") {
            updateCallState { it.copy(state = "dialing") }
            notifyEvent("call")
        }
    }

    private fun startPreConnectTimeout(callId: String, isIncoming: Boolean) {
        val timeoutMs = ClientLogic.preConnectTimeoutMs(activeMode)
        preConnectJob?.cancel()
        preConnectJob = scope.launch {
            delay(timeoutMs)
            val cur = callSnapshot
            if (cur.callId != callId || cur.state != "connecting") return@launch
            log("Pre-connect audio timeout (${timeoutMs}ms, mode=$activeMode) for call=$callId")
            callStartJob?.cancel()
            callStartJob = null
            preConnectRecoveryJob?.cancel()
            preConnectRecoveryJob = null
            callConnectingHint = ""
            activePreConnectOfferMeta = null
            send("call.preconnect_cancel", JSONObject().put("call_id", callId))
            webRtc.close()
            webRtcStartedForCallId = null
            if (isIncoming) {
                webrtcInitiatedByThisClient = false
                val updated = updateCallState { it.copy(state = "ringing") }
                startForegroundSafe(currentServiceStatusText(), withMicrophone = false)
                ClientNotifications.showIncomingCall(this@ClientService, prefs, updated)
                startRinging()
                notifyEvent("preconnect_failed")
                notifyEvent("call")
            } else {
                rememberEndedCall(callId)
                if (!callId.startsWith("diag:")) {
                    db.upsertCall(JSONObject().apply {
                        put("call_id", callId)
                        put("direction", "outgoing")
                        put("sim_slot", cur.simSlot)
                        put("remote_number", cur.number)
                        if (cur.contact.isNotBlank()) put("contact_name", cur.contact)
                        put("status", "failed")
                        put("started_at", cur.startedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
                        put("duration_sec", 0)
                    })
                    notifyEvent("calls")
                }
                cleanupCall()
                notifyEvent("preconnect_failed")
                notifyEvent("call")
            }
        }
    }

    private fun prepareAndStartCallWebRtc(callId: String, baseOfferMeta: JSONObject, isIncoming: Boolean) {
        callStartJob?.cancel()
        preConnectRecoveryJob?.cancel()
        activePreConnectOfferMeta = JSONObject(baseOfferMeta.toString())
        callStartJob = scope.launch {
            val modeAtStart = activeMode
            if (modeAtStart == "cf") {
                awaitPreCallCfRotation(1_200L)
            }
            // If built-in Cloudflare Realtime TURN is needed for CF or Tone Relay and missing/expired, fetch before starting WebRTC.
            if (modeAtStart == "cf" || modeAtStart == "mqtt") {
                val needsCfTurn = isCfBuiltInEnabledForChannel(modeAtStart) &&
                    !hasTurnServer(if (modeAtStart == "cf") dynamicIceServers else cachedCfTurnIce)
                if (needsCfTurn) {
                    val fetched = withTimeoutOrNull(1_200L) { fetchCfIceServersHttpSuspend(force = false) }
                    if (fetched == null && modeAtStart == "cf") {
                        val d = CompletableDeferred<Boolean>()
                        pendingRelayIceDeferred = d
                        sendRelayControl("relay.ice_request")
                        withTimeoutOrNull(1_000L) { d.await() }
                        if (pendingRelayIceDeferred === d) pendingRelayIceDeferred = null
                    }
                }
            }
            val cur = callSnapshot
            if (cur.callId != callId || cur.state != "connecting") return@launch
            if ((activeMode == "cf" || activeMode == "mqtt") && turnProbes.isNotEmpty()) {
                evaluateAutoTurnPriority(activeMode)
            }
            val seq = offerSeq.incrementAndGet()
            activeOfferSeq = seq
            val meta = JSONObject(baseOfferMeta.toString()).apply {
                put("offer_seq", seq)
                put("turn_batch", 0)
                cachedCfIceJsonArrayIfNeeded(activeMode, 0)?.let { put("cf_ice_servers", it) }
            }
            if (!startWebRtcOnce(callId, meta)) updateServiceNotif("")
            startOptionBPreConnectRecovery(callId, baseOfferMeta, isIncoming)
        }
    }

    /**
     * Option B seamless 1st-call recovery:
     * 1) If no `webrtc.answer` arrives by 3.5s (outgoing) / 2.5s (incoming), refresh socket and resend `webrtc.offer` once.
     * 2) If `webrtc.answer` arrived but ICE still hasn't connected by 5.5s, trigger ICE restart (escalating to TURN batch #3+ if available);
     *    if no answer arrived yet, resend a full offer on the backup TURN batch instead of calling restartIce without intent.
     */
    private fun startOptionBPreConnectRecovery(callId: String, baseOfferMeta: JSONObject, isIncoming: Boolean) {
        preConnectRecoveryJob?.cancel()
        preConnectRecoveryJob = scope.launch {
            val answerWaitMs = if (isIncoming) 2_500L else 3_500L
            delay(answerWaitMs)
            val snap1 = callSnapshot
            if (snap1.callId != callId || snap1.state != "connecting") return@launch
            if (answerReceivedForCallId != callId) {
                log("No webrtc.answer after ${answerWaitMs}ms — retrying offer on fresh link ($callId)")
                callConnectingHint = getString(R.string.call_state_retrying)
                notifyEvent("call")
                val linkOk = if (activeMode == "cf") forceFreshCfSocketForRetry(2_200L) else (connected && phoneOnline)
                val snapAfterSock = callSnapshot
                if (!linkOk || snapAfterSock.callId != callId || snapAfterSock.state != "connecting" || answerReceivedForCallId == callId) {
                    if (!linkOk) log("Retry skipped — relay link not yet back online ($callId)")
                    return@launch
                }
                val retrySeq = offerSeq.incrementAndGet()
                activeOfferSeq = retrySeq
                val retryMeta = JSONObject(baseOfferMeta.toString()).apply {
                    put("retry_offer", true)
                    put("offer_seq", retrySeq)
                    put("turn_batch", activeCallTurnBatch)
                    cachedCfIceJsonArrayIfNeeded(activeMode, activeCallTurnBatch)?.let { put("cf_ice_servers", it) }
                }
                webRtcStartedForCallId = null
                startWebRtcOnce(callId, retryMeta)
            }
            val iceCheckDelayMs = if (answerReceivedForCallId == callId) (5_500L - answerWaitMs).coerceAtLeast(1_500L) else 4_000L
            delay(iceCheckDelayMs)
            val snap2 = callSnapshot
            if (snap2.callId != callId || snap2.state != "connecting") return@launch
            val hasNextBatch = hasEnabledTurnBatch(activeMode, activeCallTurnBatch + 1)
            if (hasNextBatch) {
                activeCallTurnBatch++
                log("ICE still connecting — escalating to TURN batch #$activeCallTurnBatch ($callId)")
                callConnectingHint = getString(R.string.call_state_backup_turn)
                notifyEvent("call")
                if (answerReceivedForCallId == callId) {
                    val seq = offerSeq.incrementAndGet()
                    activeOfferSeq = seq
                    val nextServers = effectiveIceServers(activeCallTurnBatch)
                    val extra = JSONObject()
                        .put("offer_seq", seq)
                        .put("turn_batch", activeCallTurnBatch)
                    cachedCfIceJsonArrayIfNeeded(activeMode, activeCallTurnBatch)?.let { extra.put("cf_ice_servers", it) }
                    webRtc.restartIce(callId, nextServers, extra)
                } else {
                    val batchSeq = offerSeq.incrementAndGet()
                    activeOfferSeq = batchSeq
                    val retryMeta = JSONObject(baseOfferMeta.toString()).apply {
                        put("retry_offer", true)
                        put("offer_seq", batchSeq)
                        put("turn_batch", activeCallTurnBatch)
                        cachedCfIceJsonArrayIfNeeded(activeMode, activeCallTurnBatch)?.let { put("cf_ice_servers", it) }
                    }
                    webRtcStartedForCallId = null
                    startWebRtcOnce(callId, retryMeta)
                }
            } else if (answerReceivedForCallId == callId) {
                log("ICE still connecting — triggering ICE restart ($callId)")
                callConnectingHint = getString(R.string.call_state_retrying)
                notifyEvent("call")
                val seq = offerSeq.incrementAndGet()
                activeOfferSeq = seq
                val extra = JSONObject()
                    .put("offer_seq", seq)
                    .put("turn_batch", activeCallTurnBatch)
                cachedCfIceJsonArrayIfNeeded(activeMode, activeCallTurnBatch)?.let { extra.put("cf_ice_servers", it) }
                webRtc.restartIce(callId, effectiveIceServers(activeCallTurnBatch), extra)
            }
        }
    }

    private fun startWebRtcOnce(callId: String, extraOfferFields: JSONObject? = null): Boolean {
        if (callId.isBlank() || webRtcStartedForCallId == callId) return false
        webRtcStartedForCallId = callId
        startForegroundSafe("", withMicrophone = true)
        webRtc.startOffer(callId, effectiveIceServers(activeCallTurnBatch), extraOfferFields)
        webRtc.setMuted(callSnapshot.muted)
        return true
    }

    private fun hasTurnServer(servers: List<PeerConnection.IceServer>): Boolean =
        servers.any { srv ->
            srv.urls.any { u -> u.startsWith("turn:", ignoreCase = true) || u.startsWith("turns:", ignoreCase = true) }
        }

    private fun loadCachedCfTurnFromPrefs() {
        if (!prefs.hasFreshCachedCfTurn()) return
        val arr = runCatching { JSONArray(prefs.cfIceServersJson) }.getOrNull() ?: return
        val parsed = SharedHelpers.parseIceServers(arr)
        if (hasTurnServer(parsed)) {
            cachedCfTurnIce = parsed
            if (cfDynamicHasTurn == null) cfDynamicHasTurn = true
            if (activeMode == "cf" && dynamicIceServers.isEmpty()) {
                dynamicIceServers = parsed
                dynamicIceUpdatedMonoMs = monoMs()
            }
        }
    }

    private fun isCfBuiltInAvailable(): Boolean {
        if (cfDynamicHasTurn == true || hasTurnServer(cachedCfTurnIce) || prefs.hasFreshCachedCfTurn()) return true
        val cfProf = prefs.getTransportProfiles().firstOrNull { it.type == "cf" }
        return cfDynamicHasTurn != false && (cfProf?.isValidForClient() == true || (prefs.cfWorkerUrl.isNotBlank() && prefs.cfClientToken.isNotBlank()))
    }

    private fun isCfBuiltInEnabledForChannel(channelType: String): Boolean {
        if (!isCfBuiltInAvailable()) return false
        val chProf = prefs.getTransportProfiles().firstOrNull { it.type == channelType }
        return TurnProfile.BUILT_IN_CF_ID !in chProf?.disabledTurnIds.orEmpty()
    }

    private fun hasEnabledTurnBatch(mode: String, batchIndex: Int): Boolean {
        if (mode != "cf" && mode != "mqtt") return false
        val chProf = prefs.getTransportProfiles().firstOrNull { it.type == mode }
        val resolved = TurnProfile.resolveForChannel(prefs.getTurnProfiles(), chProf, cfBuiltInAvailable = isCfBuiltInAvailable())
        return TurnProfile.selectEnabledBatch(resolved, batchIndex = batchIndex, batchSize = 2).isNotEmpty()
    }

    private fun cachedCfIceJsonArrayIfNeeded(mode: String, batchIndex: Int): JSONArray? {
        if (mode != "cf" && mode != "mqtt") return null
        val chProf = prefs.getTransportProfiles().firstOrNull { it.type == mode }
        val resolved = TurnProfile.resolveForChannel(prefs.getTurnProfiles(), chProf, cfBuiltInAvailable = isCfBuiltInAvailable())
        val batch = TurnProfile.selectEnabledBatch(resolved, batchIndex = batchIndex, batchSize = 2)
        if (batch.none { it.isBuiltInCf }) return null
        if (!prefs.hasFreshCachedCfTurn()) return null
        return runCatching { JSONArray(prefs.cfIceServersJson) }.getOrNull()
    }

    private fun buildCfIceRequest(): Request? {
        val cfProf = prefs.getTransportProfiles().firstOrNull { it.type == "cf" }
        val baseUrl = (cfProf?.addr?.takeIf { it.isNotBlank() } ?: prefs.cfWorkerUrl).trim()
        val tok = (cfProf?.relayClientToken?.takeIf { it.isNotBlank() } ?: prefs.cfClientToken).trim()
        if (baseUrl.isBlank() || tok.isBlank()) return null
        val wsUrl = SharedHelpers.buildRelayWsUrl(baseUrl, "/ice")
        if (wsUrl.isBlank()) return null
        val target = when {
            wsUrl.startsWith("wss://", ignoreCase = true) -> "https://" + wsUrl.substring(6)
            wsUrl.startsWith("ws://", ignoreCase = true) -> "http://" + wsUrl.substring(5)
            else -> return null
        }
        return runCatching {
            Request.Builder()
                .url(target)
                .header("X-Web-Token", tok)
                .get()
                .build()
        }.getOrNull()
    }

    private fun handleCfIceHttpResponse(body: String): JSONArray? {
        val arr = runCatching { JSONObject(body).optJSONArray("ice_servers") }.getOrNull() ?: return null
        val parsed = SharedHelpers.parseIceServers(arr)
        return if (hasTurnServer(parsed)) {
            cachedCfTurnIce = parsed
            prefs.cfIceServersJson = arr.toString()
            prefs.cfIceUpdatedAtMs = System.currentTimeMillis()
            cfDynamicHasTurn = true
            if (activeMode == "cf") {
                dynamicIceServers = parsed
                dynamicIceUpdatedMonoMs = monoMs()
            }
            lastBgCfIceRefreshMonoMs = monoMs()
            arr
        } else {
            if (cfDynamicHasTurn == null) cfDynamicHasTurn = false
            null
        }
    }

    private fun cachedCfIceFallback(): JSONArray? =
        if (prefs.hasFreshCachedCfTurn()) runCatching { JSONArray(prefs.cfIceServersJson) }.getOrNull() else null

    /** Cancellable suspend fetch for `GET /ice` with bounded 3s timeout so `withTimeoutOrNull` cleanly cancels OkHttp. */
    private suspend fun fetchCfIceServersHttpSuspend(force: Boolean = false): JSONArray? {
        if (!force && prefs.hasFreshCachedCfTurn()) {
            val ageMs = (System.currentTimeMillis() - prefs.cfIceUpdatedAtMs).coerceAtLeast(0L)
            if (ageMs < 4 * 3600_000L) return cachedCfIceFallback()
        }
        val req = buildCfIceRequest() ?: return cachedCfIceFallback()
        val fetched = suspendCancellableCoroutine<JSONArray?> { cont ->
            val call = cfIceHttp.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) null
                            else handleCfIceHttpResponse(resp.body?.string().orEmpty())
                        }
                    }.getOrNull()
                    if (cont.isActive) cont.resume(result)
                }
            })
        }
        return fetched ?: cachedCfIceFallback()
    }

    /** Fetches fresh 24h Cloudflare Realtime TURN credentials via Worker `GET /ice` (bounded 3s timeout). */
    fun fetchCfIceServersHttp(force: Boolean = false): JSONArray? {
        if (!force && prefs.hasFreshCachedCfTurn()) {
            val ageMs = (System.currentTimeMillis() - prefs.cfIceUpdatedAtMs).coerceAtLeast(0L)
            if (ageMs < 4 * 3600_000L) return cachedCfIceFallback()
        }
        val req = buildCfIceRequest() ?: return cachedCfIceFallback()
        return runCatching {
            cfIceHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching cachedCfIceFallback()
                handleCfIceHttpResponse(resp.body?.string().orEmpty())
            }
        }.getOrNull() ?: cachedCfIceFallback()
    }

    fun refreshCfBuiltInTurnAsync(onDone: ((Boolean, Long, String) -> Unit)? = null) {
        scope.launch {
            var res = TurnProbeResult(false, -1L, "cancelled")
            try {
                val started = monoMs()
                var arr = fetchCfIceServersHttp(force = true)
                if (arr == null && activeMode == "cf" && connected) {
                    val d = CompletableDeferred<Boolean>()
                    pendingRelayIceDeferred = d
                    sendRelayControl("relay.ice_request")
                    try {
                        withTimeoutOrNull(2_500L) { d.await() }
                    } finally {
                        if (pendingRelayIceDeferred === d) pendingRelayIceDeferred = null
                    }
                    if (prefs.hasFreshCachedCfTurn()) {
                        arr = runCatching { JSONArray(prefs.cfIceServersJson) }.getOrNull()
                    }
                }
                val parsed = arr?.let { SharedHelpers.parseIceServers(it) }.orEmpty()
                val turnSrv = parsed.firstOrNull { srv ->
                    srv.urls.any { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
                }
                res = if (turnSrv != null) {
                    val turnUrl = turnSrv.urls.firstOrNull { it.startsWith("turn:", ignoreCase = true) }
                        ?: turnSrv.urls.firstOrNull { it.startsWith("turns:", ignoreCase = true) }.orEmpty()
                    val probe = if (turnUrl.isNotBlank()) {
                        TurnProbe.probe(turnUrl, turnSrv.username.orEmpty(), turnSrv.password.orEmpty())
                    } else {
                        TurnProbeResult(true, (monoMs() - started).coerceAtLeast(1L), "ok")
                    }
                    if (probe.ok) probe else TurnProbeResult(true, (monoMs() - started).coerceAtLeast(1L), "keys_ok")
                } else {
                    TurnProbeResult(false, -1L, "no_turn_keys")
                }
                turnProbes[TurnProfile.BUILT_IN_CF_ID] = res
                evaluateAutoTurnPriority("cf")
                evaluateAutoTurnPriority("mqtt")
                notifyEvent("profiles")
            } finally {
                onDone?.invoke(res.ok, res.rttMs, res.detail)
            }
        }
    }

    fun evaluateAutoTurnPriority(channelType: String): Boolean {
        if (channelType != "cf" && channelType != "mqtt") return false
        val allProfiles = prefs.getTransportProfiles()
        val chIdx = allProfiles.indexOfFirst { it.type == channelType }
        if (chIdx < 0) return false
        val chProf = allProfiles[chIdx]
        if (!chProf.autoTurnPriority) return false
        val customLibrary = prefs.getTurnProfiles()
        val resolved = TurnProfile.resolveForChannel(
            customLibrary = customLibrary,
            channelProfile = chProf,
            cfBuiltInAvailable = isCfBuiltInAvailable()
        )
        if (resolved.size <= 1) return false
        val exhaustedIds = HashSet<String>()
        (CloudflareQuotaClient.getCachedResult() as? CloudflareQuotaClient.QuotaResult.Ok)?.let { quota ->
            if (quota.limitBytes > 0L && quota.usedBytes >= quota.limitBytes) {
                exhaustedIds.add(TurnProfile.BUILT_IN_CF_ID)
            }
        }
        for (tp in customLibrary) {
            if (!tp.isBuiltInCf && tp.monthlyLimitGb > 0.0) {
                val limitBytes = (tp.monthlyLimitGb * CloudflareQuotaClient.BYTES_PER_GB_DECIMAL).toLong()
                if (limitBytes > 0L && prefs.getTurnCycleBytes(tp.id, tp.resetDayOfMonth) >= limitBytes) {
                    exhaustedIds.add(tp.id)
                }
            }
        }
        val currentOrder = resolved.map { it.profile.id }
        val newOrder = TurnProfile.rankForAutoPriority(
            resolved = resolved,
            probes = turnProbes.toMap(),
            exhaustedIds = exhaustedIds,
            hysteresisMs = 20L
        )
        if (newOrder == currentOrder) return false
        val updated = allProfiles.toMutableList()
        updated[chIdx] = chProf.copy(turnOrder = newOrder)
        prefs.saveTransportProfiles(updated)
        markPendingProfileSync()
        notifyEvent("profiles")
        return true
    }

    fun probeTurnProfilesAsync() {
        scope.launch {
            val custom = prefs.getTurnProfiles()
            val jobs = mutableListOf<Job>()
            for (tp in custom) {
                if (!tp.isValidCustom()) continue
                jobs.add(
                    scope.launch {
                        val res = TurnProbe.probe(tp.url, tp.user, tp.pass)
                        turnProbes[tp.id] = res
                        notifyEvent("profiles")
                    }
                )
            }
            val cfDone = if (isCfBuiltInAvailable()) {
                CompletableDeferred<Unit>().also { done ->
                    refreshCfBuiltInTurnAsync { _, _, _ -> done.complete(Unit) }
                }
            } else null
            for (job in jobs) job.join()
            cfDone?.await()
            evaluateAutoTurnPriority("cf")
            evaluateAutoTurnPriority("mqtt")
        }
    }

    fun pushTurnProfilesToServer(
        turnProfiles: List<TurnProfile>,
        updatedTransportProfiles: List<TransportProfile>? = null
    ): Boolean {
        prefs.saveTurnProfiles(turnProfiles)
        val transports = updatedTransportProfiles ?: prefs.getTransportProfiles()
        // Keep legacy turnUrl/User/Pass synced from #1 enabled custom TURN for backward compatibility
        val syncedTransports = transports.map { prof ->
            if (prof.type != "cf" && prof.type != "mqtt") prof
            else {
                val resolved = TurnProfile.resolveForChannel(turnProfiles, prof, cfBuiltInAvailable = false)
                val firstCustom = resolved.firstOrNull { it.enabled && !it.profile.isBuiltInCf }?.profile
                if (prof.type == "mqtt") {
                    prefs.turnUrl = firstCustom?.url.orEmpty()
                    prefs.turnUser = firstCustom?.user.orEmpty()
                    prefs.turnPass = firstCustom?.pass.orEmpty()
                }
                prof.copy(
                    turnUrl = firstCustom?.url.orEmpty(),
                    turnUser = firstCustom?.user.orEmpty(),
                    turnPass = firstCustom?.pass.orEmpty()
                )
            }
        }
        return pushProfilesToServer(syncedTransports)
    }

    private fun effectiveIceServers(batchIndex: Int = activeCallTurnBatch): List<PeerConnection.IceServer> {
        return when (activeMode) {
            "p2p" -> {
                lastActiveTurnBatch = emptyList()
                buildList {
                    SharedHelpers.normalizeP2pHostPort(prefs.redmiAddr)?.let { (host, port) ->
                        add("stun:$host:$port")
                    }
                    add("stun:stun.cloudflare.com:3478")
                    add("stun:stun.l.google.com:19302")
                }.map { PeerConnection.IceServer.builder(it).createIceServer() }
            }
            "cf", "mqtt" -> {
                val stuns = if (activeMode == "cf") {
                    listOf("stun:stun.cloudflare.com:3478")
                } else {
                    DEFAULT_MQTT_STUN_URLS
                }
                val out = stuns.map { PeerConnection.IceServer.builder(it).createIceServer() }.toMutableList()
                val cfTurnList = when {
                    activeMode == "cf" && hasTurnServer(dynamicIceServers) -> dynamicIceServers
                    hasTurnServer(cachedCfTurnIce) -> cachedCfTurnIce
                    else -> emptyList()
                }
                val chProf = prefs.getTransportProfiles().firstOrNull { it.type == activeMode }
                val resolved = TurnProfile.resolveForChannel(
                    customLibrary = prefs.getTurnProfiles(),
                    channelProfile = chProf,
                    cfBuiltInAvailable = cfTurnList.isNotEmpty()
                )
                val batch = TurnProfile.selectEnabledBatch(resolved, batchIndex = batchIndex, batchSize = 2)
                    .ifEmpty { TurnProfile.selectEnabledBatch(resolved, batchIndex = 0, batchSize = 2) }
                lastActiveTurnBatch = batch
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
                if (batch.isEmpty() && activeMode == "mqtt") {
                    SharedHelpers.sanitizeTurnUrl(prefs.turnUrl)?.let { cleanTurn ->
                        val b = PeerConnection.IceServer.builder(cleanTurn)
                        if (prefs.turnUser.isNotBlank() && prefs.turnPass.isNotBlank()) {
                            b.setUsername(prefs.turnUser).setPassword(prefs.turnPass)
                        }
                        out.add(b.createIceServer())
                    }
                }
                out
            }
            "vps" -> {
                lastActiveTurnBatch = emptyList()
                dynamicIceServers.ifEmpty {
                    DEFAULT_MQTT_STUN_URLS.map { PeerConnection.IceServer.builder(it).createIceServer() }
                }
            }
            else -> {
                lastActiveTurnBatch = emptyList()
                dynamicIceServers
            }
        }
    }

    fun rejectOrHangup() {
        val snap = callSnapshot
        val cid = snap.callId
        if (cid == null) {
            cleanupCall()
            notifyEvent("call")
            return
        }
        rememberEndedCall(cid)
        if (cid.startsWith("diag:")) {
            send("diag.call_end", JSONObject().put("call_id", cid))
            cleanupCall()
            notifyEvent("call")
            return
        }
        val isConnecting = snap.state == "connecting"
        val isRinging = snap.state == "ringing"
        val isIncomingReject = isRinging || (isConnecting && snap.direction == "incoming")
        if (isIncomingReject) lastRejectedCallId = cid
        if (isConnecting) {
            send("call.preconnect_cancel", JSONObject().put("call_id", cid))
        }
        send(if (isIncomingReject) "call.reject" else "call.hangup", JSONObject().put("call_id", cid))
        val dur = if (snap.connectedAtMs > 0L) ((System.currentTimeMillis() - snap.connectedAtMs) / 1000L).toInt() else 0
        val started = if (snap.startedAtMs > 0L) snap.startedAtMs else (System.currentTimeMillis() - dur * 1000L)
        scope.launch {
            db.upsertCall(JSONObject().apply {
                put("call_id", cid)
                put("direction", snap.direction.ifBlank { "incoming" })
                put("sim_slot", snap.simSlot)
                put("remote_number", snap.number)
                if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
                put("status", if (isIncomingReject) "rejected" else "ended")
                put("started_at", started)
                put("duration_sec", dur)
            })
            notifyEvent("calls")
        }
        cleanupCall()
        notifyEvent("call")
    }

    fun setMuted(muted: Boolean) {
        val snap = updateCallState { it.copy(muted = muted) }
        webRtc.setMuted(muted)
        snap.callId?.let { send("call.mute", JSONObject().put("call_id", it).put("muted", muted)) }
        if (snap.state != "idle" && snap.state != "ringing") updateServiceNotif("")
        notifyEvent("call")
    }

    fun cycleAudioRoute() = webRtc.cycleAudioRoute()
    fun currentAudioRoute(): AudioRoute = webRtc.currentRoute
    fun currentAudioDeviceName(): String? = webRtc.currentDeviceName
    fun isBluetoothHeadsetActive(): Boolean = webRtc.isBluetoothActive
    fun previewHeadset(): Pair<Boolean, String>? = webRtc.previewHeadset()

    fun setHold(held: Boolean) {
        val snap = callSnapshot
        val cid = snap.callId ?: return
        if (cid.startsWith("diag:")) return
        if (snap.state != "active" && snap.state != "holding") return
        send("call.hold", JSONObject().put("call_id", cid).put("held", held))
    }

    fun setPhoneMicMuted(muted: Boolean) {
        val snap = updateCallState { it.copy(redmiMicMuted = muted) }
        snap.callId?.let { send("call.mute_phone_mic", JSONObject().put("call_id", it).put("muted", muted)) }
    }

    fun sendDtmf(digit: String) {
        activeCallId?.let { send("call.dtmf", JSONObject().put("call_id", it).put("digit", digit)) }
    }

    fun sendSms(address: String, body: String, simSlot: Int) {
        val cleanAddr = ClientLogic.normalizeSmsAddress(address)
        if (cleanAddr.isEmpty()) return
        val extId = "client:${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        scope.launch {
            db.upsertSms(JSONObject().apply {
                put("external_id", extId)
                put("direction", "outgoing")
                put("sim_slot", simSlot)
                put("address", cleanAddr)
                put("body", body)
                put("status", "sending")
                put("ts", now)
            }, isRead = 1)
            notifyEvent("sms")
            val sent = connected && phoneOnline && send("sms.send", JSONObject().apply {
                put("external_id", extId)
                put("sim_slot", simSlot)
                put("address", cleanAddr)
                put("body", body)
            })
            if (!sent) {
                db.updateSmsStatus(extId, "failed")
                notifyEvent("sms")
            }
        }
    }

    fun sendUssd(code: String, simSlot: Int): Boolean {
        val clean = ClientLogic.normalizeDialNumber(code)
        if (clean.isEmpty() || !connected || !phoneOnline) return false
        val rid = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        pendingUssdMeta[rid] = simSlot to clean
        val sent = send("ussd.send", JSONObject().apply {
            put("request_id", rid)
            put("sim_slot", simSlot)
            put("code", clean)
        })
        if (!sent) {
            pendingUssdMeta.remove(rid)
            return false
        }
        scope.launch { upsertUssdRow(rid, simSlot, clean, "pending", "", now) }
        val timeoutJob = scope.launch {
            delay(35_000L)
            pendingUssdTimeouts.remove(rid)
            val meta = pendingUssdMeta.remove(rid) ?: return@launch
            upsertUssdRow(rid, meta.first, meta.second, "timeout", "", System.currentTimeMillis())
            pendingUssdResults.add(JSONObject().apply {
                put("code", meta.second)
                put("sim_slot", meta.first)
                put("status", "failed")
                put("response", "USSD timeout (35s)")
            })
            notifyEvent("ussd")
        }
        pendingUssdTimeouts[rid] = timeoutJob
        return true
    }

    private fun hasLocalSyncedData(): Boolean {
        if (cachedHasLocalData) return true
        val has = runCatching { db.hasAnySyncedData() }.getOrDefault(false)
        if (has) cachedHasLocalData = true
        return has
    }

    private fun sendSyncRequest(forceFull: Boolean = false): Boolean {
        val lite = ClientLogic.shouldUseLiteSync(
            mode = activeMode,
            hasFullSyncInSession = hasCompletedFullSync,
            hasLocalSyncedData = hasLocalSyncedData(),
            isManualSync = forceFull
        )
        val payload = JSONObject().put("sms_ack_v", 1)
        if (lite) payload.put("lite", true)
        return send("sync.request", payload)
    }

    fun requestSync() { sendSyncRequest(forceFull = true) }

    fun upsertContactOnServer(name: String, phone: String, contactId: String? = null) {
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        if (cleanName.isEmpty() || cleanPhone.isEmpty()) return
        send("contact.upsert", JSONObject().apply {
            put("display_name", cleanName)
            put("phone", cleanPhone)
            if (!contactId.isNullOrBlank() && !contactId.startsWith("local:")) {
                put("contact_id", contactId)
            }
        })
    }

    fun markSmsRead(ids: List<String>, simSlot: Int, address: String, upToTs: Long) {
        if (ids.isEmpty() && upToTs <= 0L) return
        val arr = org.json.JSONArray()
        for (id in ids) arr.put(id)
        val payload = JSONObject().apply {
            put("ids", arr)
            put("sim_slot", simSlot)
            put("address", address)
            put("up_to_ts", upToTs)
        }
        val sent = connected && phoneOnline && send("sms.mark_read", payload)
        if (!sent) {
            scope.launch { db.enqueuePendingSmsRead(ids, simSlot, address, upToTs) }
        }
    }

    fun deleteSmsThreadsBatch(threads: List<Pair<Int, String>>) {
        if (threads.isEmpty()) return
        val copy = threads.toList()
        scope.launch {
            db.deleteSmsThreadsBatch(copy)
            for ((slot, addr) in copy) {
                ClientNotifications.cancelSms(this@ClientService, slot, addr)
            }
            notifyEvent("sms")
        }
    }

    fun markSmsThreadsReadBatch(threads: List<Pair<Int, String>>) {
        if (threads.isEmpty()) return
        val copy = threads.toList()
        scope.launch {
            val results = db.markSmsThreadsReadBatch(copy)
            for ((slot, addr) in copy) {
                ClientNotifications.cancelSms(this@ClientService, slot, addr)
            }
            for (r in results) {
                markSmsRead(r.ids, r.simSlot, r.address, r.upToTs)
            }
            notifyEvent("sms")
        }
    }

    fun deleteCallsBatch(callIds: List<String>) {
        val unique = callIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return
        scope.launch {
            db.deleteCallsBatch(unique)
            notifyEvent("calls")
        }
    }

    fun deleteContactsBatch(contactIds: List<String>) {
        val unique = contactIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return
        scope.launch {
            db.deleteContactsBatch(unique)
            if (connected && phoneOnline) {
                for (cid in unique) {
                    if (!cid.startsWith("local:")) {
                        send("contact.delete", JSONObject().put("contact_id", cid))
                    }
                }
            }
            notifyEvent("contacts")
        }
    }

    private fun flushPendingSmsReadsAsync() {
        scope.launch {
            val pending = runCatching { db.listPendingSmsReads() }.getOrDefault(emptyList())
            for (item in pending) {
                if (!connected || !phoneOnline) break
                val arr = JSONArray()
                for (id in item.ids) arr.put(id)
                val ok = send("sms.mark_read", JSONObject().apply {
                    put("ids", arr)
                    put("sim_slot", item.simSlot)
                    put("address", item.address)
                    put("up_to_ts", item.upToTs)
                })
                if (ok) {
                    db.deletePendingSmsRead(item.simSlot, item.threadKey, upToTs = item.upToTs)
                }
            }
        }
    }

    fun requestServerGithubUpdate(url: String, sha256: String?): Boolean {
        val serverVer = lastTelemetry?.optString("app_version")?.trim()
        val normalizedUrl = ClientLogic.normalizeServerGithubOtaUrl(url, serverVer)
        val payload = JSONObject().put("url", normalizedUrl)
        if (!sha256.isNullOrBlank()) payload.put("sha256", sha256)
        return send("ota.install_github", payload)
    }

    fun updateRoutingMode(mode: String) {
        prefs.routingMode = mode
        send("settings.updated", JSONObject().put("routing_mode", mode))
    }

    fun updateServerChargeLimit(enabled: Boolean): Boolean {
        if (!send("settings.updated", JSONObject().put("charge_limit_enabled", enabled))) return false
        pendingChargeLimitAction = true
        chargeLimitTimeoutJob?.cancel()
        chargeLimitTimeoutJob = scope.launch {
            delay(10_000L)
            if (pendingChargeLimitAction) {
                pendingChargeLimitAction = false
                lastServerActionNotice = getString(R.string.toast_server_setting_timeout)
                notifyEvent("telemetry")
                notifyEvent("server_action")
            }
        }
        return true
    }

    fun updateServerOemKiller(disabled: Boolean): Boolean {
        if (!send("settings.updated", JSONObject().put("oem_killer_disabled", disabled))) return false
        pendingOemKillerAction = true
        oemKillerTimeoutJob?.cancel()
        oemKillerTimeoutJob = scope.launch {
            delay(10_000L)
            if (pendingOemKillerAction) {
                pendingOemKillerAction = false
                lastServerActionNotice = getString(R.string.toast_server_setting_timeout)
                notifyEvent("telemetry")
                notifyEvent("server_action")
            }
        }
        return true
    }

    fun execRemoteShell(command: String, useRoot: Boolean, timeoutSec: Int = 30): String? {
        val clean = command.trim()
        if (clean.isEmpty()) return null
        val execId = UUID.randomUUID().toString()
        val ok = send("shell.exec", JSONObject().apply {
            put("exec_id", execId)
            put("cmd", clean)
            put("root", useRoot)
            put("timeout_sec", timeoutSec)
        })
        return if (ok) execId else null
    }

    fun killRemoteShell(execId: String): Boolean =
        send("shell.kill", JSONObject().put("exec_id", execId))

    fun restartServerTailscale(): Boolean {
        val ok = send("server.restart_tailscale", JSONObject())
        if (ok) {
            pendingActionType = "restart_tailscale"
            pendingActionSinceMs = monoMs()
            sawDisconnectAfterAction = false
        }
        return ok
    }

    fun restartServerService(): Boolean {
        val ok = send("server.restart_service", JSONObject())
        if (ok) {
            pendingActionType = "restart_service"
            pendingActionSinceMs = monoMs()
            uptimeBeforeRebootSec = lastTelemetry?.optLong("service_uptime_sec", -1L) ?: -1L
            sawDisconnectAfterAction = false
        }
        return ok
    }

    private fun buildProfilesSyncPayload(norm: List<TransportProfile>): JSONObject {
        val arr = JSONArray()
        norm.forEach { arr.put(it.toJson(includeServerSecrets = true)) }
        return JSONObject().apply {
            put("profiles", arr)
            put("turn_profiles", JSONArray(TurnProfile.encodeList(prefs.getTurnProfiles())))
            if (prefs.hasFreshCachedCfTurn()) {
                runCatching { JSONArray(prefs.cfIceServersJson) }.getOrNull()?.let { put("cf_ice_servers", it) }
            }
        }
    }

    /** Persists profile edits (e.g. toggling an inactive channel) and syncs to Server without disconnecting or switching. */
    fun updateProfilesInPlace(profiles: List<TransportProfile>) {
        val norm = TransportProfile.normalizeOrder(profiles)
        prefs.saveTransportProfiles(norm)
        if (connected && phoneOnline) {
            send("profiles.sync", buildProfilesSyncPayload(norm))
        } else {
            pendingProfileSyncOnOnline = true
        }
        notifyEvent("profiles")
    }

    fun pushProfilesToServer(profiles: List<TransportProfile>): Boolean {
        val norm = TransportProfile.normalizeOrder(profiles)
        prefs.saveTransportProfiles(norm)
        failoverController.reset()
        ClientNotifications.cancelFailoverNotice(this)
        probeAllChannelsAsync(force = false)
        notifyEvent("profiles")
        return send("profiles.sync", buildProfilesSyncPayload(norm))
    }

    fun provisionTransportOnServer(type: String, payload: JSONObject): Boolean {
        val body = JSONObject(payload.toString()).put("type", type)
        return send("profile.provision", body)
    }

    fun startDiagIncomingSms(simSlot: Int, address: String, body: String): Boolean {
        if (!connected || !phoneOnline) return false
        return send("diag.sms_incoming", JSONObject().apply {
            put("sim_slot", simSlot)
            put("address", address)
            put("body", body)
        })
    }

    fun requestDiagSmsCheck(): Boolean {
        if (!connected || !phoneOnline) return false
        val reqId = UUID.randomUUID().toString()
        val ok = send("diag.sms_check", JSONObject().put("request_id", reqId))
        if (!ok) return false
        diagSmsTimeoutJob?.cancel()
        diagSmsTimeoutJob = scope.launch {
            delay(10_000L)
            lastDiagSmsStatusRef.set(JSONObject().apply {
                put("ok", false)
                put("timeout", true)
            })
            notifyEvent("diag_sms")
        }
        return true
    }

    private fun recordChannelProbe(type: String, result: ChannelProbeResult) {
        channelProbes[type] = result
        notifyEvent("profiles")
    }

    fun probeAllChannelsAsync(force: Boolean = false) {
        val now = monoMs()
        if (!force && lastAllChannelsProbeMonoMs > 0L && now - lastAllChannelsProbeMonoMs < 60_000L) return
        lastAllChannelsProbeMonoMs = now
        val configured = prefs.getTransportProfiles().filter { it.isValidForClient() }
        val configuredTypes = configured.map { it.type }.toSet()
        for (k in channelProbes.keys.toList()) {
            if (k !in configuredTypes) channelProbes.remove(k)
        }
        for (prof in configured) {
            val isActiveOnline = prof.type == activeMode && connected && phoneOnline
            if (isActiveOnline) {
                val probeId = UUID.randomUUID().toString().take(8)
                val started = monoMs()
                pendingPingProbes[probeId] = prof.type to started
                val sent = send("ping", JSONObject().put("probe_id", probeId))
                if (sent) {
                    scope.launch {
                        delay(4_500L)
                        if (pendingPingProbes.remove(probeId) != null && activeMode == prof.type && connected && phoneOnline) {
                            recordChannelProbe(prof.type, ChannelProbeResult(false, -1L, "timeout"))
                        }
                    }
                    continue
                } else {
                    pendingPingProbes.remove(probeId)
                }
            }
            scope.launch {
                val res = probeSingleProfile(prof)
                recordChannelProbe(prof.type, res)
            }
        }
        notifyEvent("profiles")
    }

    private fun probeSingleProfile(prof: TransportProfile): ChannelProbeResult = when (prof.type) {
        "cf", "vps" -> {
            val res = ChannelProbes.probeRelayStatus(prof.addr, prof.relayClientToken)
            if (res.authOk == false) {
                putChannelCooldown(prof.type, res.detail)
            }
            res
        }
        "mqtt" -> {
            val m = ru.gsmbridge.shared.MqttBrokerProbe.probe(prof.mqttBrokerUrl)
            ChannelProbeResult(m.ok, m.rttMs, m.detail)
        }
        "p2p" -> {
            if (!refreshLocalTailscaleVpnActive()) {
                ChannelProbeResult(false, -1L, "vpn_off", serverListening = false)
            } else {
                ChannelProbes.probeTailscaleTcp(prof.addr.ifBlank { prefs.redmiAddr }, prof.p2pPort)
            }
        }
        else -> ChannelProbeResult(false, -1L, "unknown")
    }

    /** Option E Smart Auto-Priority: probes enabled channels, ranks by reachability + voice/TURN + RTT + drops + network memory. */
    fun evaluateAutoPriorityAsync(forceProbe: Boolean = true, forceSwitchIfBetter: Boolean = false) {
        if (!prefs.autoPriorityEnabled || stoppedByUser || !prefs.clientEnabled) return
        if (callSnapshot.state != "idle" || isSwitchInProgress() || isServerUpdating()) return
        if (autoPriorityJob?.isActive == true) return
        lastAutoPriorityPeriodicMonoMs = monoMs()
        autoPriorityJob = scope.launch {
            if (forceProbe) {
                val configured = prefs.getTransportProfiles().filter { it.enabled && it.isValidForClient() }
                if (configured.size <= 1) return@launch
                val probeNow = monoMs()
                val jobs = configured.map { prof ->
                    scope.launch {
                        val res = if (prof.type == activeMode && connected && phoneOnline) {
                            channelProbes[prof.type]?.takeIf {
                                it.ok && it.rttMs > 0L && (probeNow - it.checkedAtMonoMs) < 30_000L
                            } ?: probeSingleProfile(prof)
                        } else {
                            probeSingleProfile(prof)
                        }
                        recordChannelProbe(prof.type, res)
                    }
                }
                withTimeoutOrNull(4_000L) { jobs.forEach { it.join() } }
                jobs.forEach { if (it.isActive) it.cancel() }
            }
            if (!prefs.autoPriorityEnabled || stoppedByUser || !prefs.clientEnabled) return@launch
            if (callSnapshot.state != "idle" || isSwitchInProgress() || isServerUpdating()) return@launch
            val currentProfiles = prefs.getTransportProfiles()
            val decision = ClientLogic.evaluateAutoPriority(
                profiles = currentProfiles,
                probes = channelProbes.toMap(),
                activeMode = activeMode,
                phoneOnline = phoneOnline,
                cfHasTurn = prefs.hasEnabledTurnForChannel("cf", cfDynamicHasTurn),
                recentDropsByType = snapshotRecentDropCounts(),
                preferredTypeForNetwork = preferredTypeForCurrentNetwork(),
                forceSwitchIfBetter = forceSwitchIfBetter,
                mqttHasTurn = prefs.hasEnabledTurnForChannel("mqtt", cfDynamicHasTurn),
                cooldownTypes = activeCooldownTypes(),
                serverChannelHealth = serverChannelHealth.toMap()
            )
            val orderChanged = decision.orderedProfiles.map { it.id to it.priority } != currentProfiles.map { it.id to it.priority }
            val target = decision.shouldSwitchTo
            if (target != null && target.type != activeMode) {
                log("Auto-priority switching -> ${target.displayTitle()}")
                failoverController.reset()
                ClientNotifications.cancelFailoverNotice(this@ClientService)
                if (connected && phoneOnline) {
                    requestManagedSwitch(target, decision.orderedProfiles, pinToTop = true)
                } else {
                    prefs.saveTransportProfiles(decision.orderedProfiles)
                    pendingProfileSyncOnOnline = true
                    prefs.applyProfile(target)
                    connect()
                    notifyEvent("profiles")
                }
            } else if (orderChanged) {
                failoverController.reset()
                ClientNotifications.cancelFailoverNotice(this@ClientService)
                if (connected && phoneOnline) {
                    pushProfilesToServer(decision.orderedProfiles)
                } else {
                    prefs.saveTransportProfiles(decision.orderedProfiles)
                    pendingProfileSyncOnOnline = true
                }
                notifyEvent("profiles")
            }
        }
    }

    private fun checkPendingServerActionOnTelemetry(t: JSONObject) {
        val act = pendingActionType
        if (act.isEmpty()) return
        val ageMs = monoMs() - pendingActionSinceMs
        if (ageMs > 180_000L) {
            pendingActionType = ""
            return
        }
        when (act) {
            "restart_tailscale" -> if (sawDisconnectAfterAction) {
                pendingActionType = ""
                sawDisconnectAfterAction = false
                lastServerActionNotice = getString(R.string.toast_tailscale_restarted_ok, "")
                notifyEvent("server_action")
            }
            "restart_service" -> {
                val newSvcUp = t.optLong("service_uptime_sec", -1L)
                if (ClientLogic.isServiceRestartObserved(uptimeBeforeRebootSec, newSvcUp, sawDisconnectAfterAction)) {
                    pendingActionType = ""
                    sawDisconnectAfterAction = false
                    lastServerActionNotice = getString(R.string.toast_server_rebooted_ok)
                    notifyEvent("server_action")
                }
            }
        }
    }

    private fun reEnableOnlyRollbackInPrefs(rollback: TransportProfile) {
        val latest = prefs.getTransportProfiles()
        val cur = latest.firstOrNull { it.id == rollback.id } ?: return
        if (!cur.enabled) {
            val restored = latest.map { if (it.id == rollback.id) it.copy(enabled = true) else it }
            updateProfilesInPlace(restored)
        }
    }

    private fun handleSwitchFailure(
        failedTarget: TransportProfile?,
        rollback: TransportProfile?,
        finalNotice: String,
        reconnectRollback: Boolean
    ) {
        managedSwitchJob?.cancel()
        managedSwitchJob = null
        val toCommit = pendingSwitchProfilesToCommit
        val tried = if (failedTarget != null) pendingSwitchTriedIds + failedTarget.id else pendingSwitchTriedIds
        val pinTop = pendingSwitchPinToTop
        val wasManual = pendingSwitchManual
        val disablingRollback = rollback != null && (
            toCommit?.firstOrNull { it.id == rollback.id }?.enabled == false ||
                prefs.getTransportProfiles().firstOrNull { it.id == rollback.id }?.enabled == false
            )
        if (rollback != null && disablingRollback && !reconnectRollback && connected && phoneOnline) {
            val latestById = prefs.getTransportProfiles().associateBy { it.id }
            val baseList = (toCommit ?: prefs.getTransportProfiles()).map { p ->
                if (p.id == rollback.id) p.copy(enabled = false)
                else latestById[p.id]?.let { p.copy(enabled = it.enabled) } ?: p
            }
            val skipped = currentSkippedTypes()
            val cooldowns = activeCooldownTypes()
            val nextFallback = baseList
                .filter {
                    it.enabled && it.isValidForClient() && it.id != rollback.id &&
                        it.id !in tried && it.type !in skipped && it.type !in cooldowns
                }
                .minByOrNull { it.priority }
                ?: baseList
                    .filter {
                        it.enabled && it.isValidForClient() && it.id != rollback.id &&
                            it.id !in tried && it.type !in skipped
                    }
                    .minByOrNull { it.priority }
            if (nextFallback != null && requestManagedSwitchInternal(
                    target = nextFallback,
                    profilesToCommit = baseList,
                    pinToTop = pinTop,
                    rollbackOverride = rollback,
                    triedIds = tried + nextFallback.id,
                    manualSwitch = wasManual
                )
            ) {
                log("Switch fallback: ${failedTarget?.displayTitle() ?: "?"} failed -> trying ${nextFallback.displayTitle()}")
                return
            }
        }
        clearPendingSwitch()
        if (rollback != null) {
            reEnableOnlyRollbackInPrefs(rollback)
            if (reconnectRollback) {
                prefs.applyProfile(rollback)
                connect()
            }
        }
        if (wasManual) emitSwitchNotice(finalNotice)
        notifyEvent("connection")
        notifyEvent("profiles")
    }

    /**
     * Managed single-active transport switch: asks Tone Server to move to [target] and waits up to 6s
     * (with retries at 1.5s & 3.5s) for `transport.switching` ACK before dropping the live connection.
     * Commits optional [profilesToCommit] only once [target] reaches `phoneOnline`.
     */
    fun requestManagedSwitch(
        target: TransportProfile,
        profilesToCommit: List<TransportProfile>? = null,
        pinToTop: Boolean = true,
        manualSwitch: Boolean = false
    ): Boolean = requestManagedSwitchInternal(
        target = target,
        profilesToCommit = profilesToCommit,
        pinToTop = pinToTop,
        rollbackOverride = null,
        triedIds = setOf(target.id),
        manualSwitch = manualSwitch
    )

    private fun requestManagedSwitchInternal(
        target: TransportProfile,
        profilesToCommit: List<TransportProfile>?,
        pinToTop: Boolean,
        rollbackOverride: TransportProfile?,
        triedIds: Set<String>,
        manualSwitch: Boolean = false
    ): Boolean {
        val currentProfiles = prefs.getTransportProfiles()
        val previous = rollbackOverride
            ?: currentProfiles.firstOrNull { it.id == activeProfileId }
            ?: currentProfiles.firstOrNull { it.type == activeMode }
        if (pinToTop) {
            failoverController.reset()
            ClientNotifications.cancelFailoverNotice(this)
        }
        if (!connected || !phoneOnline) {
            if (profilesToCommit != null) {
                prefs.saveTransportProfiles(TransportProfile.normalizeOrder(profilesToCommit))
                pendingProfileSyncOnOnline = true
            }
            prefs.applyProfile(target)
            connect()
            notifyEvent("connection")
            return true
        }
        pendingSwitchRollbackProfile = previous
        pendingSwitchTargetProfile = target
        pendingSwitchTargetType = target.type
        pendingSwitchPinToTop = pinToTop
        pendingSwitchProfilesOverride = profilesToCommit
        pendingSwitchProfilesToCommit = profilesToCommit
        pendingSwitchTriedIds = triedIds
        pendingSwitchAcked = false
        pendingSwitchManual = manualSwitch
        p2pProbeWakeRequested = false
        val switchPayload = JSONObject().apply {
            put("profile_id", target.id)
            put("profile", target.toJson(includeServerSecrets = true))
        }
        val sent = send("transport.switch", switchPayload)
        if (!sent) {
            clearPendingSwitch()
            return false
        }
        log("Requesting managed switch -> ${target.displayTitle()}...")
        notifyEvent("connection")
        managedSwitchJob?.cancel()
        managedSwitchJob = scope.launch {
            delay(1_500L)
            if (!pendingSwitchAcked && pendingSwitchTargetProfile?.id == target.id && connected && phoneOnline) {
                log("Retrying transport.switch -> ${target.displayTitle()}...")
                send("transport.switch", switchPayload)
            }
            delay(2_000L)
            if (!pendingSwitchAcked && pendingSwitchTargetProfile?.id == target.id && connected && phoneOnline) {
                log("Retrying transport.switch -> ${target.displayTitle()}...")
                send("transport.switch", switchPayload)
            }
            delay(2_500L)
            if (!pendingSwitchAcked && pendingSwitchTargetProfile?.id == target.id) {
                val stayLabel = previous?.displayTitle() ?: activeMode.uppercase()
                log("Server did not ACK switch to ${target.displayTitle()} within 6s — staying on $stayLabel")
                handleSwitchFailure(
                    failedTarget = target,
                    rollback = previous,
                    finalNotice = getString(R.string.toast_switch_ack_timeout, stayLabel),
                    reconnectRollback = false
                )
            }
        }
        return true
    }

    private fun parseIceServers(arr: JSONArray) {
        val out = SharedHelpers.parseIceServers(arr)
        if (out.isNotEmpty()) {
            dynamicIceServers = out
            dynamicIceUpdatedMonoMs = monoMs()
            val hasTurn = hasTurnServer(out)
            if (activeMode == "cf") {
                cfDynamicHasTurn = hasTurn
                if (hasTurn) {
                    cachedCfTurnIce = out
                    prefs.cfIceServersJson = arr.toString()
                    prefs.cfIceUpdatedAtMs = System.currentTimeMillis()
                    lastBgCfIceRefreshMonoMs = monoMs()
                }
            } else if (activeMode == "vps") {
                vpsDynamicHasTurn = hasTurn
            }
            pendingRelayIceDeferred?.complete(hasTurn)
            if (phoneOnline) {
                val curKey = activeProfileId.ifBlank { activeMode }
                evaluateNoTurnSwitchAlert(switched = (lastSwitchedChannelKey == curKey))
            }
        }
    }

    private fun evaluateNoTurnSwitchAlert(switched: Boolean) {
        val mode = activeMode
        val curKey = activeProfileId.ifBlank { mode }
        val hasTurn = when (mode) {
            "cf", "mqtt" -> prefs.hasEnabledTurnForChannel(mode, cfDynamicHasTurn)
            "vps" -> vpsDynamicHasTurn == true
            else -> true
        }
        val dynKnown = when (mode) {
            "cf" -> cfDynamicHasTurn
            "vps" -> vpsDynamicHasTurn
            else -> null
        }
        if (!ClientLogic.isChannelWithoutTurn(mode, hasTurn, dynKnown)) {
            lastNoTurnNotifiedChannelKey = null
            ClientNotifications.cancelFailoverNotice(this)
            return
        }
        if (ClientLogic.shouldShowNoTurnSwitchAlert(
                switched = switched,
                newChannelType = mode,
                newChannelId = curKey,
                hasEnabledTurn = hasTurn,
                dynamicTurnKnown = dynKnown,
                alreadyNotifiedChannelId = lastNoTurnNotifiedChannelKey
            )
        ) {
            lastNoTurnNotifiedChannelKey = curKey
            val title = TransportProfile.shortTitle(mode)
            ClientNotifications.showFailoverNotice(
                this,
                getString(R.string.notif_switch_no_turn_title),
                getString(R.string.notif_switch_no_turn_body, title)
            )
            emitSwitchNotice(getString(R.string.toast_switch_no_turn, title))
        }
    }

    private fun cleanupCall() {
        callStartJob?.cancel()
        callStartJob = null
        preConnectRecoveryJob?.cancel()
        preConnectRecoveryJob = null
        preConnectJob?.cancel()
        preConnectJob = null
        stopRinging()
        ClientNotifications.cancelCall(this)
        webRtc.close()
        webRtcStartedForCallId = null
        webrtcInitiatedByThisClient = false
        iceRestartCallId = null
        iceRestartCount = 0
        answerReceivedForCallId = null
        activeOfferSeq = 0L
        activeCallTurnBatch = 0
        activePreConnectOfferMeta = null
        lastActiveTurnBatch = emptyList()
        lastTurnUsageNotifyMonoMs = 0L
        if (callHadCustomTurnUsage) {
            callHadCustomTurnUsage = false
            notifyEvent("turn_usage")
        }
        callConnectingHint = ""
        cfCallSetupFreezeUntilMonoMs = 0L
        updateCallState { CallSnapshot() }
        lastMetricsSnapshot = null
        lastStatsText = ""
        if (!stoppedByUser) {
            startForegroundSafe(currentServiceStatusText(), withMicrophone = false)
        }
    }

    private fun startRinging() {
        synchronized(ringLock) {
            stopRingingLocked()
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager
            val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
            val nm = getSystemService(NotificationManager::class.java)
            val dndSilenced = when (nm?.currentInterruptionFilter) {
                NotificationManager.INTERRUPTION_FILTER_NONE,
                NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
                NotificationManager.INTERRUPTION_FILTER_PRIORITY -> {
                    val policy = runCatching { nm.notificationPolicy }.getOrNull()
                    val callsAllowedForAny = policy != null &&
                        (policy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_CALLS) != 0 &&
                        policy.priorityCallSenders == NotificationManager.Policy.PRIORITY_SENDERS_ANY
                    !callsAllowedForAny
                }
                else -> false
            }
            val (playSound, doVibrate) = ClientLogic.shouldRingAndVibrate(
                soundEnabled = prefs.callSoundEnabled,
                vibrateEnabled = prefs.callVibrateEnabled,
                ringerMode = ringerMode,
                dndSilenced = dndSilenced
            )
            if (playSound) {
                runCatching {
                    val primaryUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    val fallbackUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    val rt = primaryUri?.let { RingtoneManager.getRingtone(this, it) }
                        ?: fallbackUri?.let { RingtoneManager.getRingtone(this, it) }
                    ringtone = rt?.apply {
                        isLooping = true
                        audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                        play()
                    }
                }
            }
            if (doVibrate) {
                runCatching {
                    vibrator = if (Build.VERSION.SDK_INT >= 31) {
                        (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                    } else {
                        @Suppress("DEPRECATION")
                        getSystemService(VIBRATOR_SERVICE) as Vibrator
                    }
                    val effect = VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0)
                    if (Build.VERSION.SDK_INT >= 33) {
                        val attrs = VibrationAttributes.Builder()
                            .setUsage(VibrationAttributes.USAGE_RINGTONE)
                            .build()
                        vibrator?.vibrate(effect, attrs)
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator?.vibrate(effect)
                    }
                }
            }
        }
    }

    private fun stopRinging() { synchronized(ringLock) { stopRingingLocked() } }

    private fun stopRingingLocked() {
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { vibrator?.cancel() }
    }

    private fun openCallScreen(incoming: Boolean) {
        if (incoming) {
            ClientNotifications.showIncomingCall(this, prefs, callSnapshot)
        }
        updateServiceNotif("")
        // Launches immediately when app is foreground, screen locked, or SYSTEM_ALERT_WINDOW is granted.
        runCatching { startActivity(openCallIntent(this)) }
    }

    private fun startOfflineWatchdog() {
        offlineWatchJob?.cancel()
        offlineWatchJob = scope.launch {
            while (true) {
                delay(3_000)
                if (!stoppedByUser && prefs.clientEnabled) {
                    val nowMono = monoMs()
                    val nowWall = System.currentTimeMillis()
                    if (!phoneOnline && offlineSinceMs == 0L) offlineSinceMs = nowMono
                    if (serverUpdatingUntilMs > 0L && nowWall >= serverUpdatingUntilMs) {
                        finishServerOtaTimeout()
                    }
                    if (!phoneOnline && offlineSinceMs > 0L && nowMono - offlineSinceMs >= 10_000L &&
                        callSnapshot.state == "ringing"
                    ) {
                        log("Disconnected while ringing >10s — clearing stale ringing call")
                        callSnapshot.callId?.let { rememberEndedCall(it) }
                        cleanupCall()
                        notifyEvent("call")
                    }
                    val mode = activeMode
                    if (mode == "mqtt" && connected && !phoneOnline) {
                        // Discovery beacon with backoff (3s -> 10s -> 30s) + stepped fallback broker backoff (15s -> 5m).
                        if (mqttWaitingSinceMonoMs == 0L) mqttWaitingSinceMonoMs = nowMono
                        val waitElapsed = (nowMono - mqttWaitingSinceMonoMs).coerceAtLeast(0L)
                        val beaconIntervalMs = when {
                            waitElapsed < 30_000L -> 3_000L
                            waitElapsed < 120_000L -> 10_000L
                            else -> 30_000L
                        }
                        if (lastMqttBeaconMonoMs == 0L || nowMono - lastMqttBeaconMonoMs >= beaconIntervalMs) {
                            lastMqttBeaconMonoMs = nowMono
                            sendSyncRequest(forceFull = false)
                        }
                        val stepBackoffMs = (15_000L shl mqttBrokerStepCount.coerceAtMost(4)).coerceAtMost(300_000L)
                        if (waitElapsed >= 12_000L &&
                            (lastMqttBrokerStepMonoMs == 0L || nowMono - lastMqttBrokerStepMonoMs >= stepBackoffMs)
                        ) {
                            lastMqttBrokerStepMonoMs = nowMono
                            if (mqttClient?.stepFallbackBroker() == true) {
                                mqttBrokerStepCount = (mqttBrokerStepCount + 1).coerceAtMost(5)
                                mqttWaitingSinceMonoMs = 0L
                                lastMqttBeaconMonoMs = 0L
                                log("Tone Relay: stepping fallback broker (step=$mqttBrokerStepCount, waiting for server >12s)")
                            }
                        }
                    } else {
                        mqttWaitingSinceMonoMs = 0L
                        lastMqttBeaconMonoMs = 0L
                    }
                    if (mode == "cf" && connected && phoneOnline) {
                        maybeRotateCfSocket()
                    }
                    if (isRelayE2eMode(mode) && connected) {
                        if (!phoneOnline && (lastRelaySyncReqMonoMs == 0L || nowMono - lastRelaySyncReqMonoMs >= 6_000L)) {
                            lastRelaySyncReqMonoMs = nowMono
                            sendSyncRequest(forceFull = false)
                        }
                        if (lastIceRefreshMs == 0L) {
                            lastIceRefreshMs = nowMono
                        } else if (nowMono - lastIceRefreshMs >= 30 * 60_000L) {
                            lastIceRefreshMs = nowMono
                            sendRelayControl("relay.ice_request")
                        }
                    } else {
                        lastIceRefreshMs = 0L
                        lastRelaySyncReqMonoMs = 0L
                    }
                    val needsBgCfTurnRefresh = (mode == "cf" || (mode == "mqtt" && isCfBuiltInEnabledForChannel("mqtt"))) &&
                        connected && phoneOnline && callSnapshot.state == "idle"
                    if (needsBgCfTurnRefresh) {
                        val bgAge = if (lastBgCfIceRefreshMonoMs > 0L) (nowMono - lastBgCfIceRefreshMonoMs) else Long.MAX_VALUE
                        if (bgAge >= 4 * 3600_000L && (!prefs.hasFreshCachedCfTurn() || (nowWall - prefs.cfIceUpdatedAtMs) >= 4 * 3600_000L)) {
                            lastBgCfIceRefreshMonoMs = nowMono
                            scope.launch {
                                if (fetchCfIceServersHttpSuspend(force = false) == null && activeMode == "cf" && connected) {
                                    sendRelayControl("relay.ice_request")
                                }
                            }
                        }
                    }
                    when (
                        ClientLogic.evaluatePeerHeartbeat(
                            mode = mode,
                            connected = connected,
                            phoneOnline = phoneOnline,
                            lastSeenMonoMs = lastPeerSeenMonoMs,
                            lastPingSentMonoMs = lastPeerPingSentMonoMs,
                            nowMonoMs = nowMono
                        )
                    ) {
                        ClientLogic.PeerHeartbeatAction.SEND_PING -> {
                            lastPeerPingSentMonoMs = nowMono
                            send("ping", JSONObject())
                        }
                        ClientLogic.PeerHeartbeatAction.TIMEOUT -> {
                            val silenceSec = ((nowMono - lastPeerSeenMonoMs).coerceAtLeast(0L) / 1000L)
                            log("Server E2E heartbeat timeout (${mode.uppercase()}, ${silenceSec}s) — reconnecting")
                            lastPeerPingSentMonoMs = 0L
                            recordChannelDrop(mode)
                            applyPhoneOnline(false)
                            notifyEvent("connection")
                            if (isRelayE2eMode(mode) || mode == "p2p") {
                                synchronized(wsLock) { boundWs?.ws }?.cancel()
                            } else if (mode == "mqtt") {
                                sendSyncRequest(forceFull = false)
                            }
                        }
                        ClientLogic.PeerHeartbeatAction.NONE -> {}
                    }
                    val hasInFlight = if (mode == "mqtt") {
                        mqttClient?.hasActiveSocket() == true
                    } else {
                        synchronized(wsLock) { boundWs != null } || p2pResolveJob?.isActive == true
                    }
                    // Priority-ordered offline sweep paired with Server Offline Parallel Race:
                    // never forces back onto locally unavailable P2P (VPN off) and never overrides Auto-Priority mid-slot.
                    val enabledProfiles = prefs.getTransportProfiles().filter { it.enabled && it.isValidForClient() }
                    if (!phoneOnline && offlineSinceMs > 0L && !isSwitchInProgress() &&
                        callSnapshot.state == "idle" && enabledProfiles.size > 1
                    ) {
                        val skipped = currentSkippedTypes()
                        val cooldowns = activeCooldownTypes(nowMono)
                        val slotProfile = FailoverScheduler.selectClientOfflineSweepProfile(
                            enabledProfiles = enabledProfiles,
                            currentProfileId = activeProfileId,
                            attemptStartedMs = currentAttemptStartedMonoMs,
                            nowMs = nowMono,
                            skippedTypes = skipped,
                            cooldownTypes = cooldowns
                        )
                        if (slotProfile != null && slotProfile.id != activeProfileId) {
                            if (isRelayE2eMode(mode) && connected && !phoneOnline) {
                                log("Sweep leaving ${TransportProfile.shortTitle(mode)} (phone_online=false, ${(nowMono - currentAttemptStartedMonoMs) / 1000L}s) -> ${slotProfile.displayTitle()}")
                            } else {
                                log("Failover sweep -> ${slotProfile.displayTitle()}")
                            }
                            prefs.applyProfile(slotProfile)
                            connect()
                            notifyEvent("connection")
                        }
                    } else if (phoneOnline && callSnapshot.state == "idle" &&
                        !isSwitchInProgress() && enabledProfiles.size > 1
                    ) {
                        if (prefs.autoPriorityEnabled) {
                            if (lastAutoPriorityPeriodicMonoMs == 0L) {
                                lastAutoPriorityPeriodicMonoMs = nowMono
                            } else if ((nowMono - lastAutoPriorityPeriodicMonoMs) >= 300_000L) {
                                lastAutoPriorityPeriodicMonoMs = nowMono
                                evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = false)
                            }
                        } else {
                            lastAutoPriorityPeriodicMonoMs = 0L
                        }
                        val configuredProfiles = prefs.getTransportProfiles().filter { it.isValidForClient() }
                        for (decision in failoverController.onOnlineTick(enabledProfiles, activeProfileId, nowMono)) {
                            when (decision) {
                                is FailoverController.Decision.EnteredBackup -> {
                                    val configuredIdx = configuredProfiles.indexOfFirst { it.id == decision.backup.id }
                                    if (configuredIdx >= 1 && decision.backup.id != enabledProfiles.first().id) {
                                        lastSwitchedChannelKey = activeProfileId.ifBlank { activeMode }
                                        evaluateNoTurnSwitchAlert(switched = true)
                                    }
                                }
                                is FailoverController.Decision.AttemptFailback -> {
                                    val primaryProf = decision.primary
                                    val skipPrimary = primaryProf.type in activeCooldownTypes(nowMono) ||
                                        serverChannelHealth[primaryProf.type] == false
                                    if (!prefs.autoPriorityEnabled && !skipPrimary && failbackPreProbeJob?.isActive != true) {
                                        failbackPreProbeJob = scope.launch {
                                            val probe = probeSingleProfile(primaryProf)
                                            recordChannelProbe(primaryProf.type, probe)
                                            if (probe.ok && !stoppedByUser && prefs.clientEnabled && phoneOnline &&
                                                callSnapshot.state == "idle" && !isSwitchInProgress() &&
                                                activeProfileId != primaryProf.id
                                            ) {
                                                log("Auto-failback pre-probe OK (${probe.rttMs}ms) -> ${primaryProf.displayTitle()}")
                                                requestManagedSwitch(primaryProf)
                                            }
                                        }
                                    }
                                }
                                is FailoverController.Decision.RestoredPrimary -> {
                                    ClientNotifications.cancelFailoverNotice(this@ClientService)
                                }
                            }
                        }
                    }
                    val earlyBackoffMs = if (earlyConnectFails > 0) {
                        ClientLogic.backoffDelayMs(earlyConnectFails - 1).coerceAtMost(60_000L)
                    } else 0L
                    val canRetryEarlyConnect = earlyBackoffMs == 0L || (nowMono - lastEarlyConnectFailMonoMs) >= earlyBackoffMs
                    if (!connected && !hasInFlight && reconnectJob?.isActive != true && prefs.isConfigured() && canRetryEarlyConnect) {
                        connect(preservePendingSwitch = isSwitchInProgress())
                    }
                    if (!phoneOnline && offlineSinceMs > 0L) {
                        val offlineElapsedMs = (nowMono - offlineSinceMs).coerceAtLeast(0L)
                        if (offlineElapsedMs >= 5 * 60_000L && ClientLogic.shouldEmitAlert(lastOfflineAlertMs, nowMono, 30 * 60_000L)) {
                            lastOfflineAlertMs = nowMono
                            val hint = getString(if (mode == "p2p") R.string.alert_offline_hint_p2p else R.string.alert_offline_hint_net)
                            showHealthAlert(NOTIF_ALERT_OFFLINE, getString(R.string.alert_offline_title), hint)
                        }
                    }
                    maybeCheckUpdatesInBackground(nowWall, nowMono)
                }
            }
        }
    }

    private fun maybeCheckUpdatesInBackground(nowWallMs: Long, nowMonoMs: Long) {
        if (!prefs.autoUpdateEnabled) return
        if (nowWallMs - prefs.lastUpdateCheckMs < AppUpdater.AUTO_CHECK_INTERVAL_MS) return
        if (lastAutoUpdateAttemptMs > 0L && nowMonoMs - lastAutoUpdateAttemptMs < 30 * 60_000L) return
        if (!AppUpdater.checkInFlight.compareAndSet(false, true)) return
        lastAutoUpdateAttemptMs = nowMonoMs
        scope.launch {
            try {
                val info = runCatching { AppUpdater.fetchLatestRelease() }.getOrNull() ?: return@launch
                AppUpdater.latestRelease = info
                val clientVer = AppUpdater.installedVersionName(this@ClientService)
                val serverVer = lastTelemetry?.optString("app_version")?.takeIf { it.isNotBlank() }
                // Only cache the 12h check timestamp once the server version is also known.
                if (serverVer != null) prefs.lastUpdateCheckMs = System.currentTimeMillis()
                val targets = AppUpdater.evaluateTargets(info, clientVer, serverVer)
                AppUpdater.notifyUpdateAvailableIfNew(this@ClientService, prefs, info.tag, targets.clientNew, targets.serverNew)
                notifyEvent("update_available")
            } finally {
                AppUpdater.checkInFlight.set(false)
            }
        }
    }

    private fun checkHealthAlerts(t: JSONObject) {
        val now = monoMs()
        val pct = if (t.has("battery_pct")) t.optInt("battery_pct") else -1
        val charging = t.optBoolean("is_charging")
        if (charging) {
            lastBatteryAlertMs = 0L
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ALERT_BATTERY)
        } else if (ClientLogic.isLowBattery(pct, charging) && ClientLogic.shouldEmitAlert(lastBatteryAlertMs, now)) {
            lastBatteryAlertMs = now
            showHealthAlert(NOTIF_ALERT_BATTERY, getString(R.string.alert_battery_title, pct), getString(R.string.alert_battery_hint))
        }
        val temp = t.optDouble("battery_temp_c", 0.0)
        if (temp >= 42.0 && ClientLogic.shouldEmitAlert(lastTempAlertMs, now)) {
            lastTempAlertMs = now
            showHealthAlert(NOTIF_ALERT_TEMP, getString(R.string.alert_temp_title, temp), getString(R.string.alert_temp_hint))
        }
    }

    private fun showHealthAlert(id: Int, title: String, text: String) =
        ClientNotifications.showHealthAlert(this, id, title, text)

    private fun wakeClientTailscaleIfInstalled() {
        runCatching {
            sendBroadcast(
                Intent("com.tailscale.ipn.CONNECT_VPN")
                    .setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver")
            )
        }
    }

    private fun scheduleReconnect(immediate: Boolean = false) {
        if (!immediate && reconnectJob?.isActive == true) return
        reconnectJob?.cancel()
        val fastSwitchRetry = !immediate && activeMode == "p2p" &&
            (isSwitchInProgress() || pendingSwitchTargetProfile?.type == "p2p")
        val waitMs = when {
            immediate -> 500L
            fastSwitchRetry -> 800L
            else -> ClientLogic.backoffDelayMs(reconnectAttempts++)
        }
        reconnectJob = scope.launch {
            delay(waitMs)
            if (!stoppedByUser && prefs.clientEnabled && !connected) {
                if (activeMode == "mqtt" && mqttClient != null && isSwitchInProgress()) return@launch
                connect(preservePendingSwitch = isSwitchInProgress())
            }
        }
    }

    private fun currentServiceStatusText(): String {
        val chName = TransportProfile.shortTitle(activeMode)
        return when {
            phoneOnline -> {
                val t = lastTelemetry
                val pct = if (t != null && t.has("battery_pct")) t.optInt("battery_pct") else null
                val netType = t?.optString("net_type")?.trim().orEmpty()
                    .ifBlank { if (t?.optBoolean("wifi_connected") == true) "Wi-Fi" else "" }
                ClientLogic.formatOnlineNotification(
                    batteryPct = pct,
                    isCharging = t?.optBoolean("is_charging") == true,
                    onlineLabel = "🟢",
                    chargeLimitActive = t?.optBoolean("charge_limit_enabled") == true,
                    chargePaused = t?.optBoolean("charge_limit_paused") == true,
                    channelName = chName,
                    netType = netType
                )
            }
            connected && (isRelayE2eMode(activeMode) || activeMode == "mqtt") ->
                "🔴 $chName | ${getString(R.string.status_waiting_short)}"
            else -> "🔴 $chName | ${getString(R.string.status_offline_short)}"
        }
    }

    private fun buildServiceNotification(text: String): Notification {
        val snap = callSnapshot
        val hasLocalAudio = webrtcInitiatedByThisClient || snap.state == "connecting"
        val route = if (::webRtc.isInitialized) webRtc.currentRoute else AudioRoute.EARPIECE
        val bt = if (::webRtc.isInitialized) webRtc.isBluetoothActive else false
        return ClientNotifications.buildServiceNotification(
            context = this,
            prefs = prefs,
            snap = snap,
            fallbackText = text.ifBlank { currentServiceStatusText() },
            audioRoute = route,
            isBluetoothAudio = bt,
            hasLocalAudio = hasLocalAudio
        )
    }

    private fun applyPhoneOnline(online: Boolean) {
        val wasOnline = phoneOnline
        phoneOnline = online
        if (!online && pendingActionType.isNotEmpty()) {
            sawDisconnectAfterAction = true
        }
        if (online) {
            clearChannelCooldown(activeMode)
            reconnectAttempts = 0
            earlyConnectFails = 0
            lastEarlyConnectFailMonoMs = 0L
            relayFastSyncJob?.cancel()
            relayFastSyncJob = null
            mqttWaitingSinceMonoMs = 0L
            lastMqttBeaconMonoMs = 0L
            mqttBrokerStepCount = 0
            pendingPingProbes.clear()
            offlineSinceMs = 0L
            lastOfflineAlertMs = 0L
            lastPeerSeenMonoMs = monoMs()
            lastPeerPingSentMonoMs = 0L
            rememberBestChannelForCurrentNetwork(activeMode)
            val target = pendingSwitchTargetProfile
            val confirmedSwitch = target != null && activeProfileId == target.id
            if (confirmedSwitch) {
                managedSwitchJob?.cancel()
                managedSwitchJob = null
                val toCommit = pendingSwitchProfilesToCommit
                val prevRollback = pendingSwitchRollbackProfile
                clearPendingSwitch()
                if (toCommit != null) {
                    val latestById = prefs.getTransportProfiles().associateBy { it.id }
                    val mergedCommit = toCommit.map { p ->
                        if (p.id == target!!.id || p.id == prevRollback?.id) p
                        else latestById[p.id]?.let { p.copy(enabled = it.enabled) } ?: p
                    }
                    val mqttProf = mergedCommit.firstOrNull { it.type == "mqtt" }
                    if (mqttProf != null && prefs.mqttToken.isBlank() && mqttProf.e2eKey.isNotBlank()) {
                        prefs.mqttToken = mqttProf.e2eKey
                    }
                    pushProfilesToServer(mergedCommit)
                }
                send("transport.confirm", JSONObject().put("profile_id", activeProfileId))
                log("Transport switch confirmed ($activeProfileId)")
            } else if (pendingProfileSyncOnOnline) {
                pendingProfileSyncOnOnline = false
                pushProfilesToServer(prefs.getTransportProfiles())
            }
            val curChannelKey = activeProfileId.ifBlank { activeMode }
            val switchedChannel = confirmedSwitch || (lastOnlineChannelKey != null && lastOnlineChannelKey != curChannelKey)
            lastOnlineChannelKey = curChannelKey
            if (switchedChannel) lastSwitchedChannelKey = curChannelKey
            evaluateNoTurnSwitchAlert(switched = switchedChannel)
            if (confirmedSwitch || !wasOnline) {
                scope.launch {
                    delay(600L)
                    if (!stoppedByUser && prefs.clientEnabled && phoneOnline) {
                        requestAudioCompatState()
                        requestChargeCompatState()
                        if (prefs.autoPriorityEnabled) {
                            evaluateAutoPriorityAsync(forceProbe = true, forceSwitchIfBetter = false)
                        } else {
                            probeAllChannelsAsync(force = true)
                        }
                    }
                }
            }
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ALERT_OFFLINE)
            updateOnlineNotification()
            flushPendingSmsReadsAsync()
        } else {
            if (System.currentTimeMillis() < serverUpdatingUntilMs) serverRestartObserved = true
            if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
            updateServiceNotif(currentServiceStatusText())
        }
    }

    private fun updateOnlineNotification() {
        updateServiceNotif(currentServiceStatusText())
    }

    private fun updateServiceNotif(text: String) {
        if (stoppedByUser || !prefs.clientEnabled) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_SVC, buildServiceNotification(text))
    }

    private fun getRelayKey(secret: String): javax.crypto.spec.SecretKeySpec {
        val existing = cachedRelayKeyPair
        if (existing != null && existing.first == secret) return existing.second
        return MqttE2eCodec.deriveKey(secret).also { cachedRelayKeyPair = secret to it }
    }

    /** Tears down active transport + ephemeral caches and reloads DB/prefs after switching client profiles. */
    fun reloadForProfileSwitch() {
        reconnectJob?.cancel()
        reconnectJob = null
        p2pResolveJob?.cancel()
        p2pResolveJob = null
        relayFastSyncJob?.cancel()
        relayFastSyncJob = null
        networkLivenessJob?.cancel()
        networkLivenessJob = null
        autoPriorityJob?.cancel()
        autoPriorityJob = null
        failbackPreProbeJob?.cancel()
        failbackPreProbeJob = null
        cfHandoffSafeguardJob?.cancel()
        cfHandoffSafeguardJob = null
        managedSwitchJob?.cancel()
        managedSwitchJob = null
        clearPendingSwitch()
        pendingOtaReturnProfile = null
        if (callSnapshot.state != "idle") {
            cleanupCall()
        }

        val prevMqtt = mqttClient
        mqttClient = null
        mqttConfigKey = null
        prevMqtt?.disconnect()

        var prevRot: WebSocket? = null
        var prevDrain: WebSocket? = null
        var prevRotateWaiter: CompletableDeferred<Boolean>? = null
        val prevWs = synchronized(wsLock) {
            val old = boundWs?.ws
            boundWs = null
            prevRot = rotatingCfWs
            rotatingCfWs = null
            prevDrain = drainingCfWs
            drainingCfWs = null
            prevRotateWaiter = cancelPendingCfRotateLocked()
            cfHandoffQueue.clear()
            cfSocketBytes = 0L
            cfSocketOpenedMonoMs = 0L
            lastCfWsReq = null
            lastCfRotateWsReq = null
            connected = false
            phoneOnline = false
            relayWelcomeReceived = false
            old
        }
        prevRotateWaiter?.complete(false)
        pendingRelayIceDeferred?.complete(false)
        pendingRelayIceDeferred = null
        prevWs?.cancel()
        prevRot?.cancel()
        prevDrain?.cancel()

        channelProbes.clear()
        turnProbes.clear()
        clearAllChannelCooldowns()
        serverChannelHealth.clear()
        recentDropTimestamps.clear()
        pendingPingProbes.clear()
        dynamicIceServers = emptyList()
        dynamicIceUpdatedMonoMs = 0L
        cachedCfTurnIce = emptyList()
        cfDynamicHasTurn = null
        vpsDynamicHasTurn = null
        lastTelemetry = null
        serverAudioCapabilities = null
        serverAudioProfile = ru.gsmbridge.shared.ServerAudioProfile()
        lastMergedCallReport = null
        pendingHardAudioFailure = false
        dismissedAudioReportTs = 0L
        triedAudioPairKeys.clear()
        serverChargeCapabilities = null
        serverChargeProfile = ru.gsmbridge.shared.ChargeControlProfile()
        serverChargeDiagState = null
        lastOnlineChannelKey = null
        lastSwitchedChannelKey = null
        lastNoTurnNotifiedChannelKey = null
        cachedRelayKeyPair = null
        activeTargetKey = ""
        hasCompletedFullSync = false
        cachedHasLocalData = false
        pendingProfileSyncOnOnline = false
        reconnectAttempts = 0
        earlyConnectFails = 0
        lastEarlyConnectFailMonoMs = 0L
        lastAllChannelsProbeMonoMs = 0L
        lastAutoPriorityPeriodicMonoMs = 0L
        lastBgCfIceRefreshMonoMs = 0L
        lastPeerSeenMonoMs = 0L
        lastPeerPingSentMonoMs = 0L
        offlineSinceMs = monoMs()
        CloudflareQuotaClient.invalidateCache()
        failoverController.reset()
        ClientNotifications.cancelFailoverNotice(this)

        db = ClientDb.getInstance(applicationContext)
        activeMode = prefs.connectionMode
        activeProfileId = prefs.activeProfileId.ifBlank { activeMode }
        loadCachedCfTurnFromPrefs()
        webRtc.applyAudioProfile(prefs.clientAudioProfile)

        if (prefs.clientEnabled && prefs.isConfigured()) {
            stoppedByUser = false
            connect()
        } else {
            updateServiceNotif(currentServiceStatusText())
        }
        notifyEvent("profile")
        notifyEvent("connection")
        notifyEvent("telemetry")
        notifyEvent("profiles")
        notifyEvent("audio_compat")
        notifyEvent("charge_compat")
        notifyEvent("calls")
        notifyEvent("sms")
        notifyEvent("contacts")
    }

    private fun log(msg: String) { onLog?.invoke(msg) }

    override fun onDestroy() {
        stoppedByUser = true
        reconnectJob?.cancel()
        p2pResolveJob?.cancel()
        relayFastSyncJob?.cancel()
        networkLivenessJob?.cancel()
        autoPriorityJob?.cancel()
        failbackPreProbeJob?.cancel()
        offlineWatchJob?.cancel()
        cfHandoffSafeguardJob?.cancel()
        preConnectJob?.cancel()
        managedSwitchJob?.cancel()
        cancelActiveP2pProbe()
        otaTimeoutJob?.cancel()
        chargeLimitTimeoutJob?.cancel()
        oemKillerTimeoutJob?.cancel()
        diagSmsTimeoutJob?.cancel()
        clearPendingSwitch()
        pendingOtaReturnProfile = null
        pendingPingProbes.clear()
        otaSignalListeners.clear()
        for ((latch, _) in otaManifestWaiters.values) latch.countDown()
        otaManifestWaiters.clear()
        pendingChargeLimitAction = false
        pendingOemKillerAction = false
        for (job in pendingUssdTimeouts.values) job.cancel()
        pendingUssdTimeouts.clear()
        networkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        vpnNetworkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        vpnNetworkCallback = null
        cleanupCall()
        mqttClient?.disconnect()
        mqttClient = null
        mqttConfigKey = null
        var prevRot: WebSocket? = null
        var prevDrain: WebSocket? = null
        var prevRotateWaiter: CompletableDeferred<Boolean>? = null
        val prevWs = synchronized(wsLock) {
            prevRot = rotatingCfWs
            rotatingCfWs = null
            prevDrain = drainingCfWs
            drainingCfWs = null
            prevRotateWaiter = cancelPendingCfRotateLocked()
            cfHandoffQueue.clear()
            lastCfWsReq = null
            lastCfRotateWsReq = null
            boundWs?.ws.also { boundWs = null }
        }
        prevRotateWaiter?.complete(false)
        pendingRelayIceDeferred?.complete(false)
        pendingRelayIceDeferred = null
        prevWs?.cancel()
        prevRot?.cancel()
        prevDrain?.cancel()
        cachedRelayKeyPair = null
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        cfHttp.dispatcher.executorService.shutdown()
        cfHttp.connectionPool.evictAll()
        cfIceHttp.dispatcher.executorService.shutdown()
        cfIceHttp.connectionPool.evictAll()
        p2pFastHttp.dispatcher.executorService.shutdown()
        p2pFastHttp.connectionPool.evictAll()
        dbSyncExecutor.shutdown()
        webRtc.release()
        scope.cancel()
        connected = false
        phoneOnline = false
        localTailscaleVpnActive = null
        instance = null
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_SVC) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
