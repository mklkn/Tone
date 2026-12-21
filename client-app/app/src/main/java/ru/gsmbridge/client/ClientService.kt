package ru.gsmbridge.client

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import androidx.core.app.NotificationCompat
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

class ClientService : Service() {

    companion object {
        const val CHANNEL_SERVICE = "gsm_client_svc"
        const val CHANNEL_CALL = "gsm_client_call"
        const val CHANNEL_SMS = "gsm_client_sms"
        const val CHANNEL_ALERTS = "gsm_client_alerts"
        const val NOTIF_SVC = 2001
        const val NOTIF_CALL = 2002
        const val NOTIF_ALERT_OFFLINE = 2003
        const val NOTIF_ALERT_BATTERY = 2004
        const val NOTIF_ALERT_TEMP = 2005
        const val NOTIF_SMS = 2100
        const val NOTIF_MISSED = 2200

        fun smsNotifTag(slot: Int, address: String): String = "sms:$slot:${ClientLogic.notificationKey(address)}"
        fun missedNotifTag(slot: Int, number: String): String = "missed:$slot:${ClientLogic.notificationKey(number)}"

        fun cancelSmsNotification(context: android.content.Context, slot: Int, address: String) {
            if (address.isBlank()) return
            context.getSystemService(NotificationManager::class.java).cancel(smsNotifTag(slot, address), NOTIF_SMS)
        }

        fun cancelMissedCallNotification(context: android.content.Context, number: String) {
            if (number.isBlank()) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.cancel(missedNotifTag(0, number), NOTIF_MISSED)
            nm.cancel(missedNotifTag(1, number), NOTIF_MISSED)
        }

        @Volatile var instance: ClientService? = null
        @Volatile var connected = false
        @Volatile var phoneOnline = false
        @Volatile var lastTelemetry: JSONObject? = null
        @Volatile var activeCallId: String? = null
        @Volatile var activeCallNumber: String = ""
        @Volatile var activeCallContact: String = ""
        @Volatile var activeCallSim: Int = 0
        @Volatile var activeCallState: String = "idle"
        @Volatile var activeCallDirection: String = "incoming"
        @Volatile var activeCallStartedAtMs: Long = 0L
        @Volatile var activeCallConnectedAtMs: Long = 0L
        @Volatile var activeCallHoldStartedAtMs: Long = 0L
        @Volatile var activeCallHeldTotalMs: Long = 0L
        @Volatile var activeCallMuted: Boolean = false
        @Volatile var activeCallHeld: Boolean = false
        @Volatile var activeCallRedmiMicMuted: Boolean = false

        fun effectiveCallConnectedBaseMs(nowMs: Long = System.currentTimeMillis()): Long =
            ClientLogic.callChronometerBaseMs(activeCallConnectedAtMs, activeCallHeldTotalMs, activeCallHoldStartedAtMs, nowMs)

        private fun applyHoldTransition(held: Boolean, nowMs: Long = System.currentTimeMillis()) {
            activeCallHeld = held
            if (held) {
                if (activeCallHoldStartedAtMs == 0L) activeCallHoldStartedAtMs = nowMs
            } else if (activeCallHoldStartedAtMs > 0L) {
                activeCallHeldTotalMs += (nowMs - activeCallHoldStartedAtMs).coerceAtLeast(0L)
                activeCallHoldStartedAtMs = 0L
            }
        }
        @Volatile var lastStatsText: String = "Connecting..."
        @Volatile private var serverUpdatingUntilMs: Long = 0L
        @Volatile private var serverRestartObserved: Boolean = false
        @Volatile private var prevOtaStatusBeforeUpdate: String = ""
        @Volatile var lastOtaNotice: String = ""

        fun markServerUpdating(nowMs: Long = System.currentTimeMillis()) {
            prevOtaStatusBeforeUpdate = lastTelemetry?.optString("last_ota_status")?.trim().orEmpty()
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
            failedFmt: (String, String) -> String = { ver, ota -> "Обновление не установлено (Tone Server v$ver; OTA: $ota)" }
        ): String? {
            if (updatingUntilMs <= 0L || nowMs >= updatingUntilMs) return null
            val ver = appVersion.trim().ifBlank { "?" }
            val ota = otaStatus.trim()
            if (ota.isNotEmpty() && !ota.startsWith("exit=0") && ota != prevOtaStatus) {
                return failedFmt(ver, ota)
            }
            if (!restartObserved) return null
            return installedFmt(ver)
        }

        private val eventListeners = CopyOnWriteArraySet<(String) -> Unit>()
        fun addEventListener(l: (String) -> Unit) { eventListeners.add(l) }
        fun removeEventListener(l: (String) -> Unit) { eventListeners.remove(l) }
        private fun notifyEvent(type: String) { for (l in eventListeners) l(type) }

        fun callCallerName(context: android.content.Context): String =
            activeCallContact.ifBlank { activeCallNumber.ifBlank { context.getString(R.string.call_unknown) } }

        fun formatCallState(context: android.content.Context, state: String, connectedAtMs: Long = 0L): String = when (state) {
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
    @Volatile private var mqttClient: MqttE2eClient? = null
    @Volatile private var mqttConfigKey: String? = null
    @Volatile private var lastMqttServerSeenMs = 0L
    @Volatile private var lastMqttPingSentMs = 0L
    private val cfReplay = ReplayGuard()
    @Volatile private var cachedCfSecret: String = ""
    @Volatile private var cachedCfKey: javax.crypto.spec.SecretKeySpec? = null
    private var reconnectJob: Job? = null
    private var offlineWatchJob: Job? = null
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
        createChannels()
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
        if (intent?.action == "RECONNECT") {
            connect()
        }
        return START_STICKY
    }

    fun connect() {
        stoppedByUser = false
        if (prefs.connectionMode == "mqtt") {
            val prevWs = synchronized(wsLock) { ws.also { ws = null } }
            prevWs?.cancel()
            val secret = prefs.mqttToken
            if (secret.isBlank()) {
                log("Scan QR or set MQTT key in Settings")
                return
            }
            val cfgKey = "$secret|${prefs.mqttBrokerUrl}"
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
                        if (offlineSinceMs == 0L) offlineSinceMs = System.currentTimeMillis()
                        updateServiceNotif("Server unreachable — retrying in 5s")
                        notifyEvent("connection")
                        if (!stoppedByUser && prefs.clientEnabled) scheduleReconnect()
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
        val mode = prefs.connectionMode
        val addr = prefs.activeAddr()
        val token = prefs.activeToken()
        if (addr.isBlank() || token.isBlank() || (mode == "cf" && prefs.cfE2eKey.isBlank())) {
            log("Configure connection in Settings")
            return
        }
        val url = ClientLogic.buildWsUrl(mode, addr)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("X-Web-Token", token)
            .build()
        val prev: WebSocket?
        synchronized(wsLock) {
            prev = ws
            ws = http.newWebSocket(req, object : WebSocketListener() {
                private fun isCurrent(webSocket: WebSocket): Boolean = synchronized(wsLock) { ws === webSocket }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!isCurrent(webSocket)) return
                    connected = true
                    log("Connected (${mode.uppercase()}: $addr)")
                    if (mode == "vps" || mode == "cf") {
                        updateServiceNotif("${mode.uppercase()} online — checking server...")
                    } else {
                        applyPhoneOnline(true)
                    }
                    if (mode != "cf") send("sync.request", JSONObject())
                    notifyEvent("connection")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!isCurrent(webSocket)) return
                    if (mode == "cf") {
                        val ctrl = SharedHelpers.parseRelayControl(text)
                        if (ctrl != null) {
                            handleRelayControl(ctrl.first, ctrl.second)
                            return
                        }
                        val secret = prefs.cfE2eKey
                        if (secret.isBlank()) return
                        val (type, payload) = MqttE2eCodec.openEnvelope(
                            getCfKey(secret), "s2c", cfReplay, text.toByteArray(Charsets.UTF_8)
                        ) ?: return
                        handleMessage(type, payload)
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
                    if (!stoppedByUser) scheduleReconnect()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    synchronized(wsLock) {
                        if (ws !== webSocket) return
                        ws = null
                    }
                    connected = false
                    phoneOnline = false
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
                    if (!stoppedByUser) scheduleReconnect()
                }
            })
        }
        prev?.cancel()
    }

