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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import ru.gsmbridge.shared.FailoverScheduler
import ru.gsmbridge.shared.MqttE2eClient
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import ru.gsmbridge.shared.TransportProfile
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

        @Volatile var lastStatsText: String = "Connecting..."
        @Volatile var webrtcInitiatedByThisClient: Boolean = false
        @Volatile private var serverUpdatingUntilMs: Long = 0L
        @Volatile private var serverRestartObserved: Boolean = false
        @Volatile private var prevOtaStatusBeforeUpdate: String = ""
        @Volatile private var prevServerVersionBeforeUpdate: String = ""
        @Volatile private var prevOtaSeqBeforeUpdate: Long = 0L
        @Volatile var lastOtaNotice: String = ""
        @Volatile var clientMqttProbeOk: Boolean? = null
        @Volatile var clientMqttProbeMs: Long = -1L
        @Volatile var clientMqttProbeDetail: String = ""
        @Volatile var lastServerActionNotice: String = ""
        @Volatile var pendingChargeLimitAction: Boolean = false
        @Volatile var pendingOemKillerAction: Boolean = false
        @Volatile private var lastProvisionResult: JSONObject? = null
        private val pendingSwitchNotice = AtomicReference<String?>(null)
        private val pendingUssdResults = ConcurrentLinkedQueue<JSONObject>()

        fun consumeServerActionNotice(): String? {
            val cur = lastServerActionNotice
            if (cur.isBlank()) return null
            lastServerActionNotice = ""
            return cur
        }

        fun consumeSwitchNotice(): String? = pendingSwitchNotice.getAndSet(null)
        fun consumeProvisionResult(): JSONObject? = lastProvisionResult.also { lastProvisionResult = null }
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

        fun openCallIntent(context: android.content.Context): Intent =
            Intent(context, IncomingCallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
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
    private val p2pFastHttp = http.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .build()

    lateinit var db: ClientDb
        private set
    lateinit var prefs: ClientPrefs
        private set
    private lateinit var webRtc: ClientWebRtc
    private val wsLock = Any()
    @Volatile private var boundWs: BoundWs? = null
    @Volatile private var activeMode = "p2p"
    @Volatile private var activeProfileId = ""
    @Volatile private var activeTargetKey = ""
    @Volatile private var mqttClient: MqttE2eClient? = null
    @Volatile private var mqttConfigKey: String? = null
    @Volatile private var lastMqttServerSeenMs = 0L
    @Volatile private var lastMqttPingSentMs = 0L
    @Volatile private var relayWelcomeReceived = false
    @Volatile private var lastRelaySyncReqMonoMs = 0L
    private val relayReplay = ReplayGuard()
    @Volatile private var cachedRelayKeyPair: Pair<String, javax.crypto.spec.SecretKeySpec>? = null
    @Volatile private var lastDecryptWarnMs = 0L
    private var reconnectJob: Job? = null
    private var p2pResolveJob: Job? = null
    private var offlineWatchJob: Job? = null
    private var preConnectJob: Job? = null
    private var managedSwitchJob: Job? = null
    private var p2pProbeJob: Job? = null
    @Volatile private var activeProbeWs: WebSocket? = null
    @Volatile private var p2pProbeWakeRequested = false
    private var otaTimeoutJob: Job? = null
    private var chargeLimitTimeoutJob: Job? = null
    private var oemKillerTimeoutJob: Job? = null
    @Volatile private var pendingSwitchRollbackProfile: TransportProfile? = null
    @Volatile private var pendingSwitchTargetProfile: TransportProfile? = null
    @Volatile private var pendingSwitchProfilesToCommit: List<TransportProfile>? = null
    @Volatile private var pendingSwitchAcked = false
    private val failoverController = FailoverController()
    @Volatile private var lastIceRefreshMs = 0L
    @Volatile private var lastMqttProbeAtMs = 0L
    @Volatile private var pendingActionType = ""
    @Volatile private var pendingActionSinceMs = 0L
    @Volatile private var uptimeBeforeRebootSec = -1L
    @Volatile private var sawDisconnectAfterAction = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var stoppedByUser = false
    @Volatile private var dynamicIceServers: List<PeerConnection.IceServer> = emptyList()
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

    private fun monoMs(): Long = System.nanoTime() / 1_000_000L

    private fun emitSwitchNotice(msg: String) {
        pendingSwitchNotice.set(msg)
        notifyEvent("switch_notice")
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = ClientDb.getInstance(applicationContext)
        prefs = ClientPrefs(this)
        webRtc = ClientWebRtc(
            context = this,
            sendSignal = { type, payload -> send(type, payload) },
            onStats = { s ->
                lastStatsText = s
                notifyEvent("stats")
            },
            onLog = { log(it) },
            onRouteChanged = { notifyEvent("route") },
            onIceConnected = { cid -> log("Client ICE connected ($cid), waiting for server webrtc.ready") },
            onIceFailed = { cid -> scope.launch { onWebRtcIceFailed(cid) } }
        )
        ClientNotifications.createChannels(this)
        startForegroundSafe("Connecting to Tone Server...", withMicrophone = false)
        if (!prefs.clientEnabled) {
            stoppedByUser = true
            stopSelf()
            return
        }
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
                        }
                        runCatching { startForeground(NOTIF_SVC, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) }
                    }
                }
        } else {
            startForeground(NOTIF_SVC, notif)
        }
    }

    private fun registerNetworkWatcher() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!stoppedByUser && prefs.clientEnabled && !connected) {
                    scheduleReconnect(immediate = true)
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb) }
            .onFailure { networkCallback = null }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.clientEnabled) {
            stoppedByUser = true
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == "RECONNECT") {
            connect()
        }
        return START_STICKY
    }

    private fun isRelayE2eMode(mode: String = activeMode): Boolean = mode == "cf" || mode == "vps"

    private fun relayE2eSecret(mode: String = activeMode): String =
        if (mode == "vps") prefs.vpsE2eKey else prefs.cfE2eKey

    private fun isNumericIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        return host.isNotEmpty() && host.all { it.isDigit() || it == '.' }
    }

    private fun openBoundWebSocket(mode: String, addr: String, url: String, token: String, expectedProfileId: String) {
        val isRelayE2e = isRelayE2eMode(mode)
        val req = runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
            if (isRelayE2e) builder.header("X-Web-Token", token)
            builder.build()
        }.getOrElse { err ->
            log("Invalid WS URL ($url): ${err.message ?: err.javaClass.simpleName}")
            if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
            notifyEvent("connection")
            return
        }
        val listener = object : WebSocketListener() {
            private fun isCurrent(webSocket: WebSocket): Boolean = synchronized(wsLock) { boundWs?.ws === webSocket }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrent(webSocket)) return
                connected = true
                relayWelcomeReceived = false
                lastRelaySyncReqMonoMs = 0L
                log("Connected (${mode.uppercase()}: $addr)")
                if (isRelayE2e) {
                    if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                    updateServiceNotif("${mode.uppercase()} online — checking server...")
                } else if (pendingSwitchTargetProfile != null && activeProfileId == pendingSwitchTargetProfile?.id) {
                    // During a managed P2P switch, wait for server's phone.welcome before confirming online.
                    send("sync.request", JSONObject())
                } else {
                    applyPhoneOnline(true)
                    send("sync.request", JSONObject())
                }
                notifyEvent("connection")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent(webSocket)) return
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
                    handleMessage(opened.first, opened.second)
                    return
                }
                runCatching {
                    val env = JSONObject(text)
                    handleMessage(env.optString("type"), env.optJSONObject("payload") ?: JSONObject())
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(wsLock) {
                    if (boundWs?.ws !== webSocket) return
                    boundWs = null
                    connected = false
                    phoneOnline = false
                    relayWelcomeReceived = false
                }
                if (stoppedByUser || !prefs.clientEnabled) return
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                if (System.currentTimeMillis() < serverUpdatingUntilMs) {
                    serverRestartObserved = true
                    log("Server rebooting (installing update)...")
                    updateServiceNotif("Server rebooting...")
                } else {
                    log("Disconnected ($code): $reason")
                    updateServiceNotif("Server unreachable — retrying in 5s")
                }
                notifyEvent("connection")
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(wsLock) {
                    if (boundWs?.ws !== webSocket) return
                    boundWs = null
                    connected = false
                    phoneOnline = false
                    relayWelcomeReceived = false
                }
                if (stoppedByUser || !prefs.clientEnabled) return
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                if (System.currentTimeMillis() < serverUpdatingUntilMs) {
                    serverRestartObserved = true
                    log("Server rebooting (installing update)...")
                    updateServiceNotif("Server rebooting...")
                } else {
                    log("WS error: ${t.message ?: t.javaClass.simpleName}")
                    updateServiceNotif("Server unreachable — retrying in 5s")
                }
                notifyEvent("connection")
                scheduleReconnect()
            }
        }
        val opened = runCatching {
            val useFastP2p = mode == "p2p" && (managedSwitchJob?.isActive == true || pendingSwitchTargetProfile?.type == "p2p")
            val wsClient = if (useFastP2p) p2pFastHttp else http
            synchronized(wsLock) {
                if (stoppedByUser || !prefs.clientEnabled || activeMode != mode || activeProfileId != expectedProfileId) {
                    return@synchronized null
                }
                val prev = boundWs?.ws
                boundWs = BoundWs(wsClient.newWebSocket(req, listener), mode)
                prev
            }
        }.getOrElse { err ->
            log("WS connect failed: ${err.message ?: err.javaClass.simpleName}")
            if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
            notifyEvent("connection")
            return
        }
        opened?.cancel()
    }

    fun connect() {
        if (!prefs.clientEnabled) {
            stoppedByUser = true
            return
        }
        stoppedByUser = false
        reconnectJob?.cancel()
        reconnectJob = null
        p2pResolveJob?.cancel()
        p2pResolveJob = null
        cancelActiveP2pProbe()

        val mode = prefs.connectionMode
        val profileId = prefs.activeProfileId.ifBlank { mode }
        if (mode == "mqtt") {
            val secret = prefs.mqttToken
            val cfgKey = "$secret|${prefs.mqttBrokerUrl}"
            val targetKey = "mqtt|$cfgKey"
            val existing = mqttClient
            if (activeMode == "mqtt" && existing != null && mqttConfigKey == cfgKey && existing.isConnected) {
                activeProfileId = profileId
                activeTargetKey = targetKey
                if (!phoneOnline) send("sync.request", JSONObject())
                return
            }
            val prevWs = synchronized(wsLock) {
                val old = boundWs?.ws
                boundWs = null
                val wasOnline = phoneOnline
                connected = false
                phoneOnline = false
                relayWelcomeReceived = false
                if (wasOnline && offlineSinceMs == 0L) offlineSinceMs = monoMs()
                old
            }
            prevWs?.cancel()
            mqttClient = null
            mqttConfigKey = null
            existing?.disconnect()
            activeMode = "mqtt"
            activeProfileId = profileId
            if (secret.isBlank()) {
                log("Scan QR or set MQTT key in Settings")
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                notifyEvent("connection")
                return
            }
            if (activeTargetKey != targetKey) {
                activeTargetKey = targetKey
                dynamicIceServers = emptyList()
            }
            mqttConfigKey = cfgKey
            lastMqttServerSeenMs = 0L
            lastMqttPingSentMs = 0L
            var clientRef: MqttE2eClient? = null
            val c = MqttE2eClient(
                role = "client",
                secret = secret,
                customBrokerUrl = prefs.mqttBrokerUrl,
                onMessage = { type, payload ->
                    if (clientRef == null || mqttClient !== clientRef) return@MqttE2eClient
                    lastMqttServerSeenMs = monoMs()
                    if (!phoneOnline) applyPhoneOnline(true)
                    handleMessage(type, payload)
                },
                onStateChange = { isOk, detail ->
                    if (clientRef == null || mqttClient !== clientRef) return@MqttE2eClient
                    connected = isOk
                    log(detail)
                    if (isOk) {
                        if (!phoneOnline && offlineSinceMs == 0L) offlineSinceMs = monoMs()
                        updateServiceNotif("Tone Relay (E2E) online — waiting for server...")
                        send("sync.request", JSONObject())
                        notifyEvent("connection")
                    } else {
                        phoneOnline = false
                        lastMqttPingSentMs = 0L
                        if (stoppedByUser || !prefs.clientEnabled) return@MqttE2eClient
                        if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                        updateServiceNotif("Server unreachable — retrying in 5s")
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

        val prevWs = synchronized(wsLock) {
            val old = boundWs?.ws
            boundWs = null
            val wasOnline = phoneOnline
            connected = false
            phoneOnline = false
            relayWelcomeReceived = false
            if (wasOnline && offlineSinceMs == 0L) offlineSinceMs = monoMs()
            old
        }
        prevWs?.cancel()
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
            if (pendingSwitchTargetProfile?.type == "p2p" || managedSwitchJob?.isActive == true) {
                wakeClientTailscaleIfInstalled()
            }
            val parsed = SharedHelpers.normalizeP2pHostPort(addr)
            if (parsed == null) {
                log("Invalid P2P server address ($addr)")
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
                if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                notifyEvent("connection")
                return
            }
            p2pResolveJob = scope.launch {
                val resolvedIp = runCatching { InetAddress.getByName(rawHost).hostAddress }.getOrNull()
                if (stoppedByUser || !prefs.clientEnabled || activeMode != "p2p" || activeProfileId != profileId) return@launch
                if (resolvedIp == null || !SharedHelpers.isTailscaleOrLoopback(resolvedIp)) {
                    log("Refused P2P host $rawHost (resolved=${resolvedIp ?: "unresolved"}) — only Tailscale 100.64.0.0/10 or loopback allowed")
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
                if (!online) applyPhoneOnline(false) else send("sync.request", JSONObject())
                notifyEvent("connection")
            }
            "relay.presence" -> {
                val online = p.optBoolean("online", false)
                if (!online) applyPhoneOnline(false) else send("sync.request", JSONObject())
                notifyEvent("connection")
            }
            "relay.ice" -> p.optJSONArray("ice_servers")?.let { arr ->
                parseIceServers(arr)
                if (callSnapshot.state != "idle") webRtc.updateIceServers(effectiveIceServers())
            }
        }
    }

    private fun handleMessage(type: String, p: JSONObject) {
        when (type) {
            "phone.welcome" -> {
                p.optJSONObject("settings")?.let { s ->
                    prefs.routingMode = s.optString("routing_mode", prefs.routingMode)
                    if (s.has("charge_limit_enabled")) prefs.serverChargeLimitEnabled = s.optBoolean("charge_limit_enabled", prefs.serverChargeLimitEnabled)
                    if (s.has("oem_killer_disabled")) prefs.serverOemKillerDisabled = s.optBoolean("oem_killer_disabled", prefs.serverOemKillerDisabled)
                }
                prefs.mergeRemoteBackupProfiles(
                    profilesArr = p.optJSONArray("profiles"),
                    mqttBackupKey = p.optString("mqtt_backup_key")
                )
                probeToneRelayAsync(force = false)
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
                val pendingTarget = pendingSwitchTargetProfile
                if (pendingTarget != null && pendingTarget.id == targetId && !pendingSwitchAcked) {
                    val stayLabel = pendingSwitchRollbackProfile?.displayTitle() ?: TransportProfile.shortTitle(activeMode)
                    log("Server preparing ${pendingTarget.displayTitle()} (${p.optString("reason")})...")
                    emitSwitchNotice(getString(R.string.toast_switch_waking_tailscale))
                    managedSwitchJob?.cancel()
                    managedSwitchJob = scope.launch {
                        delay(15_000L)
                        if (!pendingSwitchAcked && pendingSwitchTargetProfile?.id == targetId) {
                            log("Server did not finish preparing ${pendingTarget.displayTitle()} within 15s — staying on $stayLabel")
                            clearPendingSwitch()
                            emitSwitchNotice(getString(R.string.toast_switch_ack_timeout, stayLabel))
                            notifyEvent("connection")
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
                    managedSwitchJob?.cancel()
                    managedSwitchJob = null
                    clearPendingSwitch()
                    log("Server rejected switch to $targetLabel ($reason) — staying on $stayLabel")
                    val msg = if (reason == "no_tailscale_ip") {
                        getString(R.string.toast_switch_rejected_no_tailscale, stayLabel)
                    } else {
                        getString(R.string.toast_switch_rejected_generic, targetLabel, stayLabel)
                    }
                    emitSwitchNotice(msg)
                    notifyEvent("connection")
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
                val handoffDelayMs = if (target.type == "p2p") {
                    wakeClientTailscaleIfInstalled()
                    150L
                } else {
                    650L
                }
                log("Server ready on ${target.displayTitle()}, switching in ${handoffDelayMs}ms...")
                managedSwitchJob?.cancel()
                managedSwitchJob = scope.launch {
                    delay(handoffDelayMs)
                    if (stoppedByUser || !prefs.clientEnabled) return@launch
                    val curPending = pendingSwitchTargetProfile
                    if (curPending != null && curPending.id != target.id) return@launch
                    prefs.applyProfile(target)
                    connect()
                    delay(18_000L)
                    val rb = pendingSwitchRollbackProfile
                    val tgt = pendingSwitchTargetProfile
                    if (rb != null && tgt?.id == target.id && !(phoneOnline && activeProfileId == target.id)) {
                        log("Switch to ${target.displayTitle()} failed — rolling back to ${rb.displayTitle()}")
                        clearPendingSwitch()
                        prefs.applyProfile(rb)
                        connect()
                        emitSwitchNotice(getString(R.string.toast_switch_rollback, target.displayTitle(), rb.displayTitle()))
                        notifyEvent("connection")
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
                            if (url.isNotBlank() && cTok.isNotBlank() && e2eKey.isNotBlank()) {
                                prefs.cfWorkerUrl = url
                                prefs.cfClientToken = cTok
                                prefs.cfE2eKey = e2eKey
                                prefs.upsertProfile(
                                    TransportProfile(
                                        id = prev?.id ?: "cf",
                                        type = "cf",
                                        label = prev?.label.orEmpty(),
                                        enabled = true,
                                        priority = nextPrio,
                                        addr = url,
                                        relayClientToken = cTok,
                                        e2eKey = e2eKey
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
                                        enabled = true,
                                        priority = nextPrio,
                                        addr = url,
                                        relayClientToken = cTok,
                                        e2eKey = e2eKey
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
                                    enabled = true,
                                    priority = nextPrio,
                                    e2eKey = prefs.mqttToken,
                                    mqttBrokerUrl = broker,
                                    turnUrl = turnUrl,
                                    turnUser = turnUser,
                                    turnPass = turnPass
                                )
                            )
                            probeToneRelayAsync(force = true)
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
                                        enabled = true,
                                        priority = nextPrio,
                                        addr = addr,
                                        p2pPort = port,
                                        e2eKey = e2eKey
                                    )
                                )
                            }
                        }
                    }
                }
                lastProvisionResult = p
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
                prefs.updateFromTelemetry(p)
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
                sendRelayControl("relay.ice_request")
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
                            sendRelayControl("relay.ice_request")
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
                val item = JSONObject().apply {
                    put("external_id", p.optString("external_id").ifBlank { UUID.randomUUID().toString() })
                    put("direction", "incoming")
                    put("sim_slot", slot)
                    put("address", addr)
                    put("body", body)
                    put("status", "received")
                    put("ts", p.optLong("ts", System.currentTimeMillis()))
                }
                val isViewing = ClientNotifications.isActiveSmsThread(slot, addr)
                val inserted = db.upsertSms(item, isRead = if (isViewing) 1 else 0)
                if (inserted && !isViewing) {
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
                p.optJSONArray("items")?.let { db.upsertCalls(it) }
                notifyEvent("calls")
            }
            "sync.sms" -> {
                p.optJSONArray("items")?.let { db.upsertSmsBatch(it) }
                notifyEvent("sms")
            }
            "sync.contacts" -> {
                val isPartial = p.optBoolean("is_partial", false)
                p.optJSONArray("items")?.let { db.replaceContacts(it, isPartial = isPartial) }
                notifyEvent("contacts")
            }
        }
    }

    private fun sendRelayControl(type: String) {
        val cur = synchronized(wsLock) { if (connected) boundWs else null } ?: return
        if (!isRelayE2eMode(cur.mode)) return
        cur.ws.send(JSONObject().put("type", type).toString())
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
            clearPendingSwitch()
            emitSwitchNotice(getString(R.string.toast_switch_p2p_unreachable, stayLabel))
            notifyEvent("connection")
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
                clearPendingSwitch()
                emitSwitchNotice(getString(R.string.toast_switch_p2p_unreachable, stayLabel))
                notifyEvent("connection")
                return@launch
            }

            var promotedWs: WebSocket? = null
            for (attempt in 1..2) {
                if (stoppedByUser || !prefs.clientEnabled) return@launch
                if (attempt > 1) delay(600L)
                val probeOk = CompletableDeferred<Boolean>()
                val promoted = AtomicBoolean(false)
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
                        handleMessage(msgType, msgPayload)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        if (!promoted.get()) {
                            probeOk.complete(false)
                            return
                        }
                        synchronized(wsLock) {
                            if (boundWs?.ws !== webSocket) return
                            boundWs = null
                            connected = false
                            phoneOnline = false
                            relayWelcomeReceived = false
                        }
                        if (stoppedByUser || !prefs.clientEnabled) return
                        if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                        if (System.currentTimeMillis() < serverUpdatingUntilMs) {
                            serverRestartObserved = true
                            log("Server rebooting (installing update)...")
                            updateServiceNotif("Server rebooting...")
                        } else {
                            log("Disconnected ($code): $reason")
                            updateServiceNotif("Server unreachable — retrying in 5s")
                        }
                        notifyEvent("connection")
                        scheduleReconnect()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        if (!promoted.get()) {
                            log("P2P probe attempt $attempt failed: ${t.message ?: t.javaClass.simpleName}")
                            probeOk.complete(false)
                            return
                        }
                        synchronized(wsLock) {
                            if (boundWs?.ws !== webSocket) return
                            boundWs = null
                            connected = false
                            phoneOnline = false
                            relayWelcomeReceived = false
                        }
                        if (stoppedByUser || !prefs.clientEnabled) return
                        if (offlineSinceMs == 0L) offlineSinceMs = monoMs()
                        if (System.currentTimeMillis() < serverUpdatingUntilMs) {
                            serverRestartObserved = true
                            log("Server rebooting (installing update)...")
                            updateServiceNotif("Server rebooting...")
                        } else {
                            log("WS error: ${t.message ?: t.javaClass.simpleName}")
                            updateServiceNotif("Server unreachable — retrying in 5s")
                        }
                        notifyEvent("connection")
                        scheduleReconnect()
                    }
                }

                val ws = runCatching { p2pFastHttp.newWebSocket(req, listener) }.getOrNull()
                if (ws == null) continue
                activeProbeWs = ws
                val ok = withTimeoutOrNull(4_500L) { probeOk.await() } == true
                if (ok && !stoppedByUser && prefs.clientEnabled) {
                    // Promote verified probe socket atomically with zero downtime!
                    val prevWs = synchronized(wsLock) {
                        val old = boundWs?.ws
                        boundWs = BoundWs(ws, "p2p")
                        connected = true
                        relayWelcomeReceived = false
                        old
                    }
                    promoted.set(true)
                    activeProbeWs = null
                    val prevMqtt = mqttClient
                    mqttClient = null
                    mqttConfigKey = null
                    activeMode = "p2p"
                    activeProfileId = target.id
                    activeTargetKey = "p2p|$probeAddr"
                    dynamicIceServers = emptyList()
                    prefs.applyProfile(target)
                    // Commit switch on the verified P2P socket first, then cleanly close old relay.
                    send("transport.p2p_commit", JSONObject().put("profile_id", target.id))
                    prevWs?.cancel()
                    prevMqtt?.disconnect()
                    p2pProbeJob = null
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
                emitSwitchNotice(getString(R.string.toast_switch_waking_tailscale))
                managedSwitchJob?.cancel()
                managedSwitchJob = scope.launch {
                    delay(16_000L)
                    if (pendingSwitchTargetProfile?.id == target.id && activeMode != "p2p") {
                        log("Server Tailscale wake timed out — staying on $stayLabel")
                        send("transport.p2p_probe_abort", JSONObject().put("profile_id", target.id))
                        clearPendingSwitch()
                        emitSwitchNotice(getString(R.string.toast_switch_p2p_unreachable, stayLabel))
                        notifyEvent("connection")
                    }
                }
            } else {
                log("P2P probe round $round failed — staying online on $stayLabel")
                send("transport.p2p_probe_abort", JSONObject().put("profile_id", target.id))
                clearPendingSwitch()
                emitSwitchNotice(getString(R.string.toast_switch_p2p_unreachable, stayLabel))
                notifyEvent("connection")
            }
        }
    }

    private fun clearPendingSwitch() {
        cancelActiveP2pProbe()
        p2pProbeWakeRequested = false
        pendingSwitchRollbackProfile = null
        pendingSwitchTargetProfile = null
        pendingSwitchProfilesToCommit = null
        pendingSwitchAcked = false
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
        if (!p.has("active_call_id")) return
        val serverActiveId = ClientLogic.optCleanString(p, "active_call_id")
        val snap = callSnapshot
        val localId = snap.callId ?: return
        if (snap.state == "idle" || localId.startsWith("diag:")) return
        if (serverActiveId == null) {
            if (snap.direction == "outgoing" && snap.state in listOf("connecting", "dialing") &&
                System.currentTimeMillis() - snap.startedAtMs < 6_000L
            ) {
                return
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

    private fun onWebRtcIceFailed(callId: String) {
        val snap = callSnapshot
        if (snap.callId != callId || snap.state == "idle") return
        log("WebRTC ICE failed for call=$callId (state=${snap.state})")
        if (snap.state == "connecting") {
            preConnectJob?.cancel()
            preConnectJob = null
            send("call.preconnect_cancel", JSONObject().put("call_id", callId))
            webRtc.close()
            webRtcStartedForCallId = null
            if (snap.direction == "incoming") {
                webrtcInitiatedByThisClient = false
                val updated = updateCallState { it.copy(state = "ringing") }
                ClientNotifications.showIncomingCall(this, prefs, updated)
                startRinging()
                updateServiceNotif("")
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
        lastStatsText = "ICE failed"
        notifyEvent("stats")
        if (!phoneOnline) {
            rejectOrHangup()
        }
    }

    fun send(type: String, payload: JSONObject): Boolean {
        if (activeMode == "mqtt") {
            val c = mqttClient
            return if (c != null && c.isConnected) c.send(type, payload) else false
        }
        val cur = synchronized(wsLock) { if (connected) boundWs else null } ?: return false
        if (isRelayE2eMode(cur.mode)) {
            val secret = relayE2eSecret(cur.mode)
            if (secret.isBlank()) return false
            val sealed = MqttE2eCodec.sealEnvelope(getRelayKey(secret), "c2s", type, payload)
            return cur.ws.send(String(sealed, Charsets.UTF_8))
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

    fun isCallBlockedByToneRelay(): Boolean =
        ClientLogic.isToneRelayCallBlocked(activeMode, prefs.turnUrl)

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
                if (updated.callId == cid) notifyEvent("call")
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
        sendRelayControl("relay.ice_request")
        val offerMeta = JSONObject().apply {
            put("intent", "dial")
            put("sim_slot", simSlot)
            put("remote_number", cleanNumber)
        }
        startWebRtcOnce(cid, offerMeta)
        startPreConnectTimeout(cid, isIncoming = false)
        openCallScreen(incoming = false)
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
        sendRelayControl("relay.ice_request")
        startWebRtcOnce(cid, JSONObject().put("intent", "diag_dial"))
        startPreConnectTimeout(cid, isIncoming = false)
        openCallScreen(incoming = false)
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
        updateCallState { it.copy(state = "connecting") }
        val intentName = if (cid.startsWith("diag:")) "diag_answer" else "answer"
        val offerMeta = JSONObject().put("intent", intentName)
        if (!startWebRtcOnce(cid, offerMeta)) updateServiceNotif("")
        startPreConnectTimeout(cid, isIncoming = true)
        notifyEvent("call")
    }

    private fun onPreConnectReady(callId: String) {
        val cur = callSnapshot
        if (cur.callId != callId) return
        preConnectJob?.cancel()
        preConnectJob = null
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
            send("call.preconnect_cancel", JSONObject().put("call_id", callId))
            webRtc.close()
            webRtcStartedForCallId = null
            if (isIncoming) {
                webrtcInitiatedByThisClient = false
                val updated = updateCallState { it.copy(state = "ringing") }
                ClientNotifications.showIncomingCall(this@ClientService, prefs, updated)
                startRinging()
                updateServiceNotif("")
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

    private fun startWebRtcOnce(callId: String, extraOfferFields: JSONObject? = null): Boolean {
        if (callId.isBlank() || webRtcStartedForCallId == callId) return false
        webRtcStartedForCallId = callId
        startForegroundSafe("", withMicrophone = true)
        webRtc.startOffer(callId, effectiveIceServers(), extraOfferFields)
        webRtc.setMuted(callSnapshot.muted)
        return true
    }

    private fun effectiveIceServers(): List<PeerConnection.IceServer> {
        return when (activeMode) {
            "p2p" -> emptyList()
            "cf" -> dynamicIceServers.ifEmpty {
                listOf(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
            }
            "vps" -> dynamicIceServers.ifEmpty {
                DEFAULT_MQTT_STUN_URLS.map { PeerConnection.IceServer.builder(it).createIceServer() }
            }
            "mqtt" -> {
                val out = DEFAULT_MQTT_STUN_URLS
                    .map { PeerConnection.IceServer.builder(it).createIceServer() }
                    .toMutableList()
                val safeTurn = SharedHelpers.sanitizeTurnUrl(prefs.turnUrl)
                if (safeTurn != null) {
                    val b = PeerConnection.IceServer.builder(safeTurn)
                    if (prefs.turnUser.isNotBlank() && prefs.turnPass.isNotBlank()) {
                        b.setUsername(prefs.turnUser).setPassword(prefs.turnPass)
                    }
                    out.add(b.createIceServer())
                } else if (prefs.turnUrl.isNotBlank()) {
                    log("Ignoring invalid TURN URL in MQTT settings")
                }
                out
            }
            else -> dynamicIceServers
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
    }

    fun cycleAudioRoute(): AudioRoute = webRtc.cycleAudioRoute()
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
            val sent = send("sms.send", JSONObject().apply {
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

    fun requestSync() { send("sync.request", JSONObject()) }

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
                    db.deletePendingSmsRead(item.simSlot, item.threadKey)
                }
            }
        }
    }

    fun requestServerGithubUpdate(url: String, sha256: String?): Boolean {
        val normalizedUrl = url.replaceFirst(
            Regex("^https://github\\.com/mklkn/tone/releases/download/", RegexOption.IGNORE_CASE),
            "https://github.com/mklkn/tone/releases/download/"
        )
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

    fun pushProfilesToServer(profiles: List<TransportProfile>): Boolean {
        val norm = TransportProfile.normalizeOrder(profiles)
        prefs.saveTransportProfiles(norm)
        failoverController.reset()
        probeToneRelayAsync(force = false)
        val arr = JSONArray()
        norm.forEach { arr.put(it.toJson(includeServerSecrets = true)) }
        return send("profiles.sync", JSONObject().put("profiles", arr))
    }

    fun provisionTransportOnServer(type: String, payload: JSONObject): Boolean {
        val body = JSONObject(payload.toString()).put("type", type)
        return send("profile.provision", body)
    }

    fun probeToneRelayAsync(force: Boolean = false) {
        val hasEnabledMqtt = prefs.getTransportProfiles().any { it.enabled && it.type == "mqtt" && it.isValidForClient() }
        if (!hasEnabledMqtt && activeMode != "mqtt") {
            clientMqttProbeOk = null
            clientMqttProbeMs = -1L
            clientMqttProbeDetail = ""
            notifyEvent("profiles")
            return
        }
        val now = monoMs()
        if (!force && lastMqttProbeAtMs > 0L && now - lastMqttProbeAtMs < 60_000L) return
        lastMqttProbeAtMs = now
        val broker = prefs.mqttBrokerUrl
        scope.launch {
            val res = ru.gsmbridge.shared.MqttBrokerProbe.probe(broker)
            clientMqttProbeOk = res.ok
            clientMqttProbeMs = res.rttMs
            clientMqttProbeDetail = res.detail
            log("Tone Relay probe: ok=${res.ok} (${if (res.ok) "${res.rttMs}ms" else res.detail})")
            notifyEvent("profiles")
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

    /**
     * Managed single-active transport switch: asks Tone Server to move to [target] and waits up to 4.5s
     * (with one retry at 1.5s) for `transport.switching` ACK before dropping the live connection.
     * Commits optional [profilesToCommit] only once [target] reaches `phoneOnline`.
     */
    fun requestManagedSwitch(
        target: TransportProfile,
        profilesToCommit: List<TransportProfile>? = null
    ): Boolean {
        val currentProfiles = prefs.getTransportProfiles()
        val previous = currentProfiles.firstOrNull { it.id == activeProfileId }
            ?: currentProfiles.firstOrNull { it.type == activeMode }
        if (!connected || !phoneOnline) {
            if (profilesToCommit != null) {
                prefs.saveTransportProfiles(TransportProfile.normalizeOrder(profilesToCommit))
            }
            prefs.applyProfile(target)
            connect()
            notifyEvent("connection")
            return true
        }
        pendingSwitchRollbackProfile = previous
        pendingSwitchTargetProfile = target
        pendingSwitchProfilesToCommit = profilesToCommit
        pendingSwitchAcked = false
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
        emitSwitchNotice(getString(R.string.toast_switch_starting, target.displayTitle()))
        managedSwitchJob?.cancel()
        managedSwitchJob = scope.launch {
            delay(1_500L)
            if (!pendingSwitchAcked && pendingSwitchTargetProfile?.id == target.id && connected && phoneOnline) {
                log("Retrying transport.switch -> ${target.displayTitle()}...")
                send("transport.switch", switchPayload)
            }
            delay(3_000L)
            if (!pendingSwitchAcked && pendingSwitchTargetProfile?.id == target.id) {
                val stayLabel = previous?.displayTitle() ?: activeMode.uppercase()
                log("Server did not ACK switch to ${target.displayTitle()} within 4.5s — staying on $stayLabel")
                clearPendingSwitch()
                emitSwitchNotice(getString(R.string.toast_switch_ack_timeout, stayLabel))
                notifyEvent("connection")
            }
        }
        return true
    }

    private fun parseIceServers(arr: JSONArray) {
        val out = SharedHelpers.parseIceServers(arr)
        if (out.isNotEmpty()) dynamicIceServers = out
    }

    private fun cleanupCall() {
        preConnectJob?.cancel()
        preConnectJob = null
        stopRinging()
        ClientNotifications.cancelCall(this)
        webRtc.close()
        webRtcStartedForCallId = null
        webrtcInitiatedByThisClient = false
        updateCallState { CallSnapshot() }
        lastStatsText = "Connecting..."
        if (!stoppedByUser) {
            startForegroundSafe(currentServiceStatusText(), withMicrophone = false)
        }
    }

    private fun startRinging() {
        stopRinging()
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager
        val ringerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        val nm = getSystemService(NotificationManager::class.java)
        val dndSilenced = nm?.currentInterruptionFilter in listOf(
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS
        )
        if (dndSilenced || ringerMode == AudioManager.RINGER_MODE_SILENT) return
        if (ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            runCatching {
                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
                    isLooping = true
                    audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    play()
                }
            }
        }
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

    private fun stopRinging() {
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
                    if (mode == "mqtt" && connected) {
                        if (!phoneOnline) {
                            // Fast 3s discovery beacon so Client and Server converge quickly in the same failover slot.
                            send("sync.request", JSONObject())
                        } else if (lastMqttPingSentMs == 0L || nowMono - lastMqttPingSentMs >= 20_000L) {
                            lastMqttPingSentMs = nowMono
                            send("ping", JSONObject())
                        }
                    }
                    if (mode == "mqtt" && phoneOnline && lastMqttServerSeenMs > 0L &&
                        nowMono - lastMqttServerSeenMs > 55_000L
                    ) {
                        applyPhoneOnline(false)
                        notifyEvent("connection")
                    }
                    if (isRelayE2eMode(mode) && connected) {
                        if (!phoneOnline && (lastRelaySyncReqMonoMs == 0L || nowMono - lastRelaySyncReqMonoMs >= 6_000L)) {
                            lastRelaySyncReqMonoMs = nowMono
                            send("sync.request", JSONObject())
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
                    val hasInFlight = if (mode == "mqtt") {
                        mqttClient?.hasActiveSocket() == true
                    } else {
                        synchronized(wsLock) { boundWs != null } || p2pResolveJob?.isActive == true
                    }
                    // Deterministic UTC-slot blind failover across enabled backup profiles
                    val enabledProfiles = prefs.getTransportProfiles().filter { it.enabled && it.isValidForClient() }
                    if (!phoneOnline && offlineSinceMs > 0L && managedSwitchJob?.isActive != true &&
                        callSnapshot.state == "idle" && enabledProfiles.size > 1
                    ) {
                        val offlineElapsedMs = (nowMono - offlineSinceMs).coerceAtLeast(0L)
                        val slotProfile = FailoverScheduler.pickFailoverProfile(
                            enabledProfiles = enabledProfiles,
                            currentProfileId = activeProfileId,
                            disconnectedSinceMs = nowWall - offlineElapsedMs,
                            nowMs = nowWall
                        )
                        if (slotProfile != null && slotProfile.id != activeProfileId) {
                            log("Failover slot -> ${slotProfile.displayTitle()}")
                            prefs.applyProfile(slotProfile)
                            connect()
                            notifyEvent("connection")
                        }
                    } else if (phoneOnline && callSnapshot.state == "idle" &&
                        managedSwitchJob?.isActive != true && enabledProfiles.size > 1
                    ) {
                        for (decision in failoverController.onOnlineTick(enabledProfiles, activeProfileId, nowMono)) {
                            when (decision) {
                                is FailoverController.Decision.EnteredBackup -> {
                                    ClientNotifications.showFailoverNotice(
                                        this@ClientService,
                                        getString(R.string.notif_failover_backup_title),
                                        getString(R.string.notif_failover_backup_body, decision.backup.displayTitle())
                                    )
                                }
                                is FailoverController.Decision.AttemptFailback -> {
                                    log("Auto-failback check -> ${decision.primary.displayTitle()}")
                                    requestManagedSwitch(decision.primary)
                                }
                                is FailoverController.Decision.RestoredPrimary -> {
                                    ClientNotifications.showFailoverNotice(
                                        this@ClientService,
                                        getString(R.string.notif_failover_restored_title),
                                        getString(R.string.notif_failover_restored_body, decision.primary.displayTitle())
                                    )
                                }
                            }
                        }
                    }
                    if (!connected && !hasInFlight && reconnectJob?.isActive != true && prefs.isConfigured()) {
                        connect()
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
            (managedSwitchJob?.isActive == true || pendingSwitchTargetProfile?.type == "p2p")
        val waitMs = when {
            immediate -> 500L
            fastSwitchRetry -> 800L
            else -> ClientLogic.backoffDelayMs()
        }
        reconnectJob = scope.launch {
            delay(waitMs)
            if (!stoppedByUser && prefs.clientEnabled && !connected) connect()
        }
    }

    private fun currentServiceStatusText(): String = when {
        phoneOnline -> {
            val t = lastTelemetry
            val pct = if (t != null && t.has("battery_pct")) t.optInt("battery_pct") else null
            ClientLogic.formatOnlineNotification(
                batteryPct = pct,
                isCharging = t?.optBoolean("is_charging") == true,
                onlineLabel = getString(R.string.status_online),
                chargeLimitActive = t?.optBoolean("charge_limit_enabled") == true,
                chargePaused = t?.optBoolean("charge_limit_paused") == true
            )
        }
        connected && isRelayE2eMode(activeMode) ->
            "${activeMode.uppercase()} online · server offline"
        else -> "Server unreachable — retrying in 5s"
    }

    private fun buildServiceNotification(text: String): Notification =
        ClientNotifications.buildServiceNotification(this, prefs, callSnapshot, text.ifBlank { currentServiceStatusText() })

    private fun applyPhoneOnline(online: Boolean) {
        phoneOnline = online
        if (!online && pendingActionType.isNotEmpty()) {
            sawDisconnectAfterAction = true
        }
        if (online) {
            offlineSinceMs = 0L
            lastOfflineAlertMs = 0L
            val target = pendingSwitchTargetProfile
            if (target != null && activeProfileId == target.id) {
                managedSwitchJob?.cancel()
                managedSwitchJob = null
                val toCommit = pendingSwitchProfilesToCommit
                clearPendingSwitch()
                if (toCommit != null) {
                    val mqttProf = toCommit.firstOrNull { it.type == "mqtt" }
                    if (mqttProf != null && prefs.mqttToken.isBlank() && mqttProf.e2eKey.isNotBlank()) {
                        prefs.mqttToken = mqttProf.e2eKey
                    }
                    pushProfilesToServer(toCommit)
                }
                send("transport.confirm", JSONObject().put("profile_id", activeProfileId))
                log("Transport switch confirmed ($activeProfileId)")
                emitSwitchNotice(getString(R.string.toast_switch_confirmed, target.displayTitle()))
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

    private fun log(msg: String) { onLog?.invoke(msg) }

    override fun onDestroy() {
        stoppedByUser = true
        reconnectJob?.cancel()
        p2pResolveJob?.cancel()
        offlineWatchJob?.cancel()
        preConnectJob?.cancel()
        managedSwitchJob?.cancel()
        cancelActiveP2pProbe()
        otaTimeoutJob?.cancel()
        chargeLimitTimeoutJob?.cancel()
        oemKillerTimeoutJob?.cancel()
        pendingChargeLimitAction = false
        pendingOemKillerAction = false
        for (job in pendingUssdTimeouts.values) job.cancel()
        pendingUssdTimeouts.clear()
        networkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        cleanupCall()
        mqttClient?.disconnect()
        mqttClient = null
        mqttConfigKey = null
        val prevWs = synchronized(wsLock) { boundWs?.ws.also { boundWs = null } }
        prevWs?.cancel()
        cachedRelayKeyPair = null
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        webRtc.release()
        scope.cancel()
        connected = false
        phoneOnline = false
        instance = null
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_SVC) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
