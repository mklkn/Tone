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
import android.os.IBinder
import android.os.PowerManager
import android.telephony.SmsManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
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
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BridgeService : Service() {

    companion object {
        const val CHANNEL_ID = "gsm_bridge_channel"
        const val NOTIF_ID = 1001
        const val ACTION_SMS_INCOMING = "ru.gsmbridge.app.ACTION_SMS_INCOMING"
        const val ACTION_SYNC_NOW = "ru.gsmbridge.app.ACTION_SYNC_NOW"
        private const val RECONNECT_DELAY_MS = 5_000L
        private const val MAX_PENDING_SMS = 50

        @Volatile var instance: BridgeService? = null
        @Volatile var isRunning = false
        @Volatile var pcOnline = false
        @Volatile var wssConnected = false
        @Volatile var activeMode = "p2p"
        @Volatile var activeBearerToken = ""
        @Volatile var activeMqttBrokerUrl = ""
        @Volatile var activeCfWorkerUrl = ""
        @Volatile var activeCfPhoneToken = ""
        @Volatile var activeVpsUrl = ""
        @Volatile var activeVpsPhoneToken = ""
        @Volatile var activeRelayClientToken = ""
        @Volatile private var chargeLimitUnsupported = false
        var onLog: ((String) -> Unit)? = null
        var onPairRedeemed: (() -> Unit)? = null

        fun resetChargeLimitSupport() {
            chargeLimitUnsupported = false
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pairStore = PairQr.OneTimePairStore()
    private var pairMqttClient: MqttE2eClient? = null
    private var pairCfSocket: WebSocket? = null
    private var pairCfHttp: OkHttpClient? = null
    private var pairExpiryJob: Job? = null
    private lateinit var config: BridgeConfig
    private lateinit var dualSim: DualSimManager
    private lateinit var telephony: TelephonyController
    private lateinit var webRtc: WebRtcBridge

    private var relayClient: CfE2eWsClient? = null
    private var mqttClient: MqttE2eClient? = null
    private var p2pServer: P2pWsServer? = null
    private var updateServer: BridgeUpdateServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var telemetryJob: Job? = null
    private var mqttReconnectJob: Job? = null
    @Volatile private var lastMqttClientSeenMs: Long = 0L
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastTailscaleIp: String? = null
    @Volatile private var lastClientCount: Int = 0
    @Volatile private var chargeLimitPaused: Boolean? = null
    @Volatile private var lastChargeTarget: String? = null
    private val ineffectiveChargeTargets = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var dynamicIceServers: List<PeerConnection.IceServer> = emptyList()
    private val pendingSmsParts = ConcurrentHashMap<String, AtomicInteger>()
    private val pendingSmsFailed = ConcurrentHashMap.newKeySet<String>()
    private val pendingSmsLock = Any()
    private val pendingSmsFile by lazy { File(filesDir, "pending_sms.json") }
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
        config = BridgeConfig(this)
        config.migrateLegacyVpsTokenIfNeeded()
        activeMode = config.mode
        activeBearerToken = config.bearerToken
        dualSim = DualSimManager(this)
        telephony = TelephonyController(this, dualSim)
        webRtc = WebRtcBridge(
            context = this,
            sendSignal = { type, payload -> sendPeer(type, payload) },
            onLog = { emitLog(it) }
        )

        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Starting Tone Server ($activeMode)..."))
        acquireLocks()

        BridgeInCallService.onCallEvent = { event, callId, slot, number, state ->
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
                if ((state == "ended" || state == "rejected") && (webRtc.activeCallId == null || callId == webRtc.activeCallId)) {
                    webRtc.close()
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
        when (activeMode) {
            "p2p" -> startP2pServer()
            "mqtt" -> startMqttServer()
            "cf", "vps" -> startRelayServer(activeMode)
            else -> startP2pServer()
        }
        startTelemetryLoop()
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
        }
    }

    private fun startP2pServer() {
        val srv = P2pWsServer(
            port = config.p2pPort,
            expectedToken = config.bearerToken,
            onClientMessage = { type, payload -> handlePeerMessage(type, payload) },
            onClientCountChange = { count ->
                lastClientCount = count
                pcOnline = count > 0
                wssConnected = true
                updateNotification("P2P :${config.p2pPort} | clients: $count")
                if (count > 0) {
                    sendPeer("phone.welcome", JSONObject().apply {
                        put("settings", settingsJson())
                        put("pc_online", true)
                    })
                    sendPeer("phone.telemetry", buildTelemetry())
                    scope.launch { flushPendingSms() }
                }
            },
            onLog = { emitLog(it) },
            onPairRedeem = { candidate -> redeemPairSession(candidate, "p2p") }
        )
        p2pServer = srv
        wssConnected = true
        scope.launch { runCatching { srv.start() }.onFailure { emitLog("P2P start err: ${it.message}") } }
        updateServer?.stop()
        updateServer = BridgeUpdateServer(this, config.p2pPort + 1, config.bearerToken) { emitLog(it) }.also { it.start() }
        val ip = BridgeConfig.detectTailscaleIp() ?: "IP not found"
        updateNotification("P2P listening $ip:${config.p2pPort}")
    }

    private fun startMqttServer() {
        activeMqttBrokerUrl = config.mqttBrokerUrl
        val c = MqttE2eClient(
            role = "server",
            secret = config.bearerToken,
            customBrokerUrl = config.mqttBrokerUrl,
            onMessage = { type, payload ->
                lastMqttClientSeenMs = System.currentTimeMillis()
                if (!pcOnline) {
                    pcOnline = true
                    emitLog("Client online (MQTT+E2E)")
                    scope.launch { flushPendingSms() }
                }
                if (type == "sync.request") {
                    sendPeer("phone.welcome", JSONObject().apply {
                        put("settings", settingsJson())
                        put("pc_online", true)
                    })
                    sendPeer("phone.telemetry", buildTelemetry())
                    scope.launch { flushPendingSms() }
                }
                handlePeerMessage(type, payload)
            },
            onStateChange = { connected, detail ->
                wssConnected = connected
                emitLog(detail)
                updateNotification(if (connected) "MQTT+E2E online" else "MQTT: reconnecting (5s)...")
                if (connected) {
                    sendPeer("phone.telemetry", buildTelemetry())
                } else if (isRunning && activeMode == "mqtt") {
                    scheduleMqttReconnect()
                }
            },
            onLog = { emitLog(it) }
        )
        mqttClient = c
        c.connect()
        updateNotification("MQTT+E2E connecting...")
    }

    private fun startRelayServer(mode: String) {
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
        val c = CfE2eWsClient(
            config = config,
            mode = mode,
            onControl = { type, p ->
                when (type) {
                    "relay.welcome" -> {
                        val wasOnline = pcOnline
                        pcOnline = p.optBoolean("pc_online", false)
                        val ct = p.optString("client_token").trim()
                        if (ct.isNotBlank()) activeRelayClientToken = ct
                        p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                        if (pcOnline) {
                            if (!wasOnline) sendPeer("phone.telemetry", buildTelemetry())
                            scope.launch { flushPendingSms() }
                        }
                        emitLog("$label welcome: client=${if (pcOnline) "online" else "offline"}")
                    }
                    "relay.presence" -> {
                        val wasOnline = pcOnline
                        pcOnline = p.optBoolean("online", false)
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
                if (!pcOnline) {
                    pcOnline = true
                    sendPeer("phone.telemetry", buildTelemetry())
                    scope.launch { flushPendingSms() }
                }
                if (type == "sync.request") {
                    sendPeer("phone.welcome", JSONObject().apply {
                        put("settings", settingsJson())
                        put("pc_online", true)
                    })
                    sendPeer("phone.telemetry", buildTelemetry())
                    scope.launch { flushPendingSms() }
                }
                handlePeerMessage(type, payload)
            },
            onStateChange = { connected, detail ->
                wssConnected = connected
                emitLog(detail)
                updateNotification(if (connected) "$label E2E online" else "$label: reconnecting (5s)...")
                if (connected) {
                    if (pcOnline) sendPeer("phone.telemetry", buildTelemetry())
                } else {
                    pcOnline = false
                    activeRelayClientToken = ""
                    if (isRunning && (activeMode == "cf" || activeMode == "vps") && relayClient?.shouldReconnect() == true) {
                        scheduleMqttReconnect()
                    }
                }
            },
            onLog = { emitLog(it) }
        )
        relayClient = c
        c.connect()
        updateNotification("$label E2E connecting...")
    }

    private fun scheduleMqttReconnect() {
        if (mqttReconnectJob?.isActive == true) return
        mqttReconnectJob = scope.launch {
            delay(RECONNECT_DELAY_MS)
            if (!isRunning) return@launch
            if (activeMode == "mqtt" && mqttClient?.isConnected != true) mqttClient?.connect()
            else if ((activeMode == "cf" || activeMode == "vps") && relayClient?.isConnected != true) relayClient?.connect()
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
        }
        return START_STICKY
    }

    private fun handlePeerMessage(type: String, p: JSONObject) {
        when (type) {
            "phone.welcome" -> {
                pcOnline = p.optBoolean("pc_online", false)
                p.optJSONObject("settings")?.let { applySettings(it) }
                p.optJSONArray("ice_servers")?.let { parseIceServers(it) }
                if (pcOnline) scope.launch { flushPendingSms() }
                emitLog("VPS welcome: pc_online=$pcOnline, mode=${config.routingMode}")
            }
            "pc.presence" -> {
                pcOnline = p.optBoolean("online", false)
                if (pcOnline) scope.launch { flushPendingSms() }
                emitLog("Client presence: ${if (pcOnline) "online" else "offline"}")
            }
            "settings.updated" -> {
                applySettings(p)
                sendPeer("settings.updated", settingsJson())
                emitLog("Settings updated: mode=${config.routingMode}")
            }
            "call.dial" -> {
                if (activeMode == "cf" || activeMode == "vps") relayClient?.requestIceRefresh()
                val num = p.optString("remote_number")
                val slot = p.optInt("sim_slot", 0)
                val callId = p.optString("call_id").ifBlank { UUID.randomUUID().toString() }
                BridgeInCallService.pendingOutgoingCallId = callId
                val ok = telephony.placeCall(num, slot)
                if (!ok) BridgeInCallService.pendingOutgoingCallId = null
                emitLog("Outgoing SIM ${slot + 1} -> $num: ${if (ok) "ok" else "fail"}")
            }
            "call.answer" -> BridgeInCallService.instance?.answerCurrent()
            "call.reject" -> {
                webRtc.close()
                BridgeInCallService.instance?.rejectCurrent()
            }
            "call.hangup" -> {
                webRtc.close()
                BridgeInCallService.instance?.hangupCurrent()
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
            "call.hold" -> BridgeInCallService.instance?.setHold(p.optBoolean("held", false))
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
                        val extra = matchThreadSmsIds(telephony.readRecentSms(100), slot, addr, upToTs)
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
                emitLog("USSD SIM ${slot + 1} (sub=${subId ?: -1}): $code")
                telephony.sendUssd(code, slot) { st, resp ->
                    scope.launch {
                        emitLog("USSD SIM ${slot + 1} -> $st: ${resp?.take(80) ?: ""}")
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
                            emitLog("Contact saved on server: $name ($phone)")
                            val isMqtt = activeMode == "mqtt"
                            val contacts = telephony.readContacts(if (isMqtt) 150 else 500)
                            sendPeer("sync.contacts", JSONObject().put("items", contacts).put("is_partial", isMqtt))
                        } else {
                            emitLog("Contact save failed: $name (grant WRITE_CONTACTS on server)")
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
                if (callId.isNotBlank() && webRtc.hasActivePeerFor(callId)) {
                    emitLog("WebRTC duplicate offer ignored (call=$callId)")
                    return
                }
                val sdp = p.optString("sdp")
                val iceServers = defaultIceServers()
                emitLog("WebRTC offer received (call=$callId)")
                webRtc.handleOffer(callId, sdp, iceServers)
            }
            "webrtc.ice" -> {
                val cid = p.optString("call_id")
                if (cid.isNotBlank() && cid != webRtc.activeCallId) return
                webRtc.addIceCandidate(
                    candidate = p.optString("candidate"),
                    sdpMid = p.optString("sdp_mid").ifBlank { null },
                    mLineIndex = p.optInt("sdp_m_line_index", 0)
                )
            }
        }
    }

    private fun parseIceServers(arr: JSONArray) {
        val out = SharedHelpers.parseIceServers(arr)
        if (out.isNotEmpty()) dynamicIceServers = out
    }

    private fun defaultIceServers(): List<PeerConnection.IceServer> {
        if (dynamicIceServers.isNotEmpty()) return dynamicIceServers
        val stunUrl = if (activeMode == "cf") "stun:stun.cloudflare.com:3478" else "stun:stun.l.google.com:19302"
        val out = mutableListOf(PeerConnection.IceServer.builder(stunUrl).createIceServer())
        if (activeMode == "mqtt" && config.turnUrl.isNotBlank()) {
            val b = PeerConnection.IceServer.builder(config.turnUrl)
            if (config.turnUser.isNotBlank() && config.turnPass.isNotBlank()) {
                b.setUsername(config.turnUser).setPassword(config.turnPass)
            }
            out.add(b.createIceServer())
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
        val tmp = File(filesDir, "pending_sms.json.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(pendingSmsFile)) {
            pendingSmsFile.writeText(json)
            tmp.delete()
        }
    }

    private fun flushPendingSms() {
        if (!pcOnline) return
        val items = synchronized(pendingSmsLock) {
            if (!pendingSmsFile.exists()) return
            runCatching { JSONArray(pendingSmsFile.readText()) }.getOrNull() ?: return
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
    }

    private fun applySettings(s: JSONObject) {
        if (s.has("routing_mode")) config.routingMode = s.optString("routing_mode")
        if (s.has("charge_limit_enabled")) {
            setChargeLimitEnabled(s.optBoolean("charge_limit_enabled", config.chargeLimitEnabled))
        }
    }

    fun setChargeLimitEnabled(enabled: Boolean) {
        config.chargeLimitEnabled = enabled
        chargeLimitUnsupported = false
        ineffectiveChargeTargets.clear()
        scope.launch {
            val b = readBatteryInfo()
            checkChargeLimit(b.pct, b.activelyCharging)
            sendPeer("phone.telemetry", buildTelemetry(b))
        }
    }

    private fun settingsJson(): JSONObject = JSONObject().apply {
        put("routing_mode", config.routingMode)
        put("charge_limit_enabled", config.chargeLimitEnabled)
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
            while (isActive) {
                val bat = readBatteryInfo()
                checkChargeLimit(bat.pct, bat.activelyCharging)
                if (activeMode == "mqtt" && pcOnline && lastMqttClientSeenMs > 0L &&
                    System.currentTimeMillis() - lastMqttClientSeenMs > 65_000L
                ) {
                    pcOnline = false
                    emitLog("Client offline (MQTT timeout)")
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

    private fun checkChargeLimit(batteryPct: Int, activelyCharging: Boolean) {
        if (!config.chargeLimitEnabled) {
            if (chargeLimitPaused == true) {
                val (ok, detail) = RootHelper.setChargingEnabled(true, ineffectiveChargeTargets, lastChargeTarget)
                chargeLimitPaused = false
                lastChargeTarget = null
                emitLog("Charge limit disabled — charging restored (ok=$ok: $detail)")
            }
            return
        }
        if (chargeLimitUnsupported || batteryPct <= 0) return
        if (batteryPct >= 80 && (chargeLimitPaused != true || activelyCharging)) {
            if (chargeLimitPaused == true && activelyCharging) {
                lastChargeTarget?.let { ineffectiveChargeTargets.add(it) }
                lastChargeTarget = null
            }
            val (ok, target) = RootHelper.setChargingEnabled(false, ineffectiveChargeTargets, lastChargeTarget)
            if (ok) {
                chargeLimitPaused = true
                lastChargeTarget = target
                emitLog("Charge limit: $batteryPct% -> paused charging ($target)")
            } else {
                chargeLimitUnsupported = true
                emitLog("Charge limit not supported on this kernel: $target")
            }
        } else if (batteryPct <= 60 && chargeLimitPaused != false) {
            val (ok, target) = RootHelper.setChargingEnabled(true, ineffectiveChargeTargets, lastChargeTarget)
            if (ok) {
                chargeLimitPaused = false
                lastChargeTarget = target
                emitLog("Charge limit: $batteryPct% -> resumed charging ($target)")
            } else {
                chargeLimitUnsupported = true
                emitLog("Charge limit not supported on this kernel: $target")
            }
        }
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
            val retriedBackup = AtomicBoolean(false)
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
                        if (pairMqttClient === localPm && config.mqttBrokerUrl.isBlank() && retriedBackup.compareAndSet(false, true)) {
                            scope.launch {
                                delay(400)
                                if (pairMqttClient === localPm) localPm?.connect()
                            }
                        }
                    }
                },
                onLog = { emitLog(it) }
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
    }

    private fun redeemPairSession(candidate: String, mode: String): JSONObject? {
        val relayToken = activeRelayClientToken
        if ((mode == "cf" || mode == "vps") && relayToken.isBlank()) return null
        if (!pairStore.redeem(candidate, mode)) return null
        pairExpiryJob?.cancel()
        pairExpiryJob = null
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
            put("audio_backend", if (SharedHelpers.isMediaTekHal()) "mtk_webrtc_incall" else "aosp_webrtc_incall")
            put("battery_pct", bat.pct)
            put("is_charging", bat.plugged)
            put("battery_temp_c", bat.tempC)
            put("wifi_connected", wifiOk)
            put("net_type", netType)
            put("wifi_rssi", rssi ?: JSONObject.NULL)
            put("routing_mode", config.routingMode)
            put("charge_limit_enabled", config.chargeLimitEnabled)
            if (BridgeUpdateServer.lastOtaStatus.isNotBlank()) put("last_ota_status", BridgeUpdateServer.lastOtaStatus)
            put("sims", dualSim.buildSimsJson())
        }
    }

    private fun pushSyncOverWs() {
        val isMqtt = activeMode == "mqtt"
        val callsLimit = if (isMqtt) 50 else 100
        val smsLimit = if (isMqtt) 50 else 100
        val contactsLimit = if (isMqtt) 150 else 500
        val calls = telephony.readRecentCalls(callsLimit)
        sendPeer("sync.calls", JSONObject().put("items", calls))
        val readIds = config.readSmsIds()
        val sms = telephony.readRecentSms(smsLimit)
        for (i in 0 until sms.length()) {
            val o = sms.optJSONObject(i) ?: continue
            if (o.optString("external_id") in readIds) o.put("is_read", true)
        }
        sendPeer("sync.sms", JSONObject().put("items", sms))
        val contacts = telephony.readContacts(contactsLimit)
        sendPeer("sync.contacts", JSONObject().put("items", contacts).put("is_partial", isMqtt))
        emitLog("WS/MQTT sync sent: calls=${calls.length()}, SMS=${sms.length()}, contacts=${contacts.length()}")
    }

    private fun matchThreadSmsIds(items: JSONArray, slot: Int, targetAddr: String, upToTs: Long): List<String> {
        fun key(s: String): String {
            val d = s.filter { it.isDigit() }
            return if (d.length >= 7) d.takeLast(10) else s.trim().lowercase()
        }
        val want = key(targetAddr)
        val out = mutableListOf<String>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            if (o.optInt("sim_slot", -1) != slot) continue
            if (o.optLong("ts", Long.MAX_VALUE) > upToTs + 60_000L) continue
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
        if (chargeLimitPaused == true) {
            chargeLimitPaused = false
            val skip = ineffectiveChargeTargets.toSet()
            val pref = lastChargeTarget
            Thread { runCatching { RootHelper.setChargingEnabled(true, skip, pref) } }.start()
        }
        // Preserve active-call silence if BridgeService is restarted mid-call; restoreRinger() clears it on hangup.
        if (BridgeInCallService.currentCall == null) {
            BridgeInCallService.resetHalMutes(this)
            runCatching { (getSystemService(AUDIO_SERVICE) as AudioManager).isMicrophoneMute = false }
        }
        cancelPairSession()
        mqttReconnectJob?.cancel()
        mqttClient?.disconnect()
        mqttClient = null
        relayClient?.disconnect()
        relayClient = null
        pairCfHttp?.dispatcher?.executorService?.shutdown()
        pairCfHttp?.connectionPool?.evictAll()
        pairCfHttp = null
        updateServer?.stop()
        updateServer = null
        runCatching { p2pServer?.stop(500) }
        webRtc.release()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
