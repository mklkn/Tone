package ru.gsmbridge.shared

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Shift-invariant FastCDC binary delta codec for Tone Server OTA updates.
 * Reconstructs a 100% byte-for-byte identical signed APK (preserving APK Signature v1/v2)
 * while skipping unchanged blocks such as libjingle_peerconnection_so.so (~5.4 MB).
 */
object ApkDeltaCodec {
    const val PROTOCOL_HEADER = "fastcdc-v1"
    private const val MAGIC = 0x54444C31 // "TDL1"
    private const val OP_EOF: Byte = 0
    private const val OP_COPY: Byte = 1
    private const val OP_LITERAL: Byte = 2

    private const val MIN_CHUNK = 16 * 1024
    private const val NORMAL_CHUNK = 64 * 1024
    private const val MAX_CHUNK = 128 * 1024
    private const val MASK_S = 0x0001_FFFF_0000L // 17 bits -> stricter before NORMAL_CHUNK
    private const val MASK_L = 0x0000_7FFF_0000L // 15 bits -> looser after NORMAL_CHUNK
    private const val IO_BUF = 256 * 1024

    // Deterministic SplitMix64 table for Gear rolling hash (fast, zero runtime RNG).
    private val GEAR: LongArray = LongArray(256).also { tbl ->
        var z = 0x9E3779B97F4A7C15uL
        for (i in 0 until 256) {
            z += 0x9E3779B97F4A7C15uL
            var x = z
            x = (x xor (x shr 30)) * 0xBF58476D1CE4E5B9uL
            x = (x xor (x shr 27)) * 0x94D049BB133111EBuL
            tbl[i] = (x xor (x shr 31)).toLong()
        }
    }

    data class Chunk(val offset: Long, val length: Int, val hashHex: String)

    data class Manifest(
        val baseSha256: String,
        val baseSize: Long,
        val gzipSupported: Boolean,
        val chunks: List<Chunk>
    )

    data class DeltaStats(
        val totalBytes: Long,
        val copiedBytes: Long,
        val literalBytes: Long,
        val compressedBytes: Long
    )

    /** Indexes [file] into content-defined chunks and computes its full SHA-256 in a single pass. */
    fun indexFile(file: File): Manifest {
        val chunks = ArrayList<Chunk>(maxOf(16, (file.length() / NORMAL_CHUNK).toInt() + 8))
        val fullMd = MessageDigest.getInstance("SHA-256")
        val chunkMd = MessageDigest.getInstance("SHA-256")
        var total = 0L
        scanChunks(file, fullMd) { offset, buf, len ->
            chunkMd.reset()
            chunkMd.update(buf, 0, len)
            chunks.add(Chunk(offset, len, hex16(chunkMd.digest())))
            total += len
        }
        val sha = hexFull(fullMd.digest())
        return Manifest(baseSha256 = sha, baseSize = total, gzipSupported = true, chunks = chunks)
    }

    fun serializeManifest(manifest: Manifest): String {
        val arr = JSONArray()
        for (c in manifest.chunks) {
            arr.put("${c.offset}:${c.length}:${c.hashHex}")
        }
        return JSONObject().apply {
            put("version", 1)
            put("gzip", manifest.gzipSupported)
            put("base_sha256", manifest.baseSha256)
            put("base_size", manifest.baseSize)
            put("chunks", arr)
        }.toString()
    }

    fun parseManifest(rawJson: String): Manifest? = runCatching {
        val obj = JSONObject(rawJson)
        if (obj.optInt("version", 0) != 1) return null
        val baseSha = obj.optString("base_sha256").trim().lowercase()
        val baseSize = obj.optLong("base_size", -1L)
        val gzip = obj.optBoolean("gzip", false)
        val arr = obj.optJSONArray("chunks") ?: JSONArray()
        val list = ArrayList<Chunk>(arr.length())
        for (i in 0 until arr.length()) {
            val parts = arr.optString(i).split(':')
            if (parts.size != 3) continue
            val off = parts[0].toLongOrNull() ?: continue
            val len = parts[1].toIntOrNull() ?: continue
            val h = parts[2]
            if (off >= 0L && len > 0 && h.length == 32) {
                list.add(Chunk(off, len, h))
            }
        }
        Manifest(baseSha256 = baseSha, baseSize = baseSize, gzipSupported = gzip, chunks = list)
    }.getOrNull()

