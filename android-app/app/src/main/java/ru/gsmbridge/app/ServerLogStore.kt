package ru.gsmbridge.app

import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Bounded on-disk ring log so Tone Server events can be inspected remotely via shell/logcat. */
internal class ServerLogStore(
    private val file: File,
    private val maxLines: Int = 300,
    private val trimAtLines: Int = 400
) {
    private val lock = Any()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var lineCount = -1

    fun append(message: String, timestamp: String? = null) {
        val clean = message.replace('\r', ' ').replace('\n', ' ').trim().take(400)
        if (clean.isEmpty()) return
        val ts = timestamp ?: synchronized(lock) { fmt.format(Date()) }
        val entry = "$ts $clean\n"
        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                if (lineCount < 0) {
                    lineCount = if (file.exists()) file.readLines().size else 0
                }
                FileOutputStream(file, true).use { it.write(entry.toByteArray(Charsets.UTF_8)) }
                lineCount++
                if (lineCount >= trimAtLines) {
                    trimLocked()
                }
            }
        }
    }

    private fun trimLocked() {
        val lines = runCatching { file.readLines() }.getOrNull() ?: return
        val kept = if (lines.size > maxLines) lines.takeLast(maxLines) else lines
        val content = kept.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use { it.write(content) }
        if (!tmp.renameTo(file)) {
            FileOutputStream(file, false).use { it.write(content) }
            tmp.delete()
        }
        lineCount = kept.size
    }

    /** Returns the tail of the on-disk ring log bounded by both line count and character count. */
    fun readTail(maxLines: Int = 80, maxChars: Int = 3_600): String = synchronized(lock) {
        if (!file.exists()) return@synchronized ""
        val lines = runCatching { file.readLines() }.getOrNull() ?: return@synchronized ""
        if (lines.isEmpty()) return@synchronized ""
        val tail = lines.takeLast(maxLines.coerceAtLeast(1))
        val sb = StringBuilder()
        for (i in tail.indices.reversed()) {
            val line = tail[i]
            val addLen = line.length + if (sb.isEmpty()) 0 else 1
            if (sb.length + addLen > maxChars && sb.isNotEmpty()) break
            if (sb.isNotEmpty()) sb.insert(0, '\n')
            sb.insert(0, line)
        }
        sb.toString()
    }
}
