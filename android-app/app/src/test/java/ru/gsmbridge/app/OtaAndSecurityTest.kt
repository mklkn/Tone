package ru.gsmbridge.app

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.SharedHelpers
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class OtaAndSecurityTest {

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun nextSignal(queue: LinkedBlockingQueue<Pair<String, JSONObject>>): Pair<String, JSONObject> {
        val item = queue.poll(5, TimeUnit.SECONDS)
        assertNotNull("Timed out waiting for OTA signal", item)
        return item!!
    }

    @Test
    fun otaChunkReceiver_rejectsNegativeSeqOutOfOrderAndOversize() {
        val tmpDir = Files.createTempDirectory("ota-neg-test").toFile()
        val signals = LinkedBlockingQueue<Pair<String, JSONObject>>()
        val receiver = OtaDataChannelReceiver(
            context = null,
            sendSignal = { type, payload -> signals.put(type to payload) },
            onLog = {},
            otaDirProvider = { tmpDir },
            onApplyFile = { file, _, _, _, _, onResult ->
                file.delete()
                onResult(false, "unexpected_apply")
            }
        )
        try {
            // Oversize begin (> MAX_SERVER_APK_BYTES) rejected
            receiver.handleChunkBegin(
                JSONObject()
                    .put("session_id", "s-big")
                    .put("size", SharedHelpers.MAX_SERVER_APK_BYTES + 1L)
                    .put("sha256", "a".repeat(64))
            )
            val (bigType, bigAck) = nextSignal(signals)
            assertEquals("ota.chunk_ack", bigType)
            assertFalse(bigAck.getBoolean("ok"))
            assertEquals("invalid_size", bigAck.getString("detail"))

            // Valid begin for 8-byte payload
            receiver.handleChunkBegin(
                JSONObject()
                    .put("session_id", "s-1")
                    .put("size", 8L)
                    .put("sha256", "b".repeat(64))
            )
            val (beginType, beginAck) = nextSignal(signals)
            assertEquals("ota.chunk_ack", beginType)
            assertTrue(beginAck.getBoolean("ok"))
            assertEquals(-1, beginAck.getInt("seq"))

            // Negative seq must be rejected as bad_seq (not treated as duplicate)
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "s-1")
                    .put("seq", -1)
                    .put("data", Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)))
            )
            val (negType, negAck) = nextSignal(signals)
            assertEquals("ota.chunk_ack", negType)
            assertFalse(negAck.getBoolean("ok"))
            assertEquals("bad_seq", negAck.getString("detail"))

            // Out-of-order seq (1 before 0) rejected
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "s-1")
                    .put("seq", 1)
                    .put("data", Base64.getEncoder().encodeToString(byteArrayOf(5, 6, 7, 8)))
            )
            val (oooType, oooAck) = nextSignal(signals)
            assertEquals("ota.chunk_ack", oooType)
            assertFalse(oooAck.getBoolean("ok"))
            assertEquals("out_of_order", oooAck.getString("detail"))

            // Valid seq 0 accepted
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "s-1")
                    .put("seq", 0)
                    .put("data", Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)))
            )
            val (_, ok0) = nextSignal(signals)
            assertTrue(ok0.getBoolean("ok"))
            assertEquals(0, ok0.getInt("seq"))

            // Oversize chunk (4 + 8 > declared size 8) rejected and cleans up session
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "s-1")
                    .put("seq", 1)
                    .put("data", Base64.getEncoder().encodeToString(ByteArray(8) { 9 }))
            )
            val (ovType, ovAck) = nextSignal(signals)
            assertEquals("ota.chunk_ack", ovType)
            assertFalse(ovAck.getBoolean("ok"))
            assertEquals("bad_chunk", ovAck.getString("detail"))
            assertTrue(tmpDir.listFiles().orEmpty().isEmpty())
        } finally {
            receiver.release()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun otaChunkReceiver_duplicateSeqIdempotentAndValidCommitInvokesOnApplyFile() {
        val tmpDir = Files.createTempDirectory("ota-ok-test").toFile()
        val signals = LinkedBlockingQueue<Pair<String, JSONObject>>()
        val appliedBytes = AtomicReference<ByteArray?>()
        val appliedSha = AtomicReference<String?>()
        val appliedFlags = AtomicReference<Triple<Boolean, Boolean, String>?>()

        val payload = "tone-ota-payload-chunk0|tone-ota-payload-chunk1".toByteArray(Charsets.UTF_8)
        val part0 = payload.copyOfRange(0, 24)
        val part1 = payload.copyOfRange(24, payload.size)
        val expectedSha = sha256Hex(payload)

        val receiver = OtaDataChannelReceiver(
            context = null,
            sendSignal = { type, payloadObj -> signals.put(type to payloadObj) },
            onLog = {},
            otaDirProvider = { tmpDir },
            onApplyFile = { file, sha, delta, gzip, baseSha, onResult ->
                val bytes = file.readBytes()
                appliedBytes.set(bytes)
                appliedSha.set(sha)
                appliedFlags.set(Triple(delta, gzip, baseSha))
                file.delete()
                val actualSha = sha256Hex(bytes)
                if (actualSha == sha) onResult(true, "installing") else onResult(false, "sha256_mismatch")
            }
        )
        try {
            receiver.handleChunkBegin(
                JSONObject()
                    .put("session_id", "sess-ok-42")
                    .put("size", payload.size.toLong())
                    .put("sha256", expectedSha.uppercase())
                    .put("delta", true)
                    .put("gzip", true)
                    .put("base_sha256", "C".repeat(64))
            )
            assertTrue(nextSignal(signals).second.getBoolean("ok"))

            // Seq 0
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "sess-ok-42")
                    .put("seq", 0)
                    .put("data", Base64.getEncoder().encodeToString(part0))
            )
            assertTrue(nextSignal(signals).second.getBoolean("ok"))

            // Duplicate retry of seq 0 must ack ok=true without duplicating bytes
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "sess-ok-42")
                    .put("seq", 0)
                    .put("data", Base64.getEncoder().encodeToString(part0))
            )
            val (_, dupAck) = nextSignal(signals)
            assertTrue(dupAck.getBoolean("ok"))
            assertEquals(0, dupAck.getInt("seq"))

            // Negative seq after seq 0 must still fail with bad_seq
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "sess-ok-42")
                    .put("seq", -2)
                    .put("data", Base64.getEncoder().encodeToString(part0))
            )
            val (_, negAck) = nextSignal(signals)
            assertFalse(negAck.getBoolean("ok"))
            assertEquals("bad_seq", negAck.getString("detail"))

            // Seq 1
            receiver.handleChunkData(
                JSONObject()
                    .put("session_id", "sess-ok-42")
                    .put("seq", 1)
                    .put("data", Base64.getEncoder().encodeToString(part1))
            )
            assertTrue(nextSignal(signals).second.getBoolean("ok"))

            // Commit invokes onApplyFile with exact payload and lowercase SHA-256
            receiver.handleChunkCommit(JSONObject().put("session_id", "sess-ok-42"))
            val (resType, resObj) = nextSignal(signals)
            assertEquals("ota.result", resType)
            assertEquals("sess-ok-42", resObj.getString("session_id"))
            assertTrue(resObj.getBoolean("ok"))
            assertEquals("installing", resObj.getString("detail"))

            assertArrayEquals(payload, appliedBytes.get())
            assertEquals(expectedSha, appliedSha.get())
            assertEquals(Triple(true, true, "c".repeat(64)), appliedFlags.get())
        } finally {
            receiver.release()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun buildPmInstallCommand_includesWatchdogCleanupAndSizeStreaming() {
        val apkPath = "/data/user/0/ru.gsmbridge.app/cache/ota/bridge_update_123.apk"
        val cmd = BridgeUpdateServer.buildPmInstallCommand(apkPath, 1_234_567L)

        assertTrue(cmd.contains("nohup sh -c"))
        assertTrue(cmd.contains("kill -0 \"\$1\""))
        assertTrue(cmd.contains("rm -f \"\$2\""))
        assertTrue(cmd.contains("pidof \"\$3\""))
        assertTrue(cmd.contains("am start-foreground-service --user 0 -n \"\$3/.BridgeService\""))
        assertTrue(cmd.contains("'$apkPath' 'ru.gsmbridge.app'"))
        assertTrue(cmd.endsWith("cat '$apkPath' | pm install -r -S 1234567"))

        val customCmd = BridgeUpdateServer.buildPmInstallCommand("/tmp/app.apk", 4096L, "ru.gsmbridge.custom")
        assertTrue(customCmd.contains("'/tmp/app.apk' 'ru.gsmbridge.custom'"))
        assertTrue(customCmd.endsWith("cat '/tmp/app.apk' | pm install -r -S 4096"))
    }
}
