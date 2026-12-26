package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.gsmbridge.shared.ApkDeltaCodec
import ru.gsmbridge.shared.SharedHelpers
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkDeltaCodecTest {

    @Test
    fun fastCdcDelta_reconstructsExactFileDespiteMiddleByteShift() {
        val dir = Files.createTempDirectory("tone_delta_test").toFile()
        try {
            val rng = Random(42L)
            val prefix = ByteArray(400_000).also { rng.nextBytes(it) }
            val changedMidV1 = ByteArray(180_000).also { rng.nextBytes(it) }
            // Different length (not aligned to 64 KB) to force a byte-offset shift on everything after it!
            val changedMidV2 = ByteArray(193_711).also { rng.nextBytes(it) }
            val hugeUnchangedSo = ByteArray(1_600_000).also { rng.nextBytes(it) }

            val baseApk = File(dir, "base.apk")
            FileOutputStream(baseApk).use { out ->
                out.write(prefix)
                out.write(changedMidV1)
                out.write(hugeUnchangedSo)
            }
            val newApk = File(dir, "new.apk")
            FileOutputStream(newApk).use { out ->
                out.write(prefix)
                out.write(changedMidV2)
                out.write(hugeUnchangedSo)
            }

            val manifest = ApkDeltaCodec.indexFile(baseApk)
            val serialized = ApkDeltaCodec.serializeManifest(manifest)
            val parsed = ApkDeltaCodec.parseManifest(serialized)
            assertNotNull(parsed)
            assertEquals(manifest.baseSha256, parsed!!.baseSha256)
            assertEquals(manifest.chunks.size, parsed.chunks.size)
            assertTrue("Expected multiple FastCDC chunks", parsed.chunks.size >= 15)

            val deltaFile = File(dir, "patch.delta.gz")
            val stats = ApkDeltaCodec.createDeltaFile(newApk, parsed.chunks, deltaFile)

            // Unchanged 400 KB prefix + 1.6 MB .so = 2.0 MB out of ~2.19 MB -> expect >= 80% copied despite shift!
            val reuseRatio = stats.copiedBytes.toDouble() / stats.totalBytes.toDouble()
            assertTrue("Expected high shift-invariant reuse ratio, got $reuseRatio", reuseRatio >= 0.80)
            assertTrue("Delta file should be much smaller than new APK", deltaFile.length() < newApk.length() / 3)

            val reconstructed = File(dir, "reconstructed.apk")
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(deltaFile).use { fis ->
                ApkDeltaCodec.applyDelta(
                    baseFile = baseApk,
                    deltaInput = fis,
                    gzipCompressed = true,
                    outFile = reconstructed,
                    maxBytes = SharedHelpers.MAX_SERVER_APK_BYTES,
                    digest = md
                )
            }
            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            val expectedSha = sha256(newApk)
            assertEquals(newApk.length(), reconstructed.length())
            assertEquals(expectedSha, actualSha)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extractServerApkFromStream_extractsMagiskZipInSinglePass() {
        val dir = Files.createTempDirectory("tone_zip_test").toFile()
        try {
            val payload = ByteArray(128 * 1024) { (it * 31).toByte() }
            val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
            val zipFile = File(dir, "tone-server-privapp.zip")
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.putNextEntry(ZipEntry("module.prop"))
                zos.write("id=gsmbridge_privapp\n".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry(SharedHelpers.MAGISK_APK_ENTRY))
                zos.write(payload)
                zos.closeEntry()
            }

            val outApk = File(dir, "extracted.apk")
            val (file, sha) = SharedHelpers.extractServerApkFromStream(
                openStream = { FileInputStream(zipFile) },
                extractedApkOut = outApk
            )
            assertEquals(outApk, file)
            assertEquals(payload.size.toLong(), outApk.length())
            assertEquals(expectedSha, sha)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                if (n > 0) md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
