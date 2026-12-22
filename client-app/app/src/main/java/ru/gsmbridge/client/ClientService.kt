package ru.gsmbridge.client

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.PeerConnection
import ru.gsmbridge.shared.MqttE2eClient
import ru.gsmbridge.shared.MqttE2eCodec
import ru.gsmbridge.shared.ReplayGuard
import ru.gsmbridge.shared.SharedHelpers
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit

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
        nowHeld -> copy(held = true, holdStartedAtMs = if (holdStartedAtMs == 0L) nowMs else holdStartedAtMs)
        holdStartedAtMs > 0L -> copy(
            held = false,
            heldTotalMs = heldTotalMs + (nowMs - holdStartedAtMs).coerceAtLeast(0L),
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
        @Volatile private var serverUpdatingUntilMs: Long = 0L
        @Volatile private var serverRestartObserved: Boolean = false
        @Volatile private var prevOtaStatusBeforeUpdate: String = ""
        @Volatile private var prevServerVersionBeforeUpdate: String = ""
        @Volatile var lastOtaNotice: String = ""
        @Volatile private var pendingUssdResult: JSONObject? = null
        fun consumePendingUssdResult(): JSONObject? = pendingUssdResult.also { pendingUssdResult = null }

        fun markServerUpdating(nowMs: Long = System.currentTimeMillis()) {
            prevOtaStatusBeforeUpdate = lastTelemetry?.optString("last_ota_status")?.trim().orEmpty()
            prevServerVersionBeforeUpdate = lastTelemetry?.optString("app_version")?.trim().orEmpty()
            serverUpdatingUntilMs = nowMs + 90_000L
            serverRestartObserved = false
            lastOtaNotice = ""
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
            prevServerVersion: String = ""
        ): String? {
            if (updatingUntilMs <= 0L || nowMs >= updatingUntilMs) return null
            val ver = appVersion.trim().ifBlank { "?" }
            val ota = otaStatus.trim()
            if (ota.isNotEmpty() && !ota.startsWith("exit=0") && ota != prevOtaStatus) {
                return failedFmt(ver, ota)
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    lateinit var db: ClientDb
        private set
    lateinit var prefs: ClientPrefs
        private set
    private lateinit var webRtc: ClientWebRtc
    private val wsLock = Any()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var activeMode = "p2p"
    @Volatile private var activeTargetKey = ""
    @Volatile private var mqttClient: MqttE2eClient? = null
    @Volatile private var mqttConfigKey: String? = null
    @Volatile private var lastMqttServerSeenMs = 0L
    @Volatile private var lastMqttPingSentMs = 0L
    private val relayReplay = ReplayGuard()
    @Volatile private var cachedRelaySecret: String = ""
    @Volatile private var cachedRelayKey: javax.crypto.spec.SecretKeySpec? = null
    @Volatile private var lastDecryptWarnMs = 0L
    private var reconnectJob: Job? = null
    private var offlineWatchJob: Job? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var stoppedByUser = false
    @Volatile private var dynamicIceServers: List<PeerConnection.IceServer> = emptyList()
    @Volatile private var webRtcStartedForCallId: String? = null
    @Volatile private var webrtcInitiatedByThisClient = false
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
    private val pendingUssdMeta = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, String>>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        db = ClientDb(this)
        prefs = ClientPrefs(this)
        webRtc = ClientWebRtc(
            context = this,
            sendSignal = { type, payload -> send(type, payload) },
            onStats = { s ->
                lastStatsText = s
                notifyEvent("stats")
            },
            onLog = { log(it) },
            onRouteChanged = { notifyEvent("route") }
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
            val targetType = if (withMicrophone && hasMicPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching { startForeground(NOTIF_SVC, notif, targetType) }
                .onFailure {
                    if (withMicrophone) {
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

    fun connect() {
        if (!prefs.clientEnabled) {
            stoppedByUser = true
            return
        }
        stoppedByUser = false
        val mode = prefs.connectionMode
        activeMode = mode
        if (mode == "mqtt") {
            val prevWs = synchronized(wsLock) { ws.also { ws = null } }
            prevWs?.cancel()
            val secret = prefs.mqttToken
            if (secret.isBlank()) {
                log("Scan QR or set MQTT key in Settings")
                return
            }
            val cfgKey = "$secret|${prefs.mqttBrokerUrl}"
            val targetKey = "mqtt|$cfgKey"
            if (activeTargetKey != targetKey) {
                activeTargetKey = targetKey
                dynamicIceServers = emptyList()
            }
            val existing = mqttClient
            if (existing != null && mqttConfigKey == cfgKey) {
                existing.connect()
                return
            }
            existing?.disconnect()
            mqttConfigKey = cfgKey
            lastMqttServerSeenMs = 0L
            lastMqttPingSentMs = 0L
            val c = MqttE2eClient(
                role = "client",
                secret = secret,
                customBrokerUrl = prefs.mqttBrokerUrl,
                onMessage = { type, payload ->
                    lastMqttServerSeenMs = System.currentTimeMillis()
                    if (!phoneOnline) applyPhoneOnline(true)
                    handleMessage(type, payload)
                },
                onStateChange = { isOk, detail ->
                    connected = isOk
                    log(detail)
                    if (isOk) {
                        if (!phoneOnline && offlineSinceMs == 0L) offlineSinceMs = System.currentTimeMillis()
                        updateServiceNotif("MQTT+E2E online — waiting for server...")
                        send("sync.request", JSONObject())
                        notifyEvent("connection")
                    } else {
                        phoneOnline = false
                        lastMqttPingSentMs = 0L
                        if (stoppedByUser || !prefs.clientEnabled) return@MqttE2eClient
                        if (offlineSinceMs == 0L) offlineSinceMs = System.currentTimeMillis()
                        updateServiceNotif("Server unreachable — retrying in 5s")
                        notifyEvent("connection")
                        scheduleReconnect()
                    }
                },
                onLog = { log(it) }
            )
            mqttClient = c
            c.connect()
            return
        }
        mqttClient?.disconnect()
        mqttClient = null
        mqttConfigKey = null
        val addr = prefs.activeAddr()
        val token = prefs.activeToken()
        val isRelayE2e = isRelayE2eMode(mode)
        if (addr.isBlank() || token.isBlank() || (isRelayE2e && relayE2eSecret(mode).isBlank())) {
            log("Configure connection in Settings")
            return
        }
        val targetKey = "$mode|$addr"
        if (activeTargetKey != targetKey) {
            activeTargetKey = targetKey
            dynamicIceServers = emptyList()
        }
        val url = ClientLogic.buildWsUrl(mode, addr)
        val req = runCatching {
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("X-Web-Token", token)
                .build()
        }.getOrElse { err ->
            log("Invalid WS URL ($url): ${err.message ?: err.javaClass.simpleName}")
            return
        }
        val listener = object : WebSocketListener() {
            private fun isCurrent(webSocket: WebSocket): Boolean = synchronized(wsLock) { ws === webSocket }

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrent(webSocket)) return
                connected = true
                log("Connected (${mode.uppercase()}: $addr)")
                if (isRelayE2e) {
                    updateServiceNotif("${mode.uppercase()} online — checking server...")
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
                        val now = System.currentTimeMillis()
                        if (now - lastDecryptWarnMs >= 10_000L) {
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
                    if (ws !== webSocket) return
                    ws = null
                }
                connected = false
                phoneOnline = false
                if (stoppedByUser || !prefs.clientEnabled) return
                if (offlineSinceMs == 0L) offlineSinceMs = System.currentTimeMillis()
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
                    if (ws !== webSocket) return
                    ws = null
                }
                connected = false
                phoneOnline = false
                if (stoppedByUser || !prefs.clientEnabled) return
                if (offlineSinceMs == 0L) offlineSinceMs = System.currentTimeMillis()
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
            synchronized(wsLock) {
                val prev = ws
                ws = http.newWebSocket(req, listener)
                prev
            }
        }.getOrElse { err ->
            log("WS connect failed: ${err.message ?: err.javaClass.simpleName}")
            return
        }
        opened?.cancel()
    }

    private fun handleRelayControl(type: String, p: JSONObject) {
        when (type) {
            "relay.welcome" -> {
                p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                val online = p.optBoolean("phone_online", false)
                if (!online) applyPhoneOnline(false) else send("sync.request", JSONObject())
                notifyEvent("connection")
            }
            "relay.presence" -> {
                val online = p.optBoolean("online", false)
                if (!online) applyPhoneOnline(false) else send("sync.request", JSONObject())
                notifyEvent("connection")
            }
            "relay.ice" -> p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
        }
    }

    private fun handleMessage(type: String, p: JSONObject) {
        when (type) {
            "phone.welcome" -> {
                p.optJSONObject("settings")?.let { s ->
                    prefs.routingMode = s.optString("routing_mode", prefs.routingMode)
                    if (s.has("charge_limit_enabled")) prefs.serverChargeLimitEnabled = s.optBoolean("charge_limit_enabled", prefs.serverChargeLimitEnabled)
                }
                p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                applyPhoneOnline(p.optBoolean("phone_online", !isRelayE2eMode(activeMode)))
                notifyEvent("connection")
                notifyEvent("telemetry")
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
                if (!phoneOnline) applyPhoneOnline(true) else updateOnlineNotification()
                if (serverUpdatingUntilMs > 0L) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs >= serverUpdatingUntilMs) {
                        serverUpdatingUntilMs = 0L
                        serverRestartObserved = false
                        getSystemService(NotificationManager::class.java).cancel(AppUpdater.NOTIF_UPDATE)
                        notifyEvent("ota_done")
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
                            prevServerVersion = prevServerVersionBeforeUpdate
                        )
                        if (msg != null) {
                            serverUpdatingUntilMs = 0L
                            serverRestartObserved = false
                            lastOtaNotice = msg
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
                db.upsertCall(JSONObject().apply {
                    put("call_id", snap.callId)
                    put("direction", "incoming")
                    put("sim_slot", snap.simSlot)
                    put("remote_number", snap.number)
                    if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
                    put("status", "ringing")
                    put("started_at", incTs)
                })
                startRinging()
                if (isRelayE2eMode(activeMode)) ws?.send("""{"type":"relay.ice_request"}""")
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
                        cleanupCall()
                    } else {
                        val lookupName = if (cur.callId == null) db.lookupContactName(p.optString("remote_number")) ?: "" else ""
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
                        if (st == "active") {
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
                val item = JSONObject().apply {
                    put("external_id", p.optString("external_id").ifBlank { UUID.randomUUID().toString() })
                    put("direction", "incoming")
                    put("sim_slot", p.optInt("sim_slot", 0))
                    put("address", p.optString("address"))
                    put("body", p.optString("body"))
                    put("status", "received")
                    put("ts", p.optLong("ts", System.currentTimeMillis()))
                }
                db.upsertSms(item, isRead = 0)
                ClientNotifications.showSms(this, prefs, db, item.optInt("sim_slot"), item.optString("address"), item.optString("body"))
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
                val meta = pendingUssdMeta.remove(rid)
                pendingUssdResult = JSONObject().apply {
                    put("code", meta?.second ?: "")
                    put("sim_slot", meta?.first ?: 0)
                    put("status", st)
                    put("response", resp)
                }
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

    fun send(type: String, payload: JSONObject): Boolean {
        val mode = activeMode
        if (mode == "mqtt") return mqttClient?.send(type, payload) ?: false
        val socket = ws ?: return false
        if (isRelayE2eMode(mode)) {
            val secret = relayE2eSecret(mode)
            if (secret.isBlank()) return false
            val sealed = MqttE2eCodec.sealEnvelope(getRelayKey(secret), "c2s", type, payload)
            return socket.send(String(sealed, Charsets.UTF_8))
        }
        val env = JSONObject().apply {
            put("type", type)
            put("id", UUID.randomUUID().toString())
            put("ts", System.currentTimeMillis())
            put("payload", payload)
        }
        return socket.send(env.toString())
    }

    fun dial(number: String, simSlot: Int): Boolean {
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
        val contactName = db.lookupContactName(cleanNumber) ?: ""
        updateCallState {
            CallSnapshot(
                callId = cid,
                simSlot = simSlot,
                number = cleanNumber,
                contact = contactName,
                direction = "outgoing",
                state = "dialing",
                startedAtMs = now,
                redmiMicMuted = true
            )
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
        webrtcInitiatedByThisClient = true
        if (isRelayE2eMode(activeMode)) ws?.send("""{"type":"relay.ice_request"}""")
        send("call.dial", JSONObject().apply {
            put("call_id", cid)
            put("sim_slot", simSlot)
            put("remote_number", cleanNumber)
        })
        openCallScreen(incoming = false)
        notifyEvent("call")
        return true
    }

    fun answerCurrent() {
        val cid = callSnapshot.callId ?: return
        stopRinging()
        ClientNotifications.cancelCall(this)
        webrtcInitiatedByThisClient = true
        updateCallState { it.copy(state = "connecting") }
        send("call.answer", JSONObject().put("call_id", cid))
        if (!startWebRtcOnce(cid)) updateServiceNotif("")
        notifyEvent("call")
    }

    private fun startWebRtcOnce(callId: String): Boolean {
        if (callId.isBlank() || webRtcStartedForCallId == callId) return false
        webRtcStartedForCallId = callId
        startForegroundSafe("", withMicrophone = true)
        webRtc.startOffer(callId, effectiveIceServers())
        webRtc.setMuted(callSnapshot.muted)
        return true
    }

    private fun effectiveIceServers(): List<PeerConnection.IceServer> {
        if (activeMode == "cf") {
            return dynamicIceServers.ifEmpty {
                listOf(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
            }
        }
        if (activeMode != "mqtt") return dynamicIceServers
        val out = mutableListOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        if (prefs.turnUrl.isNotBlank()) {
            val b = PeerConnection.IceServer.builder(prefs.turnUrl)
            if (prefs.turnUser.isNotBlank() && prefs.turnPass.isNotBlank()) {
                b.setUsername(prefs.turnUser).setPassword(prefs.turnPass)
            }
            out.add(b.createIceServer())
        }
        return out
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
        val isRinging = snap.state == "ringing"
        if (isRinging) lastRejectedCallId = cid
        val dur = if (snap.connectedAtMs > 0L) ((System.currentTimeMillis() - snap.connectedAtMs) / 1000L).toInt() else 0
        val started = if (snap.startedAtMs > 0L) snap.startedAtMs else (System.currentTimeMillis() - dur * 1000L)
        db.upsertCall(JSONObject().apply {
            put("call_id", cid)
            put("direction", snap.direction.ifBlank { "incoming" })
            put("sim_slot", snap.simSlot)
            put("remote_number", snap.number)
            if (snap.contact.isNotBlank()) put("contact_name", snap.contact)
            put("status", if (isRinging) "rejected" else "ended")
            put("started_at", started)
            put("duration_sec", dur)
        })
        send(if (isRinging) "call.reject" else "call.hangup", JSONObject().put("call_id", cid))
        cleanupCall()
        notifyEvent("calls")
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
        val snap = updateCallState { it.withHold(held) }
        snap.callId?.let { send("call.hold", JSONObject().put("call_id", it).put("held", held)) }
        if (snap.state != "idle") updateServiceNotif("")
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
        db.upsertSms(JSONObject().apply {
            put("external_id", extId)
            put("direction", "outgoing")
            put("sim_slot", simSlot)
            put("address", cleanAddr)
            put("body", body)
            put("status", "queued")
            put("ts", System.currentTimeMillis())
        }, isRead = 1)
        send("sms.send", JSONObject().apply {
            put("external_id", extId)
            put("sim_slot", simSlot)
            put("address", cleanAddr)
            put("body", body)
        })
        notifyEvent("sms")
    }

    fun sendUssd(code: String, simSlot: Int) {
        val rid = UUID.randomUUID().toString()
        pendingUssdMeta[rid] = simSlot to code
        send("ussd.send", JSONObject().apply {
            put("request_id", rid)
            put("sim_slot", simSlot)
            put("code", code)
        })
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
        send("sms.mark_read", JSONObject().apply {
            put("ids", arr)
            put("sim_slot", simSlot)
            put("address", address)
            put("up_to_ts", upToTs)
        })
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
        prefs.serverChargeLimitEnabled = enabled
        return send("settings.updated", JSONObject().put("charge_limit_enabled", enabled))
    }

    private fun parseIceServers(arr: JSONArray) {
        val out = SharedHelpers.parseIceServers(arr)
        if (out.isNotEmpty()) dynamicIceServers = out
    }

    private fun cleanupCall() {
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
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(this, uri).apply { play() }
        }
        runCatching {
            vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0))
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
                delay(5_000)
                if (!stoppedByUser && prefs.clientEnabled) {
                    val now = System.currentTimeMillis()
                    if (serverUpdatingUntilMs > 0L && now >= serverUpdatingUntilMs) {
                        serverUpdatingUntilMs = 0L
                        serverRestartObserved = false
                        getSystemService(NotificationManager::class.java).cancel(AppUpdater.NOTIF_UPDATE)
                        notifyEvent("ota_done")
                    }
                    val mode = activeMode
                    if (mode == "mqtt" && connected && now - lastMqttPingSentMs >= 20_000L) {
                        lastMqttPingSentMs = now
                        send("ping", JSONObject())
                    }
                    if (mode == "mqtt" && phoneOnline && lastMqttServerSeenMs > 0L &&
                        now - lastMqttServerSeenMs > 55_000L
                    ) {
                        applyPhoneOnline(false)
                        notifyEvent("connection")
                    }
                    val hasInFlight = if (mode == "mqtt") {
                        mqttClient?.hasActiveSocket() == true
                    } else {
                        synchronized(wsLock) { ws != null }
                    }
                    if (!connected && !hasInFlight && reconnectJob?.isActive != true && prefs.isConfigured()) {
                        connect()
                    }
                    if (!phoneOnline && offlineSinceMs > 0L) {
                        if (now - offlineSinceMs >= 5 * 60_000L && ClientLogic.shouldEmitAlert(lastOfflineAlertMs, now, 30 * 60_000L)) {
                            lastOfflineAlertMs = now
                            val hint = getString(if (mode == "p2p") R.string.alert_offline_hint_p2p else R.string.alert_offline_hint_net)
                            showHealthAlert(NOTIF_ALERT_OFFLINE, getString(R.string.alert_offline_title), hint)
                        }
                    }
                    maybeCheckUpdatesInBackground(now)
                }
            }
        }
    }

    private fun maybeCheckUpdatesInBackground(nowMs: Long) {
        if (!prefs.autoUpdateEnabled) return
        if (nowMs - prefs.lastUpdateCheckMs < AppUpdater.AUTO_CHECK_INTERVAL_MS) return
        if (nowMs - lastAutoUpdateAttemptMs < 30 * 60_000L) return
        if (!AppUpdater.checkInFlight.compareAndSet(false, true)) return
        lastAutoUpdateAttemptMs = nowMs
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
        val now = System.currentTimeMillis()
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

    private fun scheduleReconnect(immediate: Boolean = false) {
        if (!immediate && reconnectJob?.isActive == true) return
        reconnectJob?.cancel()
        val waitMs = if (immediate) 500L else ClientLogic.backoffDelayMs()
        reconnectJob = scope.launch {
            delay(waitMs)
            if (!stoppedByUser && prefs.clientEnabled && !connected) connect()
        }
    }

    private fun currentServiceStatusText(): String = when {
        phoneOnline -> {
            val t = lastTelemetry
            val pct = if (t != null && t.has("battery_pct")) t.optInt("battery_pct") else null
            ClientLogic.formatOnlineNotification(pct, t?.optBoolean("is_charging") == true, getString(R.string.status_online))
        }
        connected && isRelayE2eMode(activeMode) ->
            "${activeMode.uppercase()} online · server offline"
        else -> "Server unreachable — retrying in 5s"
    }

    private fun buildServiceNotification(text: String): Notification =
        ClientNotifications.buildServiceNotification(this, prefs, callSnapshot, text.ifBlank { currentServiceStatusText() })

    private fun applyPhoneOnline(online: Boolean) {
        phoneOnline = online
        if (online) {
            offlineSinceMs = 0L
            lastOfflineAlertMs = 0L
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ALERT_OFFLINE)
            updateOnlineNotification()
        } else {
            val now = System.currentTimeMillis()
            if (now < serverUpdatingUntilMs) serverRestartObserved = true
            if (offlineSinceMs == 0L) offlineSinceMs = now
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
        val existing = cachedRelayKey
        if (existing != null && cachedRelaySecret == secret) return existing
        return MqttE2eCodec.deriveKey(secret).also {
            cachedRelaySecret = secret
            cachedRelayKey = it
        }
    }

    private fun log(msg: String) { onLog?.invoke(msg) }

    override fun onDestroy() {
        stoppedByUser = true
        reconnectJob?.cancel()
        offlineWatchJob?.cancel()
        networkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        cleanupCall()
        mqttClient?.disconnect()
        mqttClient = null
        mqttConfigKey = null
        val prevWs = synchronized(wsLock) { ws.also { ws = null } }
        prevWs?.cancel()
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