    /**
     * Writes a GZIP-compressed delta from [baseChunks] to [newFile] into [outDeltaFile].
     * Adjacent COPY ranges are coalesced to keep the patch stream tiny.
     */
    fun createDeltaFile(newFile: File, baseChunks: List<Chunk>, outDeltaFile: File): DeltaStats {
        val index = HashMap<String, Chunk>(baseChunks.size * 2)
        for (c in baseChunks) index.putIfAbsent(c.hashHex, c)

        val chunkMd = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var copied = 0L
        var literal = 0L
        var pendingCopyOffset = -1L
        var pendingCopyLen = 0

        BufferedOutputStream(FileOutputStream(outDeltaFile), IO_BUF).use { rawOut ->
            GZIPOutputStream(rawOut, 64 * 1024).use { gzOut ->
                val dos = DataOutputStream(BufferedOutputStream(gzOut, 64 * 1024))
                dos.writeInt(MAGIC)

                fun flushPendingCopy() {
                    if (pendingCopyLen > 0) {
                        dos.writeByte(OP_COPY.toInt())
                        dos.writeLong(pendingCopyOffset)
                        dos.writeInt(pendingCopyLen)
                        pendingCopyOffset = -1L
                        pendingCopyLen = 0
                    }
                }

                scanChunks(newFile, null) { _, buf, len ->
                    chunkMd.reset()
                    chunkMd.update(buf, 0, len)
                    val hash = hex16(chunkMd.digest())
                    val hit = index[hash]
                    total += len
                    if (hit != null && hit.length == len) {
                        copied += len
                        if (pendingCopyLen > 0 &&
                            pendingCopyOffset + pendingCopyLen == hit.offset &&
                            pendingCopyLen <= Int.MAX_VALUE - len
                        ) {
                            pendingCopyLen += len
                        } else {
                            flushPendingCopy()
                            pendingCopyOffset = hit.offset
                            pendingCopyLen = len
                        }
                    } else {
                        flushPendingCopy()
                        literal += len
                        dos.writeByte(OP_LITERAL.toInt())
                        dos.writeInt(len)
                        dos.write(buf, 0, len)
                    }
                }
                flushPendingCopy()
                dos.writeByte(OP_EOF.toInt())
                dos.flush()
            }
        }
        return DeltaStats(
            totalBytes = total,
            copiedBytes = copied,
            literalBytes = literal,
            compressedBytes = outDeltaFile.length()
        )
    }

