package ru.gsmbridge.client

import android.app.Application
import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.gsmbridge.shared.ChannelProbes
import ru.gsmbridge.shared.PairQrShared
import java.net.InetAddress
import java.net.ServerSocket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AuditRegressionTest {

    private fun withLoopbackServer(
        handler: (path: String) -> Triple<String, String, String>,
        block: (baseUrl: String) -> Unit
    ) {
        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            ss.soTimeout = 3_000
            while (!ss.isClosed) {
                val sock = runCatching { ss.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        s.soTimeout = 2_000
                        val ins = s.getInputStream()
                        val hdr = StringBuilder()
                        while (hdr.length < 8192 && !hdr.endsWith("\r\n\r\n")) {
                            val b = ins.read()
                            if (b < 0) break
                            hdr.append(b.toChar())
                        }
                        val firstLine = hdr.toString().substringBefore("\r\n")
                        val path = firstLine.split(' ').getOrNull(1).orEmpty()
                        val (status, contentType, body) = handler(path)
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.US_ASCII))
                            write(bytes)
                            flush()
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            block("http://127.0.0.1:${ss.localPort}")
        } finally {
            runCatching { ss.close() }
            t.join(2_000)
        }
    }

    @Test
    fun probeRelayStatus_parsesJsonRejectsCaptivePortalHandles401And404Fallback() {
        withLoopbackServer({ path ->
            assertEquals("/status", path)
            Triple("200 OK", "application/json", """{"ok":true,"auth":true,"phone_online":true}""")
        }) { baseUrl ->
            val res = ChannelProbes.probeRelayStatus(baseUrl, "tok", timeoutMs = 2_000)
            assertTrue("Expected ok=true, got $res", res.ok)
            assertEquals("status_online", res.detail)
            assertEquals(true, res.phoneOnline)
        }

        withLoopbackServer({ _ ->
            Triple("200 OK", "application/json", """{"ok":true,"auth":true,"phone_online":false}""")
        }) { baseUrl ->
            val res = ChannelProbes.probeRelayStatus(baseUrl, "tok", timeoutMs = 2_000)
            assertTrue("Expected ok=true, got $res", res.ok)
            assertEquals("status_waiting", res.detail)
            assertEquals(false, res.phoneOnline)
        }

        withLoopbackServer({ _ ->
            Triple("200 OK", "text/html; charset=utf-8", "<!doctype html><html><body>Captive Portal Login</body></html>")
        }) { baseUrl ->
            val res = ChannelProbes.probeRelayStatus(baseUrl, "tok", timeoutMs = 2_000)
            assertFalse("Captive portal HTML must be rejected, got $res", res.ok)
        }

        withLoopbackServer({ _ ->
            Triple("401 Unauthorized", "application/json", """{"ok":false,"error":"unauthorized"}""")
        }) { baseUrl ->
            val res = ChannelProbes.probeRelayStatus(baseUrl, "tok", timeoutMs = 2_000)
            assertFalse(res.ok)
            assertEquals(false, res.authOk)
        }

        withLoopbackServer({ path ->
            when (path) {
                "/status" -> Triple("404 Not Found", "application/json", """{"ok":false}""")
                "/healthz" -> Triple("200 OK", "application/json", """{"ok":true}""")
                else -> Triple("404 Not Found", "text/plain", "not found")
            }
        }) { baseUrl ->
            val res = ChannelProbes.probeRelayStatus(baseUrl, "tok", timeoutMs = 2_000)
            assertTrue("Expected 404 fallback to JSON /healthz to succeed, got $res", res.ok)
        }

        withLoopbackServer({ path ->
            when (path) {
                "/status" -> Triple("404 Not Found", "text/plain", "not found")
                "/healthz" -> Triple("200 OK", "text/html", "<html><body>Captive Portal</body></html>")
                else -> Triple("404 Not Found", "text/plain", "not found")
            }
        }) { baseUrl ->
            val res = ChannelProbes.probeRelayStatus(baseUrl, "tok", timeoutMs = 2_000)
            assertFalse("Expected 404 fallback to HTML /healthz to be rejected, got $res", res.ok)
        }
    }

    @Test
    fun isAllowedGithubUrl_acceptsAllowedHttpsAndRejectsUnsafeUrls() {
        assertTrue(AppUpdater.isAllowedGithubUrl("https://github.com/mklkn/tone/releases/download/v1.0.0/tone-client.apk".toHttpUrl()))
        assertTrue(AppUpdater.isAllowedGithubUrl("https://api.github.com/repos/mklkn/tone/releases/latest".toHttpUrl()))
        assertTrue(AppUpdater.isAllowedGithubUrl("https://objects.githubusercontent.com/github-production-release-asset-123/a.apk".toHttpUrl()))
        assertTrue(AppUpdater.isAllowedGithubUrl("https://release-assets.githubusercontent.com/github-production-release-asset-123/a.apk".toHttpUrl()))

        assertFalse(AppUpdater.isAllowedGithubUrl("http://github.com/mklkn/tone/releases/latest".toHttpUrl()))
        assertFalse(AppUpdater.isAllowedGithubUrl("https://github.com:8443/mklkn/tone/releases/latest".toHttpUrl()))
        assertFalse(AppUpdater.isAllowedGithubUrl("https://evil.example.com/mklkn/tone/releases/latest".toHttpUrl()))
        assertFalse(AppUpdater.isAllowedGithubUrl("https://github.com.evil.com/mklkn/tone".toHttpUrl()))
        assertFalse(AppUpdater.isAllowedGithubUrl("https://github.com/mklkn/tone/%2e%2e%2fother".toHttpUrl()))
        assertFalse(AppUpdater.isAllowedGithubUrl("https://github.com/mklkn/tone/..%2fother".toHttpUrl()))
        assertFalse(AppUpdater.isAllowedGithubUrl("https://github.com/mklkn/tone/foo%2ebar".toHttpUrl()))
        assertFalse(AppUpdater.isAllowedGithubUrl("https://user:pass@github.com/mklkn/tone".toHttpUrl()))
    }

    @Test
    fun clientPrefs_cfPhoneToken_corruptCiphertextReturnsEmptyString() {
        val ctx = RuntimeEnvironment.getApplication()
        val rawPrefs = ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE)
        rawPrefs.edit().clear().commit()
        rawPrefs.edit().putString("cf_phone_token_enc", "v1:corrupt:payload").commit()

        val clientPrefs = ClientPrefs(ctx)
        assertEquals("", clientPrefs.cfPhoneToken)

        // Setting via property must also never echo raw v1: ciphertext back as token
        clientPrefs.cfPhoneToken = "v1:corrupt:payload"
        assertEquals("", clientPrefs.cfPhoneToken)
    }

    @Test
    fun pairClaimer_rejectsNonTailscaleP2pIps() {
        val exp = System.currentTimeMillis() + 60_000L
        for (addr in listOf("192.168.1.10:8765", "8.8.8.8:8765", "[2001:db8::1]:8765")) {
            val payload = PairQrShared.PairPayload(
                mode = "p2p",
                addr = addr,
                pairKey = "test-one-time-key",
                mqttBroker = "",
                expMs = exp
            )
            val err = PairClaimer.claim(payload).exceptionOrNull()
            assertTrue("Expected PairClaimException for $addr, got $err", err is PairClaimer.PairClaimException)
            assertEquals(
                PairClaimer.ErrorCode.NON_TAILSCALE_P2P,
                (err as PairClaimer.PairClaimException).code
            )
        }
    }

    @Test
    fun appUpdater_resolveReleaseTagViaRedirects_handlesMultiHopRenameAndRejectsOffGithub() {
        val ss = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            ss.soTimeout = 3_000
            while (!ss.isClosed) {
                val sock = runCatching { ss.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        s.soTimeout = 2_000
                        val ins = s.getInputStream()
                        val hdr = StringBuilder()
                        while (hdr.length < 8192 && !hdr.endsWith("\r\n\r\n")) {
                            val b = ins.read()
                            if (b < 0) break
                            hdr.append(b.toChar())
                        }
                        val path = hdr.toString().substringBefore("\r\n").split(' ').getOrNull(1).orEmpty()
                        val (status, loc) = when (path) {
                            "/mklkn/tone/releases/latest" -> "301 Moved Permanently" to "/mklkn/tone-remote-sim/releases/latest"
                            "/mklkn/tone-remote-sim/releases/latest" -> "302 Found" to "/mklkn/tone-remote-sim/releases/tag/v1.1.4"
                            "/evil/releases/latest" -> "302 Found" to "https://evil.example.com/releases/tag/v9.9.9"
                            else -> "404 Not Found" to ""
                        }
                        val resp = buildString {
                            append("HTTP/1.1 $status\r\n")
                            if (loc.isNotEmpty()) append("Location: $loc\r\n")
                            append("Content-Length: 0\r\nConnection: close\r\n\r\n")
                        }
                        s.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.US_ASCII))
                            flush()
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val client = okhttp3.OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val base = "http://127.0.0.1:${ss.localPort}"
            val localOnly: (okhttp3.HttpUrl) -> Boolean = { it.host == "127.0.0.1" }
            val resolved = AppUpdater.resolveReleaseTagViaRedirects(
                client = client,
                initialUrl = "$base/mklkn/tone/releases/latest",
                fallbackRepo = "mklkn/tone",
                urlValidator = localOnly
            )
            assertEquals("mklkn/tone-remote-sim" to "v1.1.4", resolved)

            val offHost = runCatching {
                AppUpdater.resolveReleaseTagViaRedirects(
                    client = client,
                    initialUrl = "$base/evil/releases/latest",
                    fallbackRepo = "mklkn/tone",
                    urlValidator = localOnly
                )
            }
            assertTrue("Expected off-host redirect to fail", offHost.isFailure)
            assertTrue(offHost.exceptionOrNull()?.message.orEmpty().contains("Disallowed"))
        } finally {
            runCatching { ss.close() }
            t.join(2_000)
        }
    }

    @Test
    fun callNotifications_useCallStyleWithIncomingAndOngoingActions() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ClientPrefs(ctx)
        val ringing = CallSnapshot(
            callId = "c1",
            number = "+79991234567",
            contact = "Alice",
            simSlot = 0,
            state = "ringing",
            direction = "incoming"
        )
        val inNotif = ClientNotifications.buildIncomingCallNotification(ctx, prefs, ringing)
        assertEquals(
            "android.app.Notification\$CallStyle",
            inNotif.extras.getString(android.app.Notification.EXTRA_TEMPLATE)
        )
        assertEquals(ClientNotifications.CHANNEL_INCOMING_CALL, inNotif.channelId)
        assertTrue(inNotif.fullScreenIntent != null)
        assertTrue(inNotif.extras.getParcelable(android.app.Notification.EXTRA_ANSWER_INTENT, android.app.PendingIntent::class.java) != null)
        assertTrue(inNotif.extras.getParcelable(android.app.Notification.EXTRA_DECLINE_INTENT, android.app.PendingIntent::class.java) != null)

        val active = ringing.copy(state = "active", connectedAtMs = System.currentTimeMillis() - 10_000L, muted = false)
        val ongoingUnmuted = ClientNotifications.buildServiceNotification(
            context = ctx,
            prefs = prefs,
            snap = active,
            fallbackText = "Connected",
            audioRoute = AudioRoute.EARPIECE,
            isBluetoothAudio = false,
            hasLocalAudio = true
        )
        assertEquals(ClientNotifications.CHANNEL_ONGOING_CALL, ongoingUnmuted.channelId)
        assertEquals(
            "android.app.Notification\$CallStyle",
            ongoingUnmuted.extras.getString(android.app.Notification.EXTRA_TEMPLATE)
        )
        assertTrue(ongoingUnmuted.extras.getParcelable(android.app.Notification.EXTRA_HANG_UP_INTENT, android.app.PendingIntent::class.java) != null)
        assertTrue(ongoingUnmuted.extras.getBoolean(android.app.Notification.EXTRA_SHOW_CHRONOMETER))
        val unmutedLabels = ongoingUnmuted.actions.map { it.title.toString() }
        assertTrue("Expected Mute action in $unmutedLabels", ctx.getString(R.string.notif_action_mute) in unmutedLabels)
        assertTrue("Expected Speaker action in $unmutedLabels", ctx.getString(R.string.notif_action_speaker) in unmutedLabels)

        val ongoingMutedBt = ClientNotifications.buildServiceNotification(
            context = ctx,
            prefs = prefs,
            snap = active.copy(muted = true),
            fallbackText = "Connected",
            audioRoute = AudioRoute.HEADSET,
            isBluetoothAudio = true,
            hasLocalAudio = true
        )
        val mutedBtLabels = ongoingMutedBt.actions.map { it.title.toString() }
        assertTrue("Expected Unmute action in $mutedBtLabels", ctx.getString(R.string.notif_action_unmute) in mutedBtLabels)
        assertTrue("Expected Bluetooth action in $mutedBtLabels", "Bluetooth" in mutedBtLabels)

        val answeredOnServer = ClientNotifications.buildServiceNotification(
            context = ctx,
            prefs = prefs,
            snap = active,
            fallbackText = "Connected",
            hasLocalAudio = false
        )
        assertTrue(answeredOnServer.extras.getParcelable(android.app.Notification.EXTRA_HANG_UP_INTENT, android.app.PendingIntent::class.java) != null)
        val serverLabels = answeredOnServer.actions.orEmpty().map { it.title.toString() }
        assertFalse(ctx.getString(R.string.notif_action_mute) in serverLabels)
        assertFalse(ctx.getString(R.string.notif_action_speaker) in serverLabels)
    }

    @Test
    @Config(sdk = [30])
    fun callNotifications_api30OngoingKeepsHangupMuteAndSpeakerActions() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ClientPrefs(ctx)
        val active = CallSnapshot(
            callId = "c2",
            number = "+79991234567",
            contact = "Bob",
            simSlot = 0,
            state = "active",
            direction = "outgoing",
            connectedAtMs = System.currentTimeMillis() - 5_000L,
            muted = false
        )
        val full = ClientNotifications.buildServiceNotification(
            context = ctx,
            prefs = prefs,
            snap = active,
            fallbackText = "Connected",
            audioRoute = AudioRoute.EARPIECE,
            isBluetoothAudio = false,
            hasLocalAudio = true
        )
        val labels = full.actions.orEmpty().map { it.title.toString() }
        assertEquals(
            listOf(
                ctx.getString(R.string.call_btn_hangup),
                ctx.getString(R.string.notif_action_mute),
                ctx.getString(R.string.notif_action_speaker)
            ),
            labels
        )

        val serverOnly = ClientNotifications.buildServiceNotification(
            context = ctx,
            prefs = prefs,
            snap = active,
            fallbackText = "Connected",
            hasLocalAudio = false
        )
        assertEquals(
            listOf(ctx.getString(R.string.call_btn_hangup)),
            serverOnly.actions.orEmpty().map { it.title.toString() }
        )
    }

    @Test
    fun resolveNotificationAnswerAction_coversLockedMicAndTurnStates() {
        assertEquals(
            ClientLogic.NotificationAnswerAction.ANSWER_BLOCKED_SHOW_UI,
            ClientLogic.resolveNotificationAnswerAction(isLocked = false, hasMicPerm = true, blockedNoTurn = true)
        )
        assertEquals(
            ClientLogic.NotificationAnswerAction.ANSWER_BLOCKED_SHOW_UI,
            ClientLogic.resolveNotificationAnswerAction(isLocked = true, hasMicPerm = false, blockedNoTurn = true)
        )
        assertEquals(
            ClientLogic.NotificationAnswerAction.ANSWER_DIRECT,
            ClientLogic.resolveNotificationAnswerAction(isLocked = false, hasMicPerm = true, blockedNoTurn = false)
        )
        assertEquals(
            ClientLogic.NotificationAnswerAction.OPEN_UI_AUTO_ANSWER,
            ClientLogic.resolveNotificationAnswerAction(isLocked = true, hasMicPerm = true, blockedNoTurn = false)
        )
        assertEquals(
            ClientLogic.NotificationAnswerAction.OPEN_UI_ONLY,
            ClientLogic.resolveNotificationAnswerAction(isLocked = false, hasMicPerm = false, blockedNoTurn = false)
        )
        assertEquals(
            ClientLogic.NotificationAnswerAction.OPEN_UI_ONLY,
            ClientLogic.resolveNotificationAnswerAction(isLocked = true, hasMicPerm = false, blockedNoTurn = false)
        )
    }

    @Test
    fun otaDataChannelSender_retriesTransientBackpressureAndCloseErrorsOnly() {
        for (err in listOf(
            "dc_open_timeout",
            "ice_failed",
            "offer_send_failed",
            "dc_backpressure_timeout",
            "dc_closed_mid_transfer",
            "dc_chunk_send_failed",
            "dc_eof_send_failed"
        )) {
            assertTrue("Expected retryable error: $err", OtaDataChannelSender.shouldRetryDataChannelError(err))
        }
        for (err in listOf("", "invalid_size", "payload_overflow", "size_mismatch", "sha256_mismatch")) {
            assertFalse("Expected non-retryable error: $err", OtaDataChannelSender.shouldRetryDataChannelError(err))
        }
    }
}
