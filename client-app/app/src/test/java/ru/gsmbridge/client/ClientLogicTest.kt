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
        assertEquals("Онлайн", ClientLogic.formatOnlineNotification(null, false))
        assertEquals("Онлайн", ClientLogic.formatOnlineNotification(-1, true))
        assertEquals("Онлайн | 74%", ClientLogic.formatOnlineNotification(74, false))
        assertEquals("Онлайн | 74% ⚡", ClientLogic.formatOnlineNotification(74, true))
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
    fun isDuplicateSyncedSms_matchesOutgoingWithin60sWindow() {
        val t0 = 1_766_000_000_000L
        assertTrue(
            ClientLogic.isDuplicateSyncedSms(
                "client:abc", "outgoing", 1, "+79991112233", "Привет", t0,
                "android:42", "outgoing", 1, "+79991112233", "Привет", t0 + 15_000L
            )
        )
        assertTrue(
            ClientLogic.isDuplicateSyncedSms(
                "client:abc", "outgoing", 1, "+7 999 111-22-33", "Привет", t0,
                "android:42", "outgoing", 1, "+79991112233", "Привет", t0 + 15_000L
            )
        )
        // Outside 60s window -> keep both
        assertFalse(
            ClientLogic.isDuplicateSyncedSms(
                "client:abc", "outgoing", 1, "+79991112233", "Привет", t0,
                "android:42", "outgoing", 1, "+79991112233", "Привет", t0 + 120_000L
            )
        )
        // Different SIM -> keep both
        assertFalse(
            ClientLogic.isDuplicateSyncedSms(
                "client:abc", "outgoing", 0, "+79991112233", "Привет", t0,
                "android:42", "outgoing", 1, "+79991112233", "Привет", t0 + 1_000L
            )
        )
        // Different body -> keep both
        assertFalse(
            ClientLogic.isDuplicateSyncedSms(
                "client:abc", "outgoing", 1, "+79991112233", "Привет", t0,
                "android:42", "outgoing", 1, "+79991112233", "Пока", t0 + 1_000L
            )
        )
    }

    @Test
    fun extractOtpCode_extractsAndAvoidsFalsePositives() {
        assertEquals("482910", ClientLogic.extractOtpCode("Никому не сообщайте код подтверждения: 482910"))
        assertEquals("7319", ClientLogic.extractOtpCode("Your verification code is 7319."))
        assertEquals("559012", ClientLogic.extractOtpCode("559012 — ваш код для входа"))
        assertEquals("9042", ClientLogic.extractOtpCode("OTP 9042"))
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
    fun backoffDelayMs_isFixedFiveSeconds() {
        assertEquals(5_000L, ClientLogic.backoffDelayMs())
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
    fun isDuplicateSyncedSms_deduplicatesLiveIncomingAgainstAndroid() {
        val t0 = 1_766_000_000_000L
        assertTrue(
            ClientLogic.isDuplicateSyncedSms(
                "live:uuid-1", "incoming", 0, "900", "Код 1234", t0,
                "android:77", "incoming", 0, "900", "Код 1234", t0 + 8_000L
            )
        )
        assertFalse(
            ClientLogic.isDuplicateSyncedSms(
                "live:uuid-1", "incoming", 0, "900", "Код 1234", t0,
                "android:77", "incoming", 1, "900", "Код 1234", t0 + 8_000L
            )
        )
        assertFalse(
            ClientLogic.isDuplicateSyncedSms(
                "client:uuid-2", "incoming", 0, "900", "Код 1234", t0,
                "android:77", "incoming", 0, "900", "Код 1234", t0 + 1_000L
            )
        )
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
                    server.accept().use { sock ->
                        val ins = sock.getInputStream()
                        val hdr = StringBuilder()
                        while (hdr.length < 8192 && !hdr.endsWith("\r\n\r\n")) {
                            val b = ins.read()
                            if (b < 0) break
                            hdr.append(b.toChar())
                        }
                        val len = Regex("(?i)content-length:\\s*(\\d+)").find(hdr)?.groupValues?.get(1)?.toInt() ?: 0
                        var rem = len
                        val buf = ByteArray(8192)
                        while (rem > 0) {
                            val n = ins.read(buf, 0, minOf(buf.size, rem))
                            if (n < 0) break
                            rem -= n
                        }
                        val respBytes = body.toByteArray(Charsets.UTF_8)
                        sock.getOutputStream().apply {
                            write("HTTP/1.1 $statusLine\r\n$extraHeaders Content-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n".replace("\r\n ", "\r\n").toByteArray(Charsets.US_ASCII))
                            write(respBytes)
                            flush()
                        }
                    }
                }
            }.apply { start() }
            return port to t
        }

        try {
            val (okPort, okThread) = serveOnce("200 OK", "Content-Type: application/json\r\n", """{"ok":true}""")
            val seen = mutableListOf<Int>()
            val out = AppUpdater.pushServerApk("127.0.0.1:${okPort - 1}", "tok", apk, sha) { seen.add(it) }
            okThread.join(3000)
            assertEquals("""{"ok":true}""", out)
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
}