    private class NonClosingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        override fun close() {
            // Keep caller's underlying stream/socket open (e.g. for bounded.drainRemaining()).
        }
    }

    /**
     * Applies a delta stream (raw or GZIP-wrapped) against [baseFile] to produce [outFile],
     * updating [digest] with every reconstructed byte and enforcing [maxBytes].
     */
    fun applyDelta(
        baseFile: File,
        deltaInput: InputStream,
        gzipCompressed: Boolean,
        outFile: File,
        maxBytes: Long,
        digest: MessageDigest? = null
    ): Long {
        if (gzipCompressed) {
            GZIPInputStream(NonClosingInputStream(deltaInput), 64 * 1024).use { gz ->
                return applyDeltaStream(baseFile, gz, outFile, maxBytes, digest)
            }
        }
        return applyDeltaStream(baseFile, deltaInput, outFile, maxBytes, digest)
    }

    private fun applyDeltaStream(
        baseFile: File,
        unwrapped: InputStream,
        outFile: File,
        maxBytes: Long,
        digest: MessageDigest?
    ): Long {
        val baseLen = baseFile.length()
        val src = if (unwrapped is GZIPInputStream) unwrapped else BufferedInputStream(unwrapped, 64 * 1024)
        val dis = DataInputStream(src)
        val magic = dis.readInt()
        if (magic != MAGIC) error("invalid_delta_magic")

        var written = 0L
        val buf = ByteArray(64 * 1024)
        RandomAccessFile(baseFile, "r").use { raf ->
            BufferedOutputStream(FileOutputStream(outFile), IO_BUF).use { out ->
                while (true) {
                    val op = dis.readByte()
                    when (op) {
                        OP_EOF -> break
                        OP_COPY -> {
                            val off = dis.readLong()
                            val len = dis.readInt()
                            if (off < 0L || len <= 0 || len.toLong() > baseLen || off > baseLen - len.toLong()) {
                                error("invalid_delta_copy_range")
                            }
                            written += len
                            if (written > maxBytes) error("delta_output_exceeds_limit")
                            raf.seek(off)
                            var rem = len
                            while (rem > 0) {
                                val n = raf.read(buf, 0, minOf(buf.size, rem))
                                if (n <= 0) error("unexpected_base_eof")
                                digest?.update(buf, 0, n)
                                out.write(buf, 0, n)
                                rem -= n
                            }
                        }
                        OP_LITERAL -> {
                            val len = dis.readInt()
                            if (len <= 0 || len > MAX_CHUNK * 2) error("invalid_delta_literal_len")
                            written += len
                            if (written > maxBytes) error("delta_output_exceeds_limit")
                            var rem = len
                            while (rem > 0) {
                                val n = dis.read(buf, 0, minOf(buf.size, rem))
                                if (n <= 0) error("unexpected_delta_eof")
                                digest?.update(buf, 0, n)
                                out.write(buf, 0, n)
                                rem -= n
                            }
                        }
                        else -> error("unknown_delta_op_$op")
                    }
                }
                out.flush()
            }
        }
        return written
    }

    /** GZIP-compresses [srcFile] to [outGzFile] using a fast 256 KB stream buffer. */
    fun gzipFile(srcFile: File, outGzFile: File): Long {
        BufferedInputStream(FileInputStream(srcFile), IO_BUF).use { input ->
            BufferedOutputStream(FileOutputStream(outGzFile), IO_BUF).use { rawOut ->
                GZIPOutputStream(rawOut, 64 * 1024).use { gzOut ->
                    val buf = ByteArray(IO_BUF)
                    var n = input.read(buf)
                    while (n >= 0) {
                        if (n > 0) gzOut.write(buf, 0, n)
                        n = input.read(buf)
                    }
                }
            }
        }
        return outGzFile.length()
    }

    private fun scanChunks(
        file: File,
        fullDigest: MessageDigest?,
        onChunk: (offset: Long, chunkBuf: ByteArray, length: Int) -> Unit
    ) {
        val chunk = ByteArray(MAX_CHUNK)
        var chunkLen = 0
        var chunkStart = 0L
        var fp = 0L
        val readBuf = ByteArray(IO_BUF)

        BufferedInputStream(FileInputStream(file), IO_BUF).use { input ->
            var n = input.read(readBuf)
            while (n >= 0) {
                if (n > 0) {
                    fullDigest?.update(readBuf, 0, n)
                    var i = 0
                    while (i < n) {
                        if (chunkLen < MIN_CHUNK) {
                            val copy = minOf(MIN_CHUNK - chunkLen, n - i)
                            System.arraycopy(readBuf, i, chunk, chunkLen, copy)
                            chunkLen += copy
                            i += copy
                            if (chunkLen == MIN_CHUNK) fp = 0L
                            continue
                        }
                        val b = readBuf[i++]
                        chunk[chunkLen++] = b
                        fp = (fp shl 1) + GEAR[b.toInt() and 0xFF]
                        val mask = if (chunkLen < NORMAL_CHUNK) MASK_S else MASK_L
                        if (chunkLen == MAX_CHUNK || (fp and mask) == 0L) {
                            onChunk(chunkStart, chunk, chunkLen)
                            chunkStart += chunkLen
                            chunkLen = 0
                            fp = 0L
                        }
                    }
                }
                n = input.read(readBuf)
            }
        }
        if (chunkLen > 0) {
            onChunk(chunkStart, chunk, chunkLen)
        }
    }

    private fun hex16(bytes: ByteArray): String {
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private fun hexFull(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')
}
