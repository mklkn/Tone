package ru.gsmbridge.client

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class ClientLogicTest {

    @Test
    fun optCleanString_handlesNullAndLiteralNull() {
        val o = JSONObject()
        o.put("missing_check", JSONObject.NULL)
        o.put("literal_null", "null")
        o.put("blank", "   ")
        o.put("real", "  Мама ")

        assertNull(ClientLogic.optCleanString(o, "missing_check"))
        assertNull(ClientLogic.optCleanString(o, "literal_null"))
        assertNull(ClientLogic.optCleanString(o, "blank"))
        assertNull(ClientLogic.optCleanString(o, "absent"))
        assertEquals("Мама", ClientLogic.optCleanString(o, "real"))
    }

    @Test
    fun formatOnlineNotification_formatsBatteryAndCharge() {
        assertEquals("🟢", ClientLogic.formatOnlineNotification(null, false))
        assertEquals("🟢", ClientLogic.formatOnlineNotification(-1, true))
        assertEquals("🟢 74%", ClientLogic.formatOnlineNotification(74, false))
        assertEquals("🟢 74% ⚡", ClientLogic.formatOnlineNotification(74, true))
    }

    @Test
    fun shouldIgnoreReplaceActiveCall_guardsActiveOnly() {
        assertFalse(ClientLogic.shouldIgnoreReplaceActiveCall(null, "idle"))
        assertFalse(ClientLogic.shouldIgnoreReplaceActiveCall("", "active"))
        assertFalse(ClientLogic.shouldIgnoreReplaceActiveCall("call-1", "idle"))
        assertTrue(ClientLogic.shouldIgnoreReplaceActiveCall("call-1", "ringing"))
        assertTrue(ClientLogic.shouldIgnoreReplaceActiveCall("call-1", "active"))
    }

    @Test
    fun extractOtpCode_extractsAndAvoidsFalsePositives() {
        assertEquals("482910", ClientLogic.extractOtpCode("Никому не сообщайте код подтверждения: 482910"))
        assertEquals("7319", ClientLogic.extractOtpCode("Your verification code is 7319."))
        assertEquals("559012", ClientLogic.extractOtpCode("559012 — ваш код для входа"))
        assertEquals("9042", ClientLogic.extractOtpCode("OTP 9042"))
        // 3DS bank SMS with amount before OTP must skip amount and still extract OTP
        assertEquals("839201", ClientLogic.extractOtpCode("Код подтверждения операции 1500р: 839201"))
        assertEquals("441902", ClientLogic.extractOtpCode("Покупка *4512 на 1500 руб. Пароль: 441902"))
        // Phone number fragments must not be mistaken for OTP
        assertNull(ClientLogic.extractOtpCode("Поддержка: 8-800-555-3535, код ошибки нет"))
        assertNull(ClientLogic.extractOtpCode("Встретимся в 2026 году"))
        assertNull(ClientLogic.extractOtpCode("Звоните по номеру +79991234567 или 1234"))
        assertNull(ClientLogic.extractOtpCode("Списано 1500 и остаток 4200 руб."))
        assertNull(ClientLogic.extractOtpCode("   "))
    }

    @Test
    fun formatDateHeader_formatsTodayYesterdayAndOlder() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 20, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val yesterday = now - 24 * 3600_000L
        val older = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 15, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        assertEquals("Сегодня", ClientLogic.formatDateHeader(now, now))
        assertEquals("Вчера", ClientLogic.formatDateHeader(yesterday, now))
        assertTrue(ClientLogic.formatDateHeader(older, now).startsWith("15 "))
    }

    @Test
    fun shouldEmitAlert_respectsCooldown() {
        val t0 = 1_000_000L
        assertTrue(ClientLogic.shouldEmitAlert(0L, t0))
        assertFalse(ClientLogic.shouldEmitAlert(t0, t0 + 10 * 60_000L))
        assertTrue(ClientLogic.shouldEmitAlert(t0, t0 + 30 * 60_000L))
    }

    @Test
    fun buildWsUrl_supportsP2pAndVpsModes() {
        assertEquals("ws://100.64.1.2:8765/", ClientLogic.buildWsUrl("p2p", "100.64.1.2:8765"))
        assertEquals("ws://100.64.1.2:8765/", ClientLogic.buildWsUrl("p2p", "ws://100.64.1.2:8765/"))
        assertEquals("ws://100.64.1.2:8765/", ClientLogic.buildWsUrl("p2p", "http://100.64.1.2:8765/"))
        assertEquals("ws://100.64.1.2:8765/", ClientLogic.buildWsUrl("p2p", "https://100.64.1.2:8765/"))
        assertEquals(
            "wss://example.com/ws/bridge/web",
            ClientLogic.buildWsUrl("vps", "https://example.com/")
        )
        assertEquals(
            "wss://example.com/ws/bridge/web",
            ClientLogic.buildWsUrl("vps", "http://example.com/")
        )
        assertEquals(
            "ws://127.0.0.1:8080/ws/bridge/web",
            ClientLogic.buildWsUrl("vps", "http://127.0.0.1:8080")
        )
        assertEquals(
            "ws://[::1]:8080/ws/bridge/web",
            ClientLogic.buildWsUrl("vps", "http://[::1]:8080")
        )
        assertEquals(
            "wss://127.0.0.1.evil.com/ws/bridge/web",
            ClientLogic.buildWsUrl("vps", "http://127.0.0.1.evil.com")
        )
        assertEquals(
            "wss://my-localhost.org/ws/bridge/web",
            ClientLogic.buildWsUrl("vps", "ws://my-localhost.org")
        )
        assertEquals(
            "wss://example.com/ws/custom",
            ClientLogic.buildWsUrl("vps", "wss://example.com/ws/custom")
        )
        assertEquals(
            "wss://relay.example.workers.dev/ws/bridge/web",
            ClientLogic.buildWsUrl("cf", "https://relay.example.workers.dev/")
        )
    }

    @Test
    fun backoffDelayMs_progressesFastForTransientDrops() {
        assertEquals(500L, ClientLogic.backoffDelayMs(0))
        assertEquals(1_500L, ClientLogic.backoffDelayMs(1))
        assertEquals(4_000L, ClientLogic.backoffDelayMs(2))
        assertEquals(4_000L, ClientLogic.backoffDelayMs(5))
    }

    @Test
    fun notificationKey_normalizesPhonesAndAlphaSenders() {
        assertEquals("9991234567", ClientLogic.notificationKey("+7 (999) 123-45-67"))
        assertEquals("9991234567", ClientLogic.notificationKey("89991234567"))
        assertEquals("mts", ClientLogic.notificationKey("  MTS "))
        assertEquals("900", ClientLogic.notificationKey("900"))
    }

    @Test
    fun isUnansweredIncoming_distinguishesMissedFromRejectedAndAnswered() {
        assertTrue(ClientLogic.isUnansweredIncoming("incoming", 0L, "ended", "c1", null))
        assertTrue(ClientLogic.isUnansweredIncoming("incoming", 0L, "missed", "c1", "c1"))
        assertFalse(ClientLogic.isUnansweredIncoming("incoming", 0L, "ended", "c1", "c1"))
        assertFalse(ClientLogic.isUnansweredIncoming("incoming", 1000L, "ended", "c1", null))
        assertFalse(ClientLogic.isUnansweredIncoming("outgoing", 0L, "ended", "c1", null))
        assertFalse(ClientLogic.isUnansweredIncoming("", 0L, "ended", "c1", null))
    }

    @Test
    fun normalizePhone_dialSmsAndBridgeUpdateUrl_work() {
        assertEquals("+79991234567", ClientLogic.normalizePhone(" +7 (999) 123-45-67 "))
        assertEquals("89991234567", ClientLogic.normalizePhone("8\u00A0999 123–45—67"))
        assertEquals("1234", ClientLogic.normalizePhone("12+34."))
        assertEquals("+79991234567", ClientLogic.normalizeDialNumber("+7 (999) 123-45-67"))
        assertEquals("*100#", ClientLogic.normalizeDialNumber(" * 100 # "))
        assertEquals("T-Bank", ClientLogic.normalizeSmsAddress(" T-Bank "))
        assertEquals("MTS", ClientLogic.normalizeSmsAddress("MTS"))
        assertEquals("+79991234567", ClientLogic.normalizeSmsAddress("+7 (999) 123-45-67"))
        assertEquals("http://100.64.1.2:8766/update", ClientLogic.buildBridgeUpdateUrl("100.64.1.2:8765"))
        assertEquals("http://100.64.1.2:8766/update", ClientLogic.buildBridgeUpdateUrl("http://100.64.1.2:8765/"))
        assertEquals("http://100.64.1.2:9001/update", ClientLogic.buildBridgeUpdateUrl("ws://100.64.1.2:9000/"))
        assertEquals("http://[fd7a:115c:a1e0::1]:8766/update", ClientLogic.buildBridgeUpdateUrl("fd7a:115c:a1e0::1"))
        assertEquals("http://[fd7a:115c:a1e0::1]:9001/update", ClientLogic.buildBridgeUpdateUrl("[fd7a:115c:a1e0::1]:9000"))
        assertEquals(null, ClientLogic.buildBridgeUpdateUrl("   "))
    }

    @Test
    fun githubUpdaterHelpers_parseRepoCompareVersionsAndFindAssets() {
        assertEquals("alice/tone", ClientLogic.normalizeGithubRepo("alice/tone"))
        assertEquals("alice/tone", ClientLogic.normalizeGithubRepo("https://github.com/alice/tone.git/"))
        assertNull(ClientLogic.normalizeGithubRepo("not a repo"))
        assertTrue(ClientLogic.isNewerVersion("v0.4.1", "0.4.0-silent-relay"))
        assertTrue(ClientLogic.isNewerVersion("v1.0.0", "0.9.9"))
        assertFalse(ClientLogic.isNewerVersion("v0.4.0", "0.4.0-silent-relay"))
        assertFalse(ClientLogic.isNewerVersion("v0.3.9", "0.4.0"))
        assertFalse(ClientLogic.isServerUpdateAvailable(true, "v1.0.0", null))
        assertFalse(ClientLogic.isServerUpdateAvailable(true, "v1.0.0", ""))
        assertFalse(ClientLogic.isServerUpdateAvailable(true, "v1.0.0", "1.0.0"))
        assertTrue(ClientLogic.isServerUpdateAvailable(true, "v1.0.1", "1.0.0"))
        assertFalse(ClientLogic.isServerUpdateAvailable(false, "v1.0.1", "1.0.0"))

        val assets = """[
            {"name":"tone-client.apk","browser_download_url":"https://example.com/c.apk","digest":"sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"},
            {"name":"tone-server-v0.4.1.apk","browser_download_url":"https://example.com/s.apk"}
        ]"""
        val c = ClientLogic.findReleaseAsset(assets, "tone-client")
        assertEquals("tone-client.apk", c?.name)
        assertEquals("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", c?.sha256)
        val s = ClientLogic.findReleaseAsset(assets, "tone-server")
        assertEquals("tone-server-v0.4.1.apk", s?.name)
        assertNull(s?.sha256)
        val zipOnlyAssets = """[
            {"name":"tone-client-v1.0.0.zip","browser_download_url":"https://example.com/c.zip"},
            {"name":"tone-server-privapp-v1.0.0.zip","browser_download_url":"https://example.com/s.zip"}
        ]"""
        assertNull(ClientLogic.findReleaseAsset(zipOnlyAssets, "tone-client"))
        assertEquals("tone-server-privapp-v1.0.0.zip", ClientLogic.findReleaseAsset(zipOnlyAssets, "tone-server")?.name)
        assertNull(ClientLogic.findReleaseAsset(assets, "missing"))
    }

    @Test
    fun isLowBattery_triggersAt15OrBelowOnlyWhenDischarging() {
        assertTrue(ClientLogic.isLowBattery(15, false))
        assertTrue(ClientLogic.isLowBattery(5, false))
        assertFalse(ClientLogic.isLowBattery(16, false))
        assertFalse(ClientLogic.isLowBattery(10, true))
        assertFalse(ClientLogic.isLowBattery(-1, false))
    }

    @Test
    fun findReleaseAsset_acceptsUppercaseSha256AndRejectsInvalidDigest() {
        val upper = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        val assets = """[
            {"name":"tone-client.apk","browser_download_url":"https://example.com/c.apk","digest":"SHA256:$upper"},
            {"name":"tone-server.apk","browser_download_url":"https://example.com/s.apk","digest":"sha256:not-a-valid-hex"}
        ]"""
        assertEquals(upper.lowercase(), ClientLogic.findReleaseAsset(assets, "tone-client")?.sha256)
        assertNull(ClientLogic.findReleaseAsset(assets, "tone-server")?.sha256)
    }

    @Test
    fun extractServerApkAndSha256_acceptsApkAndMagiskZipAndRejectsRandomZip() {
        val dir = java.nio.file.Files.createTempDirectory("tone-apk-test").toFile()
        try {
            fun makeZip(name: String, entry: String, content: ByteArray): java.io.File {
                val f = java.io.File(dir, name)
                java.util.zip.ZipOutputStream(java.io.FileOutputStream(f)).use { z ->
                    z.putNextEntry(java.util.zip.ZipEntry(entry))
                    z.write(content)
                    z.closeEntry()
                }
                return f
            }
            val outApk = java.io.File(dir, "out.apk")
            val apkFile = makeZip("srv.apk", "AndroidManifest.xml", "manifest".toByteArray())
            val (picked, sha1) = AppUpdater.extractServerApkAndSha256(apkFile, outApk)
            assertEquals(apkFile, picked)
            assertEquals(64, sha1.length)

            val fakeInner = "fake-apk-bytes".toByteArray()
            val magiskZip = makeZip("mod.zip", "system/priv-app/GsmBridge/GsmBridge.apk", fakeInner)
            val (extracted, sha2) = AppUpdater.extractServerApkAndSha256(magiskZip, outApk)
            assertEquals(outApk, extracted)
            assertEquals(String(fakeInner), extracted.readText())
            assertEquals(64, sha2.length)

            val badZip = makeZip("random.zip", "readme.txt", "nope".toByteArray())
            assertTrue(runCatching { AppUpdater.extractServerApkAndSha256(badZip, outApk) }.isFailure)

            // Oversized raw APK must be rejected when maxBytes is exceeded
            assertTrue(runCatching { AppUpdater.extractServerApkAndSha256(apkFile, outApk, maxBytes = 10L) }.isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun evaluateOtaTelemetry_waitsForRestartOrNewError() {
        val now = 1_000_000L
        val until = now + 90_000L
        assertNull(ClientService.evaluateOtaTelemetry(0L, true, "", now, "0.5.2", ""))
        assertNull(ClientService.evaluateOtaTelemetry(until, true, "", until + 1, "0.5.2", ""))
        assertNull(ClientService.evaluateOtaTelemetry(until, false, "", now, "0.5.2", ""))
        assertNull(ClientService.evaluateOtaTelemetry(until, false, "exit=1: old", now, "0.5.2", "exit=1: old"))
        assertEquals(
            "Обновление не установлено (Tone Server v0.5.2; OTA: exit=1: fail)",
            ClientService.evaluateOtaTelemetry(until, false, "exit=1: old", now, "0.5.2", "exit=1: fail")
        )
        assertEquals(
            "Обновление установлено: Tone Server v0.5.3",
            ClientService.evaluateOtaTelemetry(until, true, "exit=1: old", now, "0.5.3", "")
        )
        assertEquals(
            "Обновление установлено: Tone Server v0.5.4",
            ClientService.evaluateOtaTelemetry(until, false, "", now, "0.5.4", "", prevServerVersion = "0.5.3")
        )
        assertNull(
            ClientService.evaluateOtaTelemetry(until, false, "", now, "0.5.3", "", prevServerVersion = "0.5.3")
        )
    }

    @Test
    fun pushServerApk_reportsProgressAndBlocksHttpRedirects() {
        val dir = java.nio.file.Files.createTempDirectory("tone-push-test").toFile()
        val payload = ByteArray(40 * 1024) { it.toByte() }
        val apk = java.io.File(dir, "srv.apk").apply { writeBytes(payload) }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

        fun serveOnce(statusLine: String, extraHeaders: String, body: String): Pair<Int, Thread> {
            val ss = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
            val port = ss.localPort
            val t = Thread {
                ss.use { server ->
                    // Connection 1: GET /update/manifest (legacy server returns 404 -> fallback to raw POST)
                    // Connection 2: POST /update -> returns requested statusLine/body
                    repeat(2) {
                        val sock = runCatching { server.accept() }.getOrNull() ?: return@repeat
                        sock.use { s ->
                            val ins = s.getInputStream()
                            val hdr = StringBuilder()
                            while (hdr.length < 8192 && !hdr.endsWith("\r\n\r\n")) {
                                val b = ins.read()
                                if (b < 0) break
                                hdr.append(b.toChar())
                            }
                            val firstLine = hdr.toString().substringBefore("\r\n")
                            val len = Regex("(?i)content-length:\\s*(\\d+)").find(hdr)?.groupValues?.get(1)?.toInt() ?: 0
                            var rem = len
                            val buf = ByteArray(8192)
                            while (rem > 0) {
                                val n = ins.read(buf, 0, minOf(buf.size, rem))
                                if (n < 0) break
                                rem -= n
                            }
                            val isManifest = firstLine.startsWith("GET /update/manifest")
                            val respStatus = if (isManifest) "404 Not Found" else statusLine
                            val respExtra = if (isManifest) "Content-Type: application/json\r\n" else extraHeaders
                            val respBody = if (isManifest) """{"ok":false,"detail":"not_found"}""" else body
                            val respBytes = respBody.toByteArray(Charsets.UTF_8)
                            s.getOutputStream().apply {
                                write("HTTP/1.1 $respStatus\r\n$respExtra Content-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n".replace("\r\n ", "\r\n").toByteArray(Charsets.US_ASCII))
                                write(respBytes)
                                flush()
                            }
                        }
                    }
                }
            }.apply { start() }
            return port to t
        }

        try {
            val (okPort, okThread) = serveOnce("200 OK", "Content-Type: application/json\r\n", """{"ok":true}""")
            val seen = mutableListOf<Int>()
            var infoMode = ""
            val out = AppUpdater.pushServerApk(
                p2pAddr = "127.0.0.1:${okPort - 1}",
                token = "tok",
                apkFile = apk,
                sha256 = sha,
                onTransferInfo = { mode, _, _ -> infoMode = mode },
                onProgress = { seen.add(it) }
            )
            okThread.join(3000)
            assertEquals("raw", out.mode)
            assertEquals("raw", infoMode)
            assertEquals("""{"ok":true}""", out.responseBody)
            assertEquals(100, seen.last())

            val (redPort, redThread) = serveOnce("302 Found", "Location: http://127.0.0.1:9/evil\r\n", "")
            val err = runCatching { AppUpdater.pushServerApk("127.0.0.1:${redPort - 1}", "tok", apk, sha) }.exceptionOrNull()
            redThread.join(3000)
            assertTrue("Expected HTTP 302 failure, got $err", err?.message?.contains("302") == true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun appUpdater_otaUiState_persistsAcrossLifecycleAndEmitsEvent() {
        val events = mutableListOf<String>()
        val listener: (String) -> Unit = { events.add(it) }
        ClientService.addEventListener(listener)
        try {
            AppUpdater.updateOtaUiState(active = true, percent = 42, status = "Uploading 42%", target = OtaTarget.SERVER_LOCAL)
            assertTrue(AppUpdater.otaUiState.active)
            assertEquals(42, AppUpdater.otaUiState.percent)
            assertEquals("Uploading 42%", AppUpdater.otaUiState.status)
            assertEquals(OtaTarget.SERVER_LOCAL, AppUpdater.otaUiState.target)
            assertTrue(events.contains("ota_progress"))

            AppUpdater.updateOtaUiState(active = true, percent = 150, status = "Installing", target = OtaTarget.SERVER_LOCAL)
            assertEquals(100, AppUpdater.otaUiState.percent)

            AppUpdater.updateOtaUiState(active = false, percent = null, status = "Done", target = OtaTarget.NONE, toast = "Installed")
            assertFalse(AppUpdater.otaUiState.active)
            assertNull(AppUpdater.otaUiState.percent)
            assertEquals("Done", AppUpdater.otaUiState.status)
            assertEquals(OtaTarget.NONE, AppUpdater.otaUiState.target)
            assertEquals("Installed", AppUpdater.consumePendingOtaToast())
            assertNull(AppUpdater.consumePendingOtaToast())
        } finally {
            ClientService.removeEventListener(listener)
            AppUpdater.otaUiState = OtaUiState()
            AppUpdater.pendingOtaToast = ""
        }
    }

    @Test
    fun shouldShowTailscaleRestart_hidesWhenTailscaleNotConfiguredAndKeepsOnBackup() {
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 0, addr = "100.64.0.1:8765", e2eKey = "tok")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 1, e2eKey = "k")
        val vps = ru.gsmbridge.shared.TransportProfile(id = "vps", type = "vps", priority = 0, addr = "https://vps.example", relayClientToken = "c", e2eKey = "e")

        assertTrue(ClientLogic.shouldShowTailscaleRestart("p2p", "100.64.0.1:8765", listOf(p2p, mqtt)))
        // Temporary failover to Tone Relay still shows Restart Tailscale so user can revive P2P
        assertTrue(ClientLogic.shouldShowTailscaleRestart("mqtt", "100.64.0.1:8765", listOf(p2p, mqtt)))
        // VPS + Tone Relay (no Tailscale configured) hides Restart Tailscale
        assertFalse(ClientLogic.shouldShowTailscaleRestart("vps", "", listOf(vps, mqtt)))
        assertFalse(ClientLogic.shouldShowTailscaleRestart("mqtt", "", listOf(mqtt)))
    }

    @Test
    fun sharedHelpers_sanitizeTurnUrl_promotePrimary_andProbeHttpHealth_work() {
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("stun:stun.example.com:3478"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn://host.example.com:3478"))
        assertEquals("turn:host.example.com:3478", ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn:host.example.com:3478"))
        assertEquals("turns:host.example.com:5349?transport=tcp", ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turns:host.example.com:5349?transport=tcp"))

        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 5, addr = "100.64.0.1:8765", e2eKey = "k")
        val cf = ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", priority = 2, addr = "https://w.dev", relayClientToken = "c", e2eKey = "k")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 9, e2eKey = "k")
        val promoted = ru.gsmbridge.shared.TransportProfile.promotePrimary(listOf(mqtt, p2p, cf), mqtt)
        assertEquals(listOf("mqtt", "cf", "p2p"), promoted.map { it.id })
        assertEquals(listOf(0, 1, 2), promoted.map { it.priority })

        // probeHttpHealth must handle ws:// /path URLs cleanly and hit /healthz
        val ss = java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            ss.soTimeout = 3_000
            runCatching {
                ss.accept().use { sock ->
                    val ins = sock.getInputStream()
                    val buf = ByteArray(1024)
                    val n = ins.read(buf)
                    val req = if (n > 0) String(buf, 0, n) else ""
                    val resp = if (req.startsWith("GET /healthz ")) {
                        val body = """{"ok":true}"""
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                    } else {
                        "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    }
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            }
        }.apply { start() }
        try {
            val res = ru.gsmbridge.shared.ChannelProbes.probeHttpHealth("ws://127.0.0.1:${ss.localPort}/ws/bridge/web", timeoutMs = 2_000)
            assertTrue("Expected healthz ok=true, got $res", res.ok)
            assertEquals("ok", res.detail)
        } finally {
            ss.close()
            t.join(2_000)
        }
    }

    @Test
    fun isServiceRestartObserved_detectsDisconnectOrServiceUptimeReset() {
        assertTrue(ClientLogic.isServiceRestartObserved(prevServiceUptimeSec = 100L, newServiceUptimeSec = 105L, sawDisconnect = true))
        assertTrue(ClientLogic.isServiceRestartObserved(prevServiceUptimeSec = 120L, newServiceUptimeSec = 3L, sawDisconnect = false))
        assertFalse(ClientLogic.isServiceRestartObserved(prevServiceUptimeSec = 120L, newServiceUptimeSec = 125L, sawDisconnect = false))
        assertFalse(ClientLogic.isServiceRestartObserved(prevServiceUptimeSec = 2L, newServiceUptimeSec = 1L, sawDisconnect = false))
    }

    @Test
    fun failoverController_waitsFullFailbackIntervalAfterEnteringBackup() {
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 0, addr = "100.64.0.1:8765", e2eKey = "tok")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 1, e2eKey = "k")
        val profiles = listOf(p2p, mqtt)
        val fc = FailoverController(failbackIntervalMs = 300_000L)

        // First tick on backup enters backup and MUST NOT immediately trigger failback (regression for lastCheck=0)
        val d0 = fc.onOnlineTick(profiles, "mqtt", nowMs = 1_000_000L)
        assertEquals(1, d0.size)
        assertTrue(d0[0] is FailoverController.Decision.EnteredBackup)

        // 3s and 299.9s later -> still no failback
        assertTrue(fc.onOnlineTick(profiles, "mqtt", nowMs = 1_003_000L).isEmpty())
        assertTrue(fc.onOnlineTick(profiles, "mqtt", nowMs = 1_299_999L).isEmpty())

        // At 300s -> attempts failback to primary once, then resets timer
        val d1 = fc.onOnlineTick(profiles, "mqtt", nowMs = 1_300_000L)
        assertEquals(1, d1.size)
        assertEquals("p2p", (d1[0] as FailoverController.Decision.AttemptFailback).primary.id)
        assertTrue(fc.onOnlineTick(profiles, "mqtt", nowMs = 1_303_000L).isEmpty())

        // Back on primary -> emits RestoredPrimary once
        val d2 = fc.onOnlineTick(profiles, "p2p", nowMs = 1_310_000L)
        assertEquals(1, d2.size)
        assertTrue(d2[0] is FailoverController.Decision.RestoredPrimary)
        assertTrue(fc.onOnlineTick(profiles, "p2p", nowMs = 1_313_000L).isEmpty())
    }

    @Test
    fun preConnectTimeoutMs_givesRelayModesMoreTimeThanP2p() {
        assertEquals(10_000L, ClientLogic.preConnectTimeoutMs("p2p"))
        assertEquals(15_000L, ClientLogic.preConnectTimeoutMs("mqtt"))
        assertEquals(15_000L, ClientLogic.preConnectTimeoutMs("cf"))
        assertEquals(15_000L, ClientLogic.preConnectTimeoutMs("vps"))
    }

    @Test
    fun summarizeIceCandidate_masksIpsAndClassifiesScopes() {
        assertEquals(
            "srflx udp 100.x",
            ru.gsmbridge.shared.SharedHelpers.summarizeIceCandidate(
                "candidate:1 1 UDP 1694498815 100.103.214.60 51820 typ srflx raddr 0.0.0.0 rport 0"
            )
        )
        assertEquals(
            "host udp lan",
            ru.gsmbridge.shared.SharedHelpers.summarizeIceCandidate(
                "candidate:2 1 UDP 2122260223 192.168.1.42 44321 typ host"
            )
        )
        assertEquals(
            "relay udp pub",
            ru.gsmbridge.shared.SharedHelpers.summarizeIceCandidate(
                "candidate:3 1 UDP 16777215 198.51.100.9 3478 typ relay"
            )
        )
    }

    @Test
    fun sanitizeToken_stripsNewlinesTabsAndSpaces() {
        assertEquals("abc123_-XYZ", ClientLogic.sanitizeToken("  abc123\n_-XYZ\r\n\t "))
        assertEquals("100.81.85.11:8765", ClientLogic.sanitizeToken(" 100.81.85.11:8765\n"))
    }

    @Test
    fun donationGroups_matchStructureAddressesAndMasking() {
        val groups = DonationDialog.GROUPS
        assertEquals(listOf("USDT", "USDC", "BTC", "ETH", "SOL"), groups.map { it.title })

        val allItems = groups.flatMap { it.items }
        assertEquals(12, allItems.size)
        assertEquals(
            listOf(
                "USDT TRON (TRC-20)", "USDT (TON)", "USDT BSC (BEP-20)", "USDT (APTOS)",
                "USDC (Solana)", "USDC Polygon (PoS)", "USDC (Base)",
                "BTC (Bitcoin)",
                "ETH (Ethereum)", "ETH (Base)", "ETH (Arbitrum)",
                "SOL (Solana)"
            ),
            allItems.map { it.title }
        )
        assertTrue(allItems.all { it.address.isNotBlank() })
        val byTitle = allItems.associateBy { it.title }
        assertEquals(R.drawable.logo_ton, byTitle["USDT (TON)"]?.networkLogoRes)
        assertEquals(R.drawable.logo_bsc, byTitle["USDT BSC (BEP-20)"]?.networkLogoRes)
        assertEquals("TXQC3d...sFiXeK", DonationDialog.maskAddress("TXQC3dt5Gp4b58iAzML8zT7C6k7JsFiXeK"))
        assertEquals("UQBsqn...7IMDfo", DonationDialog.maskAddress("UQBsqnahv0yqBv1wvCTBmcEsFg_SBPjjAaVxW_PqXE7IMDfo"))
        assertEquals("0x6076...0b433a", DonationDialog.maskAddress("0x607650756416caf9Dd2C9E1d641041F48C0b433a"))
        assertEquals("0x23a8...61d62e", DonationDialog.maskAddress("0x23a870116262c25a1b5c1095c7a0f295c47ee9626756b99c152d0be9eb61d62e"))
        assertEquals("EfDEy7...xZBzjj", DonationDialog.maskAddress("EfDEy7iP2g1tjzBRDFbBvqEegJaPtgDgDTiQzJxZBzjj"))
        assertEquals("bc1q8j...urq95p", DonationDialog.maskAddress("bc1q8j3scz3mfxsgmxtrszftmamx7z0dqcqeurq95p"))
        assertEquals("shortaddr", DonationDialog.maskAddress("shortaddr"))
    }

    @Test
    fun callChronometerBaseMs_excludesAccumulatedAndActiveHoldTime() {
        assertEquals(0L, ClientLogic.callChronometerBaseMs(0L, 5_000L, 0L, 20_000L))
        assertEquals(1_000L, ClientLogic.callChronometerBaseMs(1_000L, 0L, 0L, 10_000L))
        // Frozen at 9s elapsed while held from t=10s to t=15s
        assertEquals(6_000L, ClientLogic.callChronometerBaseMs(1_000L, 0L, 10_000L, 15_000L))
        // Resumed after 10s total hold: at t=25s elapsed talking time is 14s
        assertEquals(11_000L, ClientLogic.callChronometerBaseMs(1_000L, 10_000L, 0L, 25_000L))
    }

    @Test
    fun isUssdCode_detectsStandardMmiAndRejectsPhoneNumbers() {
        assertTrue(ClientLogic.isUssdCode("*100#"))
        assertTrue(ClientLogic.isUssdCode("#100#"))
        assertTrue(ClientLogic.isUssdCode("*#21#"))
        assertTrue(ClientLogic.isUssdCode("*100*1#"))
        assertFalse(ClientLogic.isUssdCode("+79991234567"))
        assertFalse(ClientLogic.isUssdCode("*100"))
        assertFalse(ClientLogic.isUssdCode("112"))
        assertFalse(ClientLogic.isUssdCode("#"))
    }

    @Test
    fun formatUptime_formatsDaysHoursAndMinutes() {
        assertEquals("0м", ClientLogic.formatUptime(42, isRussian = true))
        assertEquals("35м", ClientLogic.formatUptime(35 * 60, isRussian = true))
        assertEquals("2ч 15м", ClientLogic.formatUptime(2 * 3600 + 15 * 60, isRussian = true))
        assertEquals("3д 4ч", ClientLogic.formatUptime(3 * 86400 + 4 * 3600, isRussian = true))
        assertEquals("3d 4h", ClientLogic.formatUptime(3 * 86400 + 4 * 3600, isRussian = false))
    }

    @Test
    fun parseExpandedAssetsJson_pairsDigestsWithoutCrossBleed() {
        val sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val html = """
            <ul>
              <li><a href="/mklkn/tone/releases/download/v1.0.0/tone-client.apk">tone-client.apk</a></li>
              <li><a href="/mklkn/tone/releases/download/v1.0.0/tone-server-privapp-v1.0.0.zip">zip</a><span>sha256:$sha</span></li>
              <li><a href="/other/repo/releases/download/v1.0.0/tone-client.apk">ignored</a></li>
            </ul>
        """.trimIndent()
        val json = ClientLogic.parseExpandedAssetsJson("mklkn/tone", html)
        val client = ClientLogic.findReleaseAsset(json, "tone-client")
        val server = ClientLogic.findReleaseAsset(json, "tone-server")
        assertEquals("https://github.com/mklkn/tone/releases/download/v1.0.0/tone-client.apk", client?.downloadUrl)
        assertNull(client?.sha256)
        assertEquals("tone-server-privapp-v1.0.0.zip", server?.name)
        assertEquals(sha, server?.sha256)
    }

    @Test
    fun normalizeServerGithubOtaUrl_preservesLegacyPrefixForOldServersAndCanonicalForV114Plus() {
        assertEquals("mklkn/tone-remote-sim", AppUpdater.DEFAULT_GITHUB_REPO)
        val canonical = "https://github.com/mklkn/tone-remote-sim/releases/download/v1.1.4/tone-server-privapp-v1.1.4.zip"
        val legacy = "https://github.com/mklkn/tone/releases/download/v1.1.4/tone-server-privapp-v1.1.4.zip"
        assertEquals(legacy, ClientLogic.normalizeServerGithubOtaUrl(canonical, "1.1.3"))
        assertEquals(legacy, ClientLogic.normalizeServerGithubOtaUrl(canonical, null))
        assertEquals(canonical, ClientLogic.normalizeServerGithubOtaUrl(canonical, "1.1.4"))
        assertEquals(canonical, ClientLogic.normalizeServerGithubOtaUrl(legacy, "1.2.0"))
    }

    @Test
    fun simSlotHelpers_supportOneToFourSimsGapsAndRemoval() {
        assertEquals(0, ClientLogic.normalizeSimSlot(-1))
        assertEquals(2, ClientLogic.normalizeSimSlot(2))
        assertEquals(3, ClientLogic.normalizeSimSlot(3))
        assertEquals(3, ClientLogic.normalizeSimSlot(9))

        assertEquals(listOf(0), ClientLogic.parseSimSlots(null))
        assertEquals(listOf(0), ClientLogic.parseSimSlots("  "))
        assertEquals(listOf(1), ClientLogic.parseSimSlots("1"))
        assertEquals(listOf(0, 1, 2, 3), ClientLogic.parseSimSlots("3, 1, 0, 2, 1, 7, -1"))

        assertEquals(listOf(0, 1, 2), ClientLogic.mergeSimSlots(listOf(0, 1), listOf(2, 5)))
        assertEquals(listOf(0), ClientLogic.mergeSimSlots(emptyList(), emptyList()))

        assertEquals(2, ClientLogic.resolveSelectedSim(2, listOf(0, 1, 2, 3)))
        assertEquals(1, ClientLogic.resolveSelectedSim(0, listOf(1, 3)))
        assertEquals(0, ClientLogic.resolveSelectedSim(3, listOf(0, 1)))
    }

    @Test
    fun shouldIgnoreStaleCallState_preventsEndedCallResurrection() {
        val ended = setOf("c-dead")
        // Stale non-terminal event for recently hung-up call must be ignored
        assertTrue(ClientLogic.shouldIgnoreStaleCallState("c-dead", false, null, ended))
        assertTrue(ClientLogic.shouldIgnoreStaleCallState("", false, null, emptySet()))
        // Terminal event when no active call is ignored
        assertTrue(ClientLogic.shouldIgnoreStaleCallState("c-dead", true, null, ended))
        // Brand-new call state is allowed when idle
        assertFalse(ClientLogic.shouldIgnoreStaleCallState("c-new", false, null, ended))
        // Different call ID ignored while another call is active
        assertTrue(ClientLogic.shouldIgnoreStaleCallState("c-other", false, "c-live", ended))
        assertFalse(ClientLogic.shouldIgnoreStaleCallState("c-live", false, "c-live", ended))
    }

    @Test
    fun callSnapshot_tracksHoldStateAndEffectiveChronometerBase() {
        val base = CallSnapshot(
            callId = "c-1",
            number = "+79991112233",
            state = "active",
            connectedAtMs = 1_000L
        )
        assertEquals("active", base.effectiveState())
        assertEquals(1_000L, base.effectiveConnectedBaseMs(nowMs = 10_000L))

        val held1 = base.withHold(true, nowMs = 10_000L)
        assertTrue(held1.held)
        assertEquals("holding", held1.effectiveState())
        assertEquals(10_000L, held1.holdStartedAtMs)
        // Re-applying hold must not overwrite original holdStartedAtMs
        val heldAgain = held1.withHold(true, nowMs = 13_000L)
        assertEquals(10_000L, heldAgain.holdStartedAtMs)
        assertEquals(6_000L, heldAgain.effectiveConnectedBaseMs(nowMs = 15_000L))

        val resumed = heldAgain.withHold(false, nowMs = 20_000L)
        assertFalse(resumed.held)
        assertEquals("active", resumed.effectiveState())
        assertEquals(0L, resumed.holdStartedAtMs)
        assertEquals(10_000L, resumed.heldTotalMs)
        assertEquals(11_000L, resumed.effectiveConnectedBaseMs(nowMs = 25_000L))
    }

    @Test
    fun formatBatteryBadge_showsRecycleEmojiWhenChargeLimitPaused() {
        assertEquals("78% ♻️", ClientLogic.formatBatteryBadge(78, isCharging = false, chargeLimitActive = true, chargePaused = true))
        assertEquals("78% ♻️", ClientLogic.formatBatteryBadge(78, isCharging = true, chargeLimitActive = true, chargePaused = true))
        assertEquals("64% ⚡", ClientLogic.formatBatteryBadge(64, isCharging = true, chargeLimitActive = true, chargePaused = false))
        assertEquals("74%", ClientLogic.formatBatteryBadge(74, isCharging = false, chargeLimitActive = false, chargePaused = false))
        assertEquals("Онлайн | 76% ♻️", ClientLogic.formatOnlineNotification(76, false, "Онлайн", chargeLimitActive = true, chargePaused = true))
        assertEquals(
            "🟢 Tailscale | 66% ⚡ | Wi-Fi",
            ClientLogic.formatOnlineNotification(
                batteryPct = 66,
                isCharging = true,
                onlineLabel = "🟢",
                channelName = "Tailscale",
                netType = "Wi-Fi"
            )
        )
        assertEquals(
            "🟢 Cloudflare | 72% ♻️ | 4G",
            ClientLogic.formatOnlineNotification(
                batteryPct = 72,
                isCharging = false,
                onlineLabel = "🟢",
                chargeLimitActive = true,
                chargePaused = true,
                channelName = "Cloudflare",
                netType = "4G"
            )
        )
    }

    @Test
    fun transportProfileAndFailoverScheduler_convergeDeterministically() {
        val p0 = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 0, addr = "100.64.1.2:8765", e2eKey = "k1")
        val p1 = ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", priority = 1, addr = "https://w.dev", relayClientToken = "ct", e2eKey = "k1")
        val p2 = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 2, e2eKey = "k1")
        val encoded = ru.gsmbridge.shared.TransportProfile.encodeList(listOf(p2, p0, p1), includeServerSecrets = false)
        val decoded = ru.gsmbridge.shared.TransportProfile.decodeList(encoded)
        assertEquals(listOf("p2p", "cf", "mqtt"), decoded.map { it.id })
        assertEquals(listOf(0, 1, 2), decoded.map { it.priority })

        // Within grace period (25s), stays on current profile
        assertEquals(
            "p2p",
            ru.gsmbridge.shared.FailoverScheduler.pickFailoverProfile(
                decoded, currentProfileId = "p2p", disconnectedSinceMs = 100_000L, nowMs = 110_000L
            )?.id
        )
        // After grace period, Server and Client compute identical UTC slot regardless of when each noticed outage
        val slotT = 200_000L
        val serverPick = ru.gsmbridge.shared.FailoverScheduler.pickFailoverProfile(
            decoded, currentProfileId = "p2p", disconnectedSinceMs = 150_000L, nowMs = slotT
        )?.id
        val clientPick = ru.gsmbridge.shared.FailoverScheduler.pickFailoverProfile(
            decoded, currentProfileId = "cf", disconnectedSinceMs = 165_000L, nowMs = slotT
        )?.id
        assertEquals(serverPick, clientPick)
    }

    @Test
    fun extractOtpCode_ignoresCardMasksMoneyAndSupportsHyphensAndCyrillicCase() {
        assertNull(ClientLogic.extractOtpCode("Оплата по карте *4512 на сумму 1500.00 руб"))
        assertNull(ClientLogic.extractOtpCode("Покупка *9876 на $1200 USD"))
        assertEquals("123456", ClientLogic.extractOtpCode("Код подтверждения: 123-456"))
        assertEquals("9042", ClientLogic.extractOtpCode("КОД 9042 для входа"))
        assertEquals("839201", ClientLogic.extractOtpCode("Карта *4512. Код подтверждения: 839201"))
    }

    @Test
    fun isDialablePhone_andUssdPlus_blockAlphaSendersAndAllowMmi() {
        assertFalse(ClientLogic.isDialablePhone("MCHS112"))
        assertFalse(ClientLogic.isDialablePhone("T-Bank"))
        assertFalse(ClientLogic.isDialablePhone("MTS"))
        assertFalse(ClientLogic.isDialablePhone("   "))
        assertTrue(ClientLogic.isDialablePhone("+7 (999) 123-45-67"))
        assertTrue(ClientLogic.isDialablePhone("112"))
        assertTrue(ClientLogic.isDialablePhone("**21*+79991234567#"))
        assertEquals("**21*+79991234567#", ClientLogic.normalizeDialNumber("**21*+79991234567#"))
        assertTrue(ClientLogic.isUssdCode("**21*+79991234567#"))
        assertEquals("+79991234567", ClientLogic.normalizePhone("\u202A+7 (999) 123-45-67\u202C"))
    }

    @Test
    fun formatDateHeader_handlesYearBoundaryYesterday() {
        val jan1 = Calendar.getInstance().apply {
            set(2027, Calendar.JANUARY, 1, 9, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dec31 = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 31, 22, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals("Вчера", ClientLogic.formatDateHeader(dec31, jan1))
    }

    @Test
    fun buildWsUrl_p2pNormalizesIpv6DefaultPortAndBlank() {
        assertEquals("ws://[fd7a:115c:a1e0::1]:8765/", ClientLogic.buildWsUrl("p2p", "fd7a:115c:a1e0::1"))
        assertEquals("ws://100.64.1.2:8765/", ClientLogic.buildWsUrl("p2p", "100.64.1.2"))
        assertEquals("", ClientLogic.buildWsUrl("p2p", "   "))
    }

    @Test
    fun callSnapshot_holdBeforeConnectDoesNotAccumulateNegativeChronometer() {
        val dialing = CallSnapshot(callId = "c-1", state = "dialing", connectedAtMs = 0L)
        val held = dialing.withHold(true, nowMs = 5_000L)
        val resumed = held.withHold(false, nowMs = 15_000L)
        assertEquals(0L, resumed.heldTotalMs)
        assertEquals(0L, resumed.effectiveConnectedBaseMs(20_000L))
    }

    @Test
    fun evaluateOtaTelemetry_detectsRepeatedErrorWhenOtaSeqAdvances() {
        val notice = ClientService.evaluateOtaTelemetry(
            updatingUntilMs = 200_000L,
            restartObserved = false,
            prevOtaStatus = "sha256_mismatch",
            nowMs = 150_000L,
            appVersion = "1.0.4",
            otaStatus = "sha256_mismatch",
            otaSeq = 2L,
            prevOtaSeq = 1L
        )
        assertTrue(notice != null && notice.contains("sha256_mismatch"))
    }

    @Test
    fun transportProfile_shortTitlesAreConciseAndUnified() {
        assertEquals("Tailscale", ru.gsmbridge.shared.TransportProfile.shortTitle("p2p"))
        assertEquals("Tone Relay", ru.gsmbridge.shared.TransportProfile.shortTitle("mqtt"))
        assertEquals("Cloudflare", ru.gsmbridge.shared.TransportProfile.shortTitle("cf"))
        assertEquals("VPS", ru.gsmbridge.shared.TransportProfile.shortTitle("vps"))
    }

    @Test
    fun shouldUseLiteSync_skipsFullDumpOnRelaySwitchWhenAlreadySynced() {
        assertFalse(ClientLogic.shouldUseLiteSync("p2p", hasFullSyncInSession = true, hasLocalSyncedData = true, isManualSync = false))
        assertFalse(ClientLogic.shouldUseLiteSync("cf", hasFullSyncInSession = false, hasLocalSyncedData = false, isManualSync = false))
        assertTrue(ClientLogic.shouldUseLiteSync("cf", hasFullSyncInSession = true, hasLocalSyncedData = false, isManualSync = false))
        assertTrue(ClientLogic.shouldUseLiteSync("cf", hasFullSyncInSession = false, hasLocalSyncedData = true, isManualSync = false))
        assertTrue(ClientLogic.shouldUseLiteSync("mqtt", hasFullSyncInSession = false, hasLocalSyncedData = true, isManualSync = false))
        assertFalse(ClientLogic.shouldUseLiteSync("cf", hasFullSyncInSession = true, hasLocalSyncedData = true, isManualSync = true))
        assertFalse(ClientLogic.shouldUseLiteSync("mqtt", hasFullSyncInSession = true, hasLocalSyncedData = true, isManualSync = true))
    }

    @Test
    fun evaluatePeerHeartbeat_pingsAndTimesOutDeadPeersOnP2pAndRelays() {
        val t0 = 100_000L
        assertEquals(
            ClientLogic.PeerHeartbeatAction.NONE,
            ClientLogic.evaluatePeerHeartbeat("p2p", true, true, t0, 0L, t0 + 5_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.SEND_PING,
            ClientLogic.evaluatePeerHeartbeat("p2p", true, true, t0, 0L, t0 + 6_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.TIMEOUT,
            ClientLogic.evaluatePeerHeartbeat("p2p", true, true, t0, t0 + 6_000L, t0 + 10_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.NONE,
            ClientLogic.evaluatePeerHeartbeat("cf", true, true, t0, 0L, t0 + 17_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.SEND_PING,
            ClientLogic.evaluatePeerHeartbeat("cf", true, true, t0, 0L, t0 + 18_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.NONE,
            ClientLogic.evaluatePeerHeartbeat("cf", true, true, t0, t0 + 18_000L, t0 + 24_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.SEND_PING,
            ClientLogic.evaluatePeerHeartbeat("cf", true, true, t0, t0 + 18_000L, t0 + 28_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.TIMEOUT,
            ClientLogic.evaluatePeerHeartbeat("cf", true, true, t0, t0 + 28_000L, t0 + 32_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.NONE,
            ClientLogic.evaluatePeerHeartbeat("mqtt", true, true, t0, t0 + 28_000L, t0 + 33_000L)
        )
        assertEquals(
            ClientLogic.PeerHeartbeatAction.TIMEOUT,
            ClientLogic.evaluatePeerHeartbeat("mqtt", true, true, t0, t0 + 28_000L, t0 + 35_000L)
        )
    }

    @Test
    fun shouldRotateCfSocket_gatesByModeThresholdAndCooldown() {
        val t0 = 200_000L
        assertFalse(ClientLogic.shouldRotateCfSocket("p2p", 10_000L, 4_500L, 0L, 0L, t0))
        assertFalse(ClientLogic.shouldRotateCfSocket("vps", 10_000L, 4_500L, 0L, 0L, t0))
        assertFalse(ClientLogic.shouldRotateCfSocket("cf", 4_499L, 4_500L, 0L, 0L, t0))
        assertTrue(ClientLogic.shouldRotateCfSocket("cf", 4_500L, 4_500L, 0L, 0L, t0))
        assertFalse(ClientLogic.shouldRotateCfSocket("cf", 9_000L, 4_500L, t0 - 200L, 0L, t0))
        assertFalse(ClientLogic.shouldRotateCfSocket("cf", 9_000L, 4_500L, 0L, t0 - 2_000L, t0))
        assertTrue(ClientLogic.shouldRotateCfSocket("cf", 9_000L, 4_500L, t0 - 800L, t0 - 6_000L, t0))
        // Age-based rotation at 45s even when idle (<4 KB)
        assertFalse(ClientLogic.shouldRotateCfSocket("cf", 200L, 4_000L, 0L, 0L, t0, socketOpenedMonoMs = t0 - 30_000L))
        assertTrue(ClientLogic.shouldRotateCfSocket("cf", 200L, 4_000L, 0L, 0L, t0, socketOpenedMonoMs = t0 - 45_000L))
        // Call-setup freeze suppresses routine rotation under 12 KB hard cap, but still rotates >= 12 KB
        assertFalse(ClientLogic.shouldRotateCfSocket("cf", 6_500L, 4_000L, 0L, 0L, t0, freezeUntilMonoMs = t0 + 10_000L))
        assertTrue(ClientLogic.shouldRotateCfSocket("cf", 12_000L, 4_000L, 0L, 0L, t0, freezeUntilMonoMs = t0 + 10_000L))
    }

    @Test
    fun orderChannelsForUi_preservesPriorityOrderAndOptionalPendingPin() {
        val profiles = listOf(
            ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", enabled = false, priority = 0, addr = "https://a.workers.dev", relayClientToken = "c", e2eKey = "k"),
            ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", enabled = true, priority = 1, addr = "100.64.1.2:8765", e2eKey = "k"),
            ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", enabled = true, priority = 2, e2eKey = "k")
        )
        // Disabled #1 stays at #1 instead of being demoted
        val idleOrder = ClientLogic.orderChannelsForUi(profiles, pendingSwitchType = null)
        assertEquals(listOf("cf", "p2p", "mqtt", "vps"), idleOrder.map { it.first })

        // Explicit drag/connect pins pending switch to top
        val pinnedOrder = ClientLogic.orderChannelsForUi(profiles, pendingSwitchType = "p2p", pinPendingToTop = true)
        assertEquals(listOf("p2p", "cf", "mqtt", "vps"), pinnedOrder.map { it.first })

        // Disabling #1 keeps #1 in place while #2 connects
        val inPlaceOrder = ClientLogic.orderChannelsForUi(profiles, pendingSwitchType = "p2p", pinPendingToTop = false)
        assertEquals(listOf("cf", "p2p", "mqtt", "vps"), inPlaceOrder.map { it.first })
    }

    @Test
    fun applyChannelToggle_keepsDisabledChannelInPlaceAndResolvesNextEnabled() {
        val profiles = listOf(
            ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", enabled = true, priority = 0, addr = "100.64.1.2:8765", e2eKey = "k"),
            ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", enabled = true, priority = 1, addr = "https://a.workers.dev", relayClientToken = "c", e2eKey = "k"),
            ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", enabled = false, priority = 2, e2eKey = "k")
        )
        val afterDisableP2p = ClientLogic.applyChannelToggle(profiles, "p2p", nowEnabled = false)
        assertTrue(afterDisableP2p != null)
        // p2p remains at index 0 (priority 0) with enabled=false, while cf becomes the first enabled channel
        assertEquals(listOf("p2p", "cf", "mqtt"), afterDisableP2p!!.map { it.type })
        assertFalse(afterDisableP2p[0].enabled)
        assertEquals("cf", afterDisableP2p.first { it.enabled }.type)

        // Re-enabling p2p restores it as the highest-priority enabled channel without changing order
        val afterReEnable = ClientLogic.applyChannelToggle(afterDisableP2p, "p2p", nowEnabled = true)!!
        assertEquals(listOf("p2p", "cf", "mqtt"), afterReEnable.map { it.type })
        assertEquals("p2p", afterReEnable.first { it.enabled }.type)

        // Cannot disable the last remaining enabled channel
        assertNull(ClientLogic.applyChannelToggle(afterDisableP2p, "cf", nowEnabled = false))
    }

    @Test
    fun formatCallMetrics_combinesChannelPathRttLossAndBitrate() {
        assertEquals(
            "Cloudflare · TURN · 82 ms · 0.5% · 28 kbps",
            ClientLogic.formatCallMetrics("Cloudflare", "TURN", 82, 0.5, 28)
        )
        assertEquals(
            "Tailscale · P2P · 14 ms",
            ClientLogic.formatCallMetrics("Tailscale", "P2P", 14, null, null)
        )
    }

    @Test
    fun evaluateAutoPriority_penalizesNoTurnAppliesHysteresisAndPreservesDisabledSlots() {
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", enabled = true, priority = 0, addr = "100.64.1.2:8765", e2eKey = "k")
        val cf = ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", enabled = true, priority = 1, addr = "https://a.workers.dev", relayClientToken = "c", e2eKey = "k")
        val mqttNoTurn = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", enabled = true, priority = 2, e2eKey = "k")
        val vpsDisabled = ru.gsmbridge.shared.TransportProfile(id = "vps", type = "vps", enabled = false, priority = 3, addr = "https://v.example", relayClientToken = "c", e2eKey = "k")

        // When on no-TURN Tone Relay and Cloudflare+TURN is reachable, Auto-Priority promotes Cloudflare and switches
        val probes1 = mapOf(
            "p2p" to ru.gsmbridge.shared.ChannelProbeResult(false, -1L, "timeout"),
            "cf" to ru.gsmbridge.shared.ChannelProbeResult(true, 95L, "http_200"),
            "mqtt" to ru.gsmbridge.shared.ChannelProbeResult(true, 80L, "mqtt_ok")
        )
        val dec1 = ClientLogic.evaluateAutoPriority(
            profiles = listOf(mqttNoTurn.copy(priority = 0), vpsDisabled.copy(priority = 1), cf.copy(priority = 2), p2p.copy(priority = 3)),
            probes = probes1,
            activeMode = "mqtt",
            phoneOnline = true,
            cfHasTurn = true
        )
        // Disabled VPS remains untouched at index 1; enabled slots sort [cf, mqtt, p2p]
        assertEquals(listOf("cf", "vps", "mqtt", "p2p"), dec1.orderedProfiles.map { it.type })
        assertEquals("cf", dec1.shouldSwitchTo?.type)

        // Anti-flap hysteresis: healthy Cloudflare (60 + 70 = 130) vs Tailscale (0 + 60 = 60, diff=70 < 100) does NOT flap
        val probes2 = mapOf(
            "p2p" to ru.gsmbridge.shared.ChannelProbeResult(true, 60L, "tcp_ok"),
            "cf" to ru.gsmbridge.shared.ChannelProbeResult(true, 70L, "http_200"),
            "mqtt" to ru.gsmbridge.shared.ChannelProbeResult(true, 90L, "mqtt_ok")
        )
        val decNoFlap = ClientLogic.evaluateAutoPriority(
            profiles = listOf(cf.copy(priority = 0), p2p.copy(priority = 1), mqttNoTurn.copy(priority = 2)),
            probes = probes2,
            activeMode = "cf",
            phoneOnline = true,
            cfHasTurn = true
        )
        assertNull(decNoFlap.shouldSwitchTo)
        // Hysteresis keeps current active channel pinned at #0 so FailoverController does not treat it as backup
        assertEquals("cf", decNoFlap.orderedProfiles.first().type)

        // Untested channel (probe == null) must never outrank a healthy reachable channel
        val untestedP2pScore = ClientLogic.scoreChannelForAutoPriority(p2p, probe = null, cfHasTurn = true)
        val healthyCfScore = ClientLogic.scoreChannelForAutoPriority(cf, probe = probes2["cf"], cfHasTurn = true)
        assertTrue("Expected untested ($untestedP2pScore) > healthy ($healthyCfScore)", untestedP2pScore > healthyCfScore)

        // Passive drop penalty: 2 recent drops on CF (+500) makes Tailscale win decisively -> switches
        val decDrops = ClientLogic.evaluateAutoPriority(
            profiles = listOf(cf.copy(priority = 0), p2p.copy(priority = 1), mqttNoTurn.copy(priority = 2)),
            probes = probes2,
            activeMode = "cf",
            phoneOnline = true,
            cfHasTurn = true,
            recentDropsByType = mapOf("cf" to 2)
        )
        assertEquals("p2p", decDrops.shouldSwitchTo?.type)

        // Shared Cloudflare TURN unlocked for Tone Relay boosts Tone Relay from SMS-only (1000) to voice tier (150)
        val mqttVoiceScore = ClientLogic.scoreChannelForAutoPriority(
            profile = mqttNoTurn,
            probe = ru.gsmbridge.shared.ChannelProbeResult(true, 80L, "mqtt_ok"),
            cfHasTurn = true,
            mqttHasTurn = true
        )
        val mqttSmsOnlyScore = ClientLogic.scoreChannelForAutoPriority(
            profile = mqttNoTurn,
            probe = ru.gsmbridge.shared.ChannelProbeResult(true, 80L, "mqtt_ok"),
            cfHasTurn = true,
            mqttHasTurn = false
        )
        assertTrue("Expected voice-capable MQTT ($mqttVoiceScore) << SMS-only ($mqttSmsOnlyScore)", mqttVoiceScore < mqttSmsOnlyScore - 500)
    }

    @Test
    fun appUpdater_statusAutoHideAndReopenClearBehavior() {
        try {
            val activeState = OtaUiState(active = true, percent = 50, status = "Uploading", target = OtaTarget.SERVER_LOCAL)
            assertFalse(activeState.isExpired(1_000_000L))
            AppUpdater.otaUiState = activeState
            assertFalse(AppUpdater.clearFinishedOtaStatusIfIdle(serverWaiting = false))
            assertEquals("Uploading", AppUpdater.otaUiState.status)

            val doneState = OtaUiState(active = false, status = "Installed", expiresAtMonoMs = 500_000L)
            assertFalse(doneState.isExpired(499_999L))
            assertTrue(doneState.isExpired(500_000L))
            AppUpdater.otaUiState = doneState
            assertFalse(AppUpdater.clearFinishedOtaStatusIfIdle(serverWaiting = true))
            assertTrue(AppUpdater.clearFinishedOtaStatusIfIdle(serverWaiting = false))
            assertEquals("", AppUpdater.otaUiState.status)
        } finally {
            AppUpdater.otaUiState = OtaUiState()
        }
    }

    @Test
    fun formatSmsThreadTime_andCallTime_followSmartRelativeRules() {
        val now = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 27, 18, 30, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val todayTs = (now.clone() as java.util.Calendar).apply {
            set(java.util.Calendar.HOUR_OF_DAY, 16)
            set(java.util.Calendar.MINUTE, 5)
        }.timeInMillis
        val yesterdayTs = (now.clone() as java.util.Calendar).apply {
            add(java.util.Calendar.DAY_OF_YEAR, -1)
            set(java.util.Calendar.HOUR_OF_DAY, 15)
            set(java.util.Calendar.MINUTE, 43)
        }.timeInMillis
        val sameYearTs = (now.clone() as java.util.Calendar).apply {
            set(java.util.Calendar.MONTH, java.util.Calendar.OCTOBER)
            set(java.util.Calendar.DAY_OF_MONTH, 9)
        }.timeInMillis
        val prevYearTs = (now.clone() as java.util.Calendar).apply {
            set(java.util.Calendar.YEAR, 2025)
            set(java.util.Calendar.MONTH, java.util.Calendar.DECEMBER)
            set(java.util.Calendar.DAY_OF_MONTH, 25)
        }.timeInMillis

        assertEquals("16:05", ClientLogic.formatCallTime(todayTs, java.util.Locale("ru")))
        assertEquals("16:05", ClientLogic.formatSmsThreadTime(todayTs, now.timeInMillis, "Вчера", java.util.Locale("ru")))
        assertEquals("Вчера", ClientLogic.formatSmsThreadTime(yesterdayTs, now.timeInMillis, "Вчера", java.util.Locale("ru")))
        assertEquals("Yesterday", ClientLogic.formatSmsThreadTime(yesterdayTs, now.timeInMillis, "Yesterday", java.util.Locale.US))

        val ruSameYear = ClientLogic.formatSmsThreadTime(sameYearTs, now.timeInMillis, "Вчера", java.util.Locale("ru"))
        assertTrue("Expected '9 окт' without trailing dot, got '$ruSameYear'", ruSameYear.startsWith("9 ") && !ruSameYear.endsWith("."))
        assertEquals("Oct 9", ClientLogic.formatSmsThreadTime(sameYearTs, now.timeInMillis, "Yesterday", java.util.Locale.US))
        assertEquals("25.12.25", ClientLogic.formatSmsThreadTime(prevYearTs, now.timeInMillis, "Вчера", java.util.Locale("ru")))
    }

    @Test
    fun evaluateAutoPriority_penalizesCooldownAndServerUnreachableChannels() {
        val cf = ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", enabled = true, priority = 0, addr = "https://a.workers.dev", relayClientToken = "c", e2eKey = "k")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", enabled = true, priority = 1, e2eKey = "k")
        val probes = mapOf(
            "cf" to ru.gsmbridge.shared.ChannelProbeResult(true, 60L, "ok"),
            "mqtt" to ru.gsmbridge.shared.ChannelProbeResult(true, 180L, "mqtt_ok")
        )
        // Case 2A: CF pings green via /healthz, but is in cooldown (WSS/phone_online failure) -> stays on mqtt & never switches to cf
        val decCooldown = ClientLogic.evaluateAutoPriority(
            profiles = listOf(cf, mqtt),
            probes = probes,
            activeMode = "mqtt",
            phoneOnline = true,
            cfHasTurn = true,
            cooldownTypes = setOf("cf")
        )
        assertNull(decCooldown.shouldSwitchTo)
        assertEquals("mqtt", decCooldown.orderedProfiles.first().type)

        // Case 2B: CF pings green from client, but Tone Server reports cf=false -> switches away from cf to mqtt
        val decServerUnreachable = ClientLogic.evaluateAutoPriority(
            profiles = listOf(cf, mqtt),
            probes = probes,
            activeMode = "cf",
            phoneOnline = false,
            cfHasTurn = true,
            serverChannelHealth = mapOf("cf" to false)
        )
        assertEquals("mqtt", decServerUnreachable.shouldSwitchTo?.type)
        assertEquals("mqtt", decServerUnreachable.orderedProfiles.first().type)
    }

    @Test
    fun pairQrShared_emitsStructuredErrorCodesWithoutStaleVersionText() {
        val outdated = ru.gsmbridge.shared.PairQrShared.parseJson("""{"v":1,"m":"p2p"}""").exceptionOrNull()
        assertTrue(outdated is ru.gsmbridge.shared.PairQrShared.ParseException)
        assertEquals(
            ru.gsmbridge.shared.PairQrShared.ErrorCode.OUTDATED_QR,
            (outdated as ru.gsmbridge.shared.PairQrShared.ParseException).code
        )
        assertFalse(outdated.message.orEmpty().contains("v0.5.1"))
    }

    @Test
    fun isTailscaleAddress_checksIpv4CgnatAndIpv6PrefixStrictly() {
        assertTrue(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("100.64.0.1")))
        assertTrue(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("100.127.255.254")))
        assertFalse(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("100.63.255.255")))
        assertFalse(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("100.128.0.1")))
        assertFalse(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("192.168.1.10")))
        assertFalse(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("127.0.0.1")))

        assertTrue(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("fd7a:115c:a1e0::1")))
        assertTrue(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("fd7a:115c:a1e0:ab12::42")))
        assertFalse(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("fd7a:115c:a1e1::1")))
        assertFalse(ClientLogic.isTailscaleAddress(java.net.InetAddress.getByName("::1")))
    }

    @Test
    fun shouldRingAndVibrate_coversAllRingerDndAndToggleCombinations() {
        val normal = android.media.AudioManager.RINGER_MODE_NORMAL
        val vibrate = android.media.AudioManager.RINGER_MODE_VIBRATE
        val silent = android.media.AudioManager.RINGER_MODE_SILENT

        // Normal mode respects both user toggles independently
        assertEquals(true to true, ClientLogic.shouldRingAndVibrate(true, true, normal, false))
        assertEquals(true to false, ClientLogic.shouldRingAndVibrate(true, false, normal, false))
        assertEquals(false to true, ClientLogic.shouldRingAndVibrate(false, true, normal, false))
        assertEquals(false to false, ClientLogic.shouldRingAndVibrate(false, false, normal, false))

        // Vibrate ringer suppresses sound regardless of soundEnabled, honors vibrateEnabled
        assertEquals(false to true, ClientLogic.shouldRingAndVibrate(true, true, vibrate, false))
        assertEquals(false to false, ClientLogic.shouldRingAndVibrate(true, false, vibrate, false))
        assertEquals(false to true, ClientLogic.shouldRingAndVibrate(false, true, vibrate, false))
        assertEquals(false to false, ClientLogic.shouldRingAndVibrate(false, false, vibrate, false))

        // Silent ringer or DND suppresses both sound and vibration
        assertEquals(false to false, ClientLogic.shouldRingAndVibrate(true, true, silent, false))
        assertEquals(false to false, ClientLogic.shouldRingAndVibrate(true, true, normal, true))
        assertEquals(false to false, ClientLogic.shouldRingAndVibrate(true, true, vibrate, true))
    }

    @Test
    fun formatCallMetrics_displaysTurnServerNameCleanly() {
        assertEquals(
            "Cloudflare · Cloudflare Realtime · 68 ms · 32 kbps",
            ClientLogic.formatCallMetrics("Cloudflare", "Cloudflare Realtime", 68, null, 32)
        )
        assertEquals(
            "Tone Relay · My VPS TURN · 42 ms · 0.0% · 24 kbps",
            ClientLogic.formatCallMetrics("Tone Relay", "  My VPS TURN \n", 42, 0.0, 24)
        )
        assertEquals(
            "Cloudflare · 55 ms",
            ClientLogic.formatCallMetrics("Cloudflare", "Cloudflare", 55, null, null)
        )
    }

    @Test
    fun channelProbes_distinguishesOpenAndPeerRstServerListening() {
        val ss = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        try {
            val openRes = ru.gsmbridge.shared.ChannelProbes.probeTailscaleTcp("127.0.0.1:${ss.localPort}", timeoutMs = 1_500)
            assertTrue(openRes.ok)
            assertEquals("open", openRes.detail)
            assertEquals(true, openRes.serverListening)
        } finally {
            ss.close()
        }

        val rstRes = ru.gsmbridge.shared.ChannelProbes.classifyTailscaleConnectException("Connection refused (ECONNREFUSED)", 14L)
        assertTrue(rstRes.ok)
        assertEquals("peer_rst", rstRes.detail)
        assertEquals(14L, rstRes.rttMs)
        assertEquals(false, rstRes.serverListening)

        val errRes = ru.gsmbridge.shared.ChannelProbes.classifyTailscaleConnectException("Network is unreachable", 14L)
        assertFalse(errRes.ok)
        assertEquals(false, errRes.serverListening)
    }
}