    private fun handleRelayControl(type: String, p: JSONObject) {
        when (type) {
            "relay.welcome" -> {
                p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                val online = p.optBoolean("phone_online", false)
                applyPhoneOnline(online)
                if (online) send("sync.request", JSONObject())
                notifyEvent("connection")
            }
            "relay.presence" -> {
                val online = p.optBoolean("online", false)
                applyPhoneOnline(online)
                if (online) send("sync.request", JSONObject())
                notifyEvent("connection")
            }
            "relay.ice" -> p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
        }
    }

    private fun handleMessage(type: String, p: JSONObject) {
        when (type) {
            "phone.welcome" -> {
                p.optJSONObject("settings")?.let { prefs.routingMode = it.optString("routing_mode", prefs.routingMode) }
                p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                applyPhoneOnline(p.optBoolean("phone_online", prefs.connectionMode != "vps"))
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
                if (!phoneOnline) applyPhoneOnline(true) else updateOnlineNotification()
                if (serverUpdatingUntilMs > 0L) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs >= serverUpdatingUntilMs) {
                        serverUpdatingUntilMs = 0L
                        serverRestartObserved = false
                    } else {
                        val msg = evaluateOtaTelemetry(
                            updatingUntilMs = serverUpdatingUntilMs,
                            restartObserved = serverRestartObserved,
                            prevOtaStatus = prevOtaStatusBeforeUpdate,
                            nowMs = nowMs,
                            appVersion = p.optString("app_version"),
                            otaStatus = p.optString("last_ota_status"),
                            installedFmt = { ver -> getString(R.string.ota_installed_fmt, ver) },
                            failedFmt = { ver, ota -> getString(R.string.ota_failed_fmt, ver, ota) }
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
                // Guard active call from being clobbered by call-waiting on the other SIM
                if (ClientLogic.shouldIgnoreReplaceActiveCall(activeCallId, activeCallState) && incId != activeCallId) {
                    db.upsertCall(JSONObject().apply {
                        put("call_id", incId)
                        put("direction", "incoming")
                        put("sim_slot", incSlot)
                        put("remote_number", incNumber)
                        if (incContact.isNotBlank()) put("contact_name", incContact)
                        put("status", "missed")
                        put("started_at", incTs)
                    })
                    showMissedCallNotification(incSlot, incNumber, incContact)
                    notifyEvent("calls")
                    return
                }
                activeCallId = incId
                activeCallSim = incSlot
                activeCallNumber = incNumber
                activeCallContact = incContact
                activeCallDirection = "incoming"
                activeCallState = "ringing"
                activeCallStartedAtMs = incTs
                activeCallConnectedAtMs = 0L
                activeCallRedmiMicMuted = p.optBoolean("phone_mic_muted", true)
                db.upsertCall(JSONObject().apply {
                    put("call_id", activeCallId)
                    put("direction", "incoming")
                    put("sim_slot", activeCallSim)
                    put("remote_number", activeCallNumber)
                    if (activeCallContact.isNotBlank()) put("contact_name", activeCallContact)
                    put("status", "ringing")
                    put("started_at", incTs)
                })
                startRinging()
                if (prefs.connectionMode == "cf") ws?.send("""{"type":"relay.ice_request"}""")
                openCallScreen(incoming = true)
                notifyEvent("call")
            }
            "call.state" -> {
                val cid = p.optString("call_id")
                val st = p.optString("state")
                val isTerminal = st in listOf("ended", "missed", "rejected", "failed")
                val endedSnapshot = synchronized(recentEndedCallIds) { recentEndedCallIds.toSet() }
                if (ClientLogic.shouldIgnoreStaleCallState(cid, isTerminal, activeCallId, endedSnapshot)) {
                    if (isTerminal) rememberEndedCall(cid)
                    return
                }
                if (activeCallId == null || cid == activeCallId) {
                    if (p.has("phone_mic_muted")) activeCallRedmiMicMuted = p.optBoolean("phone_mic_muted", activeCallRedmiMicMuted)
                    if (isTerminal) {
                        val finalCid = activeCallId ?: return
                        rememberEndedCall(finalCid)
                        val isUnansweredIncoming = ClientLogic.isUnansweredIncoming(
                            activeCallDirection, activeCallConnectedAtMs, st, finalCid, lastRejectedCallId
                        )
                        val savedStatus = if (isUnansweredIncoming) "missed" else st
                        val dur = if (activeCallConnectedAtMs > 0L) ((System.currentTimeMillis() - activeCallConnectedAtMs) / 1000L).toInt() else 0
                        val started = if (activeCallStartedAtMs > 0L) activeCallStartedAtMs else (System.currentTimeMillis() - dur * 1000L)
                        db.upsertCall(JSONObject().apply {
                            put("call_id", finalCid)
                            put("direction", activeCallDirection)
                            put("sim_slot", activeCallSim)
                            put("remote_number", activeCallNumber)
                            if (activeCallContact.isNotBlank()) put("contact_name", activeCallContact)
                            put("status", savedStatus)
                            put("started_at", started)
                            put("duration_sec", dur)
                        })
                        if (isUnansweredIncoming) {
                            showMissedCallNotification(activeCallSim, activeCallNumber, activeCallContact)
                        }
                        cleanupCall()
                    } else {
                        if (activeCallId == null) {
                            activeCallId = cid
                            activeCallSim = p.optInt("sim_slot", activeCallSim)
                            val num = p.optString("remote_number")
                            activeCallNumber = num
                            activeCallContact = db.lookupContactName(num) ?: ""
                            activeCallDirection = if (st == "ringing") "incoming" else "outgoing"
                            activeCallStartedAtMs = System.currentTimeMillis()
                        }
                        activeCallState = st
                        var notifAlreadyUpdated = false
                        if (st == "holding") {
                            applyHoldTransition(true)
                        } else if (st == "active") {
                            applyHoldTransition(false)
                            stopRinging()
                            cancelCallNotification()
                            cancelMissedCallNotification(this, activeCallNumber)
                            if (activeCallConnectedAtMs == 0L) activeCallConnectedAtMs = System.currentTimeMillis()
                            notifAlreadyUpdated = startWebRtcOnce(activeCallId ?: cid)
                        }
                        if (!notifAlreadyUpdated) updateServiceNotif("")
                    }
                    notifyEvent("call")
                }
            }
            "bridge.log" -> log("[Server] ${p.optString("msg")}")
            "webrtc.answer" -> webRtc.handleAnswer(p.optString("sdp"))
            "webrtc.ice" -> webRtc.addIceCandidate(
                p.optString("candidate"),
                p.optString("sdp_mid").ifBlank { null },
                p.optInt("sdp_m_line_index", 0)
            )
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
                showSmsNotification(item.optInt("sim_slot"), item.optString("address"), item.optString("body"))
                notifyEvent("sms")
            }
            "sms.status" -> {
                db.updateSmsStatus(p.optString("external_id"), p.optString("status"))
                notifyEvent("sms")
            }
            "ussd.result" -> {
                db.updateUssdResult(p.optString("request_id"), p.optString("status"), p.optString("response"))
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
        if (prefs.connectionMode == "mqtt") return mqttClient?.send(type, payload) ?: false
        val socket = ws ?: return false
        if (prefs.connectionMode == "cf") {
            val secret = prefs.cfE2eKey
            if (secret.isBlank()) return false
            val sealed = MqttE2eCodec.sealEnvelope(getCfKey(secret), "c2s", type, payload)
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
        cancelMissedCallNotification(this, cleanNumber)
        activeCallId = cid
        activeCallSim = simSlot
        activeCallNumber = cleanNumber
        activeCallContact = db.lookupContactName(cleanNumber) ?: ""
        activeCallDirection = "outgoing"
        activeCallState = "dialing"
        activeCallStartedAtMs = now
        activeCallConnectedAtMs = 0L
        activeCallHoldStartedAtMs = 0L
        activeCallHeldTotalMs = 0L
        activeCallMuted = false
        activeCallHeld = false
        activeCallRedmiMicMuted = true
        db.upsertCall(JSONObject().apply {
            put("call_id", cid)
            put("direction", "outgoing")
            put("sim_slot", simSlot)
            put("remote_number", cleanNumber)
            if (activeCallContact.isNotBlank()) put("contact_name", activeCallContact)
            put("status", "dialing")
            put("started_at", now)
        })
        if (prefs.connectionMode == "cf") ws?.send("""{"type":"relay.ice_request"}""")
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
        val cid = activeCallId ?: return
        stopRinging()
        cancelCallNotification()
        activeCallState = "connecting"
        send("call.answer", JSONObject().put("call_id", cid))
        if (!startWebRtcOnce(cid)) updateServiceNotif("")
        notifyEvent("call")
    }

    private fun startWebRtcOnce(callId: String): Boolean {
        if (callId.isBlank() || webRtcStartedForCallId == callId) return false
        webRtcStartedForCallId = callId
        startForegroundSafe("", withMicrophone = true)
        webRtc.startOffer(callId, effectiveIceServers())
        return true
    }

    private fun effectiveIceServers(): List<PeerConnection.IceServer> {
        if (prefs.connectionMode == "cf") {
            return dynamicIceServers.ifEmpty {
                listOf(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
            }
        }
        if (prefs.connectionMode != "mqtt") return dynamicIceServers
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
        val cid = activeCallId
        if (cid == null) {
            cleanupCall()
            notifyEvent("call")
            return
        }
        rememberEndedCall(cid)
        val isRinging = activeCallState == "ringing"
        if (isRinging) lastRejectedCallId = cid
        val dur = if (activeCallConnectedAtMs > 0L) ((System.currentTimeMillis() - activeCallConnectedAtMs) / 1000L).toInt() else 0
        val started = if (activeCallStartedAtMs > 0L) activeCallStartedAtMs else (System.currentTimeMillis() - dur * 1000L)
        db.upsertCall(JSONObject().apply {
            put("call_id", cid)
            put("direction", activeCallDirection.ifBlank { "incoming" })
            put("sim_slot", activeCallSim)
            put("remote_number", activeCallNumber)
            if (activeCallContact.isNotBlank()) put("contact_name", activeCallContact)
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
        activeCallMuted = muted
        webRtc.setMuted(muted)
        activeCallId?.let { send("call.mute", JSONObject().put("call_id", it).put("muted", muted)) }
    }

    fun cycleAudioRoute(): AudioRoute = webRtc.cycleAudioRoute()
    fun currentAudioRoute(): AudioRoute = webRtc.currentRoute
    fun currentAudioDeviceName(): String? = webRtc.currentDeviceName
    fun isBluetoothHeadsetActive(): Boolean = webRtc.isBluetoothActive
    fun previewHeadset(): Pair<Boolean, String>? = webRtc.previewHeadset()

    fun setHold(held: Boolean) {
        applyHoldTransition(held)
        activeCallId?.let { send("call.hold", JSONObject().put("call_id", it).put("held", held)) }
        if (activeCallState != "idle") updateServiceNotif("")
    }

    fun setPhoneMicMuted(muted: Boolean) {
        activeCallRedmiMicMuted = muted
        activeCallId?.let { send("call.mute_phone_mic", JSONObject().put("call_id", it).put("muted", muted)) }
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
            put("address", address.trim())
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
        db.upsertUssd(rid, simSlot, code, "pending", null)
        send("ussd.send", JSONObject().apply {
            put("request_id", rid)
            put("sim_slot", simSlot)
            put("code", code)
        })
        notifyEvent("ussd")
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

    private fun parseIceServers(arr: JSONArray) {
        val out = SharedHelpers.parseIceServers(arr)
        if (out.isNotEmpty()) dynamicIceServers = out
    }

    private fun cleanupCall() {
        stopRinging()
        cancelCallNotification()
        webRtc.close()
        webRtcStartedForCallId = null
        activeCallId = null
        activeCallDirection = ""
        activeCallNumber = ""
        activeCallContact = ""
        activeCallState = "idle"
        activeCallStartedAtMs = 0L
        activeCallConnectedAtMs = 0L
        activeCallHoldStartedAtMs = 0L
        activeCallHeldTotalMs = 0L
        activeCallMuted = false
        activeCallHeld = false
        activeCallRedmiMicMuted = true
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
        val fullIntent = openCallIntent(this)
        if (incoming) {
            val pi = PendingIntent.getActivity(this, 10, fullIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = NotificationCompat.Builder(this, CHANNEL_CALL)
                .setSmallIcon(R.drawable.ic_call_in)
                .setContentTitle(getString(R.string.notif_incoming_fmt, prefs.formatSimEndpoint(activeCallSim)))
                .setContentText(callCallerName(this))
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(pi, true)
                .setOngoing(true)
                .build()
            getSystemService(NotificationManager::class.java).notify(NOTIF_CALL, n)
        }
        updateServiceNotif("")
        // Launches immediately when app is foreground, screen locked, or SYSTEM_ALERT_WINDOW is granted.
        runCatching { startActivity(fullIntent) }
    }

    private fun cancelCallNotification() {
        getSystemService(NotificationManager::class.java).cancel(NOTIF_CALL)
    }

    private fun showSmsNotification(slot: Int, address: String, body: String) {
        val tag = smsNotifTag(slot, address)
        val open = Intent(this, SmsThreadActivity::class.java).apply {
            putExtra("sim_slot", slot)
            putExtra("address", address)
        }
        val reqCode = tag.hashCode()
        val pi = PendingIntent.getActivity(this, reqCode, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, CHANNEL_SMS)
            .setSmallIcon(R.drawable.ic_sms)
            .setContentTitle("SMS ${prefs.formatSimShort(slot)} · ${db.lookupContactName(address) ?: address}")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pi)
            .setAutoCancel(true)
        ClientLogic.extractOtpCode(body)?.let { code ->
            val copyIntent = Intent(this, CopyOtpReceiver::class.java).apply {
                putExtra("otp_code", code)
                putExtra("notif_id", NOTIF_SMS)
                putExtra("notif_tag", tag)
            }
            val copyPi = PendingIntent.getBroadcast(this, reqCode, copyIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0, getString(R.string.notif_copy_code_fmt, code), copyPi)
        }
        getSystemService(NotificationManager::class.java).notify(tag, NOTIF_SMS, builder.build())
    }

    private fun showMissedCallNotification(slot: Int, number: String, contact: String) {
        val tag = missedNotifTag(slot, number)
        val open = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("open_tab", "history")
        }
        val pi = PendingIntent.getActivity(this, tag.hashCode(), open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val who = contact.ifBlank { number.ifBlank { getString(R.string.call_unknown) } }
        val n = NotificationCompat.Builder(this, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_call_missed)
            .setContentTitle(getString(R.string.notif_missed_fmt, prefs.formatSimShort(slot)))
            .setContentText(who)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(tag, NOTIF_MISSED, n)
    }

    private fun startOfflineWatchdog() {
        offlineWatchJob?.cancel()
        offlineWatchJob = scope.launch {
            while (true) {
                delay(5_000)
                if (!stoppedByUser && prefs.clientEnabled) {
                    val now = System.currentTimeMillis()
                    if (prefs.connectionMode == "mqtt" && connected && now - lastMqttPingSentMs >= 20_000L) {
                        lastMqttPingSentMs = now
                        send("ping", JSONObject())
                    }
                    if (prefs.connectionMode == "mqtt" && phoneOnline && lastMqttServerSeenMs > 0L &&
                        now - lastMqttServerSeenMs > 55_000L
                    ) {
                        applyPhoneOnline(false)
                        notifyEvent("connection")
                    }
                    val hasInFlight = if (prefs.connectionMode == "mqtt") {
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
                            val hint = getString(if (prefs.connectionMode == "p2p") R.string.alert_offline_hint_p2p else R.string.alert_offline_hint_net)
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
                val clientVer = AppUpdater.installedVersionName(this@ClientService)
                val serverVer = lastTelemetry?.optString("app_version")?.takeIf { it.isNotBlank() }
                // Only cache the 12h check timestamp once the server version is also known.
                if (serverVer != null) prefs.lastUpdateCheckMs = System.currentTimeMillis()
                val targets = AppUpdater.evaluateTargets(info, clientVer, serverVer)
                AppUpdater.notifyUpdateAvailableIfNew(this@ClientService, prefs, info.tag, targets.clientNew, targets.serverNew)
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

    private fun showHealthAlert(id: Int, title: String, text: String) {
        val pi = PendingIntent.getActivity(this, id, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(id, n)
    }

    private fun scheduleReconnect(immediate: Boolean = false) {
        if (!immediate && reconnectJob?.isActive == true) return
        reconnectJob?.cancel()
        val waitMs = if (immediate) 500L else ClientLogic.backoffDelayMs()
        reconnectJob = scope.launch {
            delay(waitMs)
            if (!stoppedByUser && prefs.clientEnabled && !connected) connect()
        }
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SERVICE, getString(R.string.ch_service), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CALL, getString(R.string.ch_calls), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SMS, getString(R.string.ch_sms), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERTS, getString(R.string.ch_alerts), NotificationManager.IMPORTANCE_HIGH))
    }

    private fun currentServiceStatusText(): String = when {
        phoneOnline -> {
            val t = lastTelemetry
            val pct = if (t != null && t.has("battery_pct")) t.optInt("battery_pct") else null
            ClientLogic.formatOnlineNotification(pct, t?.optBoolean("is_charging") == true, getString(R.string.status_online))
        }
        connected && (prefs.connectionMode == "vps" || prefs.connectionMode == "cf") ->
            "${prefs.connectionMode.uppercase()} online · server offline"
        else -> "Server unreachable — retrying in 5s"
    }

    private fun buildServiceNotification(text: String): Notification {
        val st = activeCallState
        if (st != "idle") {
            val pi = PendingIntent.getActivity(
                this,
                11,
                openCallIntent(this),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            // Keep NOTIF_CALL as the sole caller card while ringing; still route taps on NOTIF_SVC to IncomingCallActivity.
            if (st == "ringing") {
                return NotificationCompat.Builder(this, CHANNEL_SERVICE)
                    .setSmallIcon(R.drawable.ic_notif_client)
                    .setContentTitle(text.ifBlank { currentServiceStatusText() })
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build()
            }
            val effectiveState = if (activeCallHeld && st == "active") "holding" else st
            val baseMs = effectiveCallConnectedBaseMs()
            val showChrono = effectiveState == "active" && baseMs > 0L
            val stateText = formatCallState(this, effectiveState)
            val sim = prefs.formatSimEndpoint(activeCallSim)
            return NotificationCompat.Builder(this, CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle(callCallerName(this))
                .setContentText("$stateText · $sim")
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(showChrono)
                .apply {
                    if (showChrono) {
                        setWhen(baseMs)
                        setUsesChronometer(true)
                    }
                }
                .build()
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notif_client)
            .setContentTitle(text.ifBlank { currentServiceStatusText() })
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun applyPhoneOnline(online: Boolean) {
        phoneOnline = online
        if (online) {
            offlineSinceMs = 0L
            lastOfflineAlertMs = 0L
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ALERT_OFFLINE)
            updateOnlineNotification()
        } else {
            if (offlineSinceMs == 0L) offlineSinceMs = System.currentTimeMillis()
            updateServiceNotif(currentServiceStatusText())
        }
    }

    private fun updateOnlineNotification() {
        updateServiceNotif(currentServiceStatusText())
    }

    private fun updateServiceNotif(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_SVC, buildServiceNotification(text))
    }

    private fun getCfKey(secret: String): javax.crypto.spec.SecretKeySpec {
        val existing = cachedCfKey
        if (existing != null && cachedCfSecret == secret) return existing
        return MqttE2eCodec.deriveKey(secret).also {
            cachedCfSecret = secret
            cachedCfKey = it
        }
    }

    private fun log(msg: String) { onLog?.invoke(msg) }

    override fun onDestroy() {
        stoppedByUser = true
        networkCallback?.let { cb -> runCatching { connectivityManager?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        cleanupCall()
        mqttClient?.disconnect()
        mqttClient = null
        mqttConfigKey = null
        ws?.close(1000, "destroy")
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        webRtc.release()
        scope.cancel()
        connected = false
        phoneOnline = false
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
