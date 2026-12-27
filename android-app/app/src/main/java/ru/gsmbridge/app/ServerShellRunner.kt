package ru.gsmbridge.app

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ServerShellRunner(
    private val maxOutputBytes: Int = 256 * 1024,
    private val chunkBytes: Int = 2 * 1024,
    private val flushIntervalMs: Long = 150L,
    private val defaultTimeoutSec: Int = 30,
    private val maxTimeoutSec: Int = 120,
    private val argvBuilder: ((command: String, useRoot: Boolean) -> List<String>)? = null,
    private val rootPidKiller: (Int) -> Unit = { pid ->
        val script = "kill_tree() { for c in \$(pgrep -P \"\$1\" 2>/dev/null); do kill_tree \"\$c\"; done; kill -9 \"\$1\" 2>/dev/null; }; " +
            "kill_tree $pid; pkill -9 -P $pid 2>/dev/null; kill -9 -$pid $pid 2>/dev/null"
        RootHelper.exec(script, 5)
    },
    private val shPidKiller: (Int) -> Unit = { pid ->
        val script = "kill_tree() { for c in \$(pgrep -P \"\$1\" 2>/dev/null); do kill_tree \"\$c\"; done; kill -9 \"\$1\" 2>/dev/null; }; " +
            "kill_tree $pid; pkill -9 -P $pid 2>/dev/null; kill -9 -$pid $pid 2>/dev/null"
        runCatching {
            val p = ProcessBuilder("/system/bin/sh", "-c", script).redirectErrorStream(true).start()
            p.waitFor(5, TimeUnit.SECONDS)
            runCatching { p.destroyForcibly() }
        }
    }
) {
    private class ActiveExec(
        val execId: String,
        val useRoot: Boolean,
        val emitExitOnce: (code: Int, timedOut: Boolean, truncated: Boolean) -> Unit,
        var process: Process? = null,
        var rootPid: Int? = null,
        var workerThread: Thread? = null
    )

    private val lock = Any()

    @Volatile
    private var activeExec: ActiveExec? = null

    fun isRunning(): Boolean = synchronized(lock) { activeExec?.process?.isAlive == true }

    internal fun clampTimeoutSec(raw: Int): Int =
        if (raw <= 0) defaultTimeoutSec else raw.coerceIn(1, maxTimeoutSec)

    internal fun buildCommandArgv(command: String, useRoot: Boolean): List<String> =
        if (useRoot) {
            listOf("su", "-c", "echo ${PID_MARKER}\$\$; $command")
        } else {
            listOf("/system/bin/sh", "-c", "echo ${PID_MARKER}\$\$; $command")
        }

    private fun isCurrentExec(exec: ActiveExec): Boolean =
        synchronized(lock) { activeExec === exec }

    private fun killPidTreeAsync(pid: Int, useRoot: Boolean) {
        if (pid <= 0) return
        Thread({ runCatching { if (useRoot) rootPidKiller(pid) else shPidKiller(pid) } }, "tone-shell-kill-$pid").apply {
            isDaemon = true
            start()
        }
    }

    fun runAsync(
        execId: String,
        command: String,
        useRoot: Boolean,
        timeoutSec: Int = defaultTimeoutSec,
        onChunk: (execId: String, text: String) -> Unit,
        onExit: (execId: String, exitCode: Int, timedOut: Boolean, truncated: Boolean) -> Unit
    ): Boolean {
        if (command.isBlank()) return false
        val exitEmitted = AtomicBoolean(false)
        val emitExitOnce: (Int, Boolean, Boolean) -> Unit = { code, isTimedOut, isTruncated ->
            if (exitEmitted.compareAndSet(false, true)) {
                runCatching { onExit(execId, code, isTimedOut, isTruncated) }
            }
        }
        val exec = ActiveExec(execId = execId, useRoot = useRoot, emitExitOnce = emitExitOnce)
        synchronized(lock) {
            if (activeExec != null) return false
            activeExec = exec
        }

        val clampedTimeout = clampTimeoutSec(timeoutSec)
        val argv = argvBuilder?.invoke(command, useRoot) ?: buildCommandArgv(command, useRoot)
        val worker = Thread({
            var proc: Process? = null
            var watchdog: Thread? = null
            val workerDone = CountDownLatch(1)
            val timedOut = AtomicBoolean(false)
            var truncated = false
            var exitCode = -1
            try {
                val started = ProcessBuilder(argv)
                    .redirectErrorStream(true)
                    .start()
                runCatching { started.outputStream.close() }
                val abortedBeforeRegister = synchronized(lock) {
                    if (activeExec !== exec) {
                        true
                    } else {
                        exec.process = started
                        false
                    }
                }
                if (abortedBeforeRegister) {
                    runCatching { started.destroy() }
                    runCatching { started.destroyForcibly() }
                    runCatching { started.inputStream.close() }
                    return@Thread
                }
                proc = started

                val currentWorker = Thread.currentThread()
                watchdog = Thread({
                    try {
                        val finished = workerDone.await(clampedTimeout.toLong(), TimeUnit.SECONDS)
                        if (!finished) {
                            timedOut.set(true)
                            val rootPid = synchronized(lock) {
                                if (activeExec === exec) exec.rootPid else null
                            }
                            if (rootPid != null) killPidTreeAsync(rootPid, exec.useRoot)
                            runCatching { started.destroy() }
                            runCatching { started.destroyForcibly() }
                            runCatching { started.inputStream.close() }
                            runCatching { currentWorker.interrupt() }
                        }
                    } catch (_: InterruptedException) {
                        // Worker exited before timeout.
                    }
                }, "tone-shell-timeout-$execId").apply {
                    isDaemon = true
                    start()
                }

                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                val pending = ByteArrayOutputStream(minOf(chunkBytes, 8 * 1024).coerceAtLeast(64))
                var carry = ByteArray(0)
                var totalBytes = 0
                var lastFlushMs = 0L

                fun emitChunk(text: String) {
                    if (text.isNotEmpty() && isCurrentExec(exec)) {
                        onChunk(execId, text)
                    }
                }

                fun decodeBytes(bytes: ByteArray, endOfInput: Boolean): String {
                    val combined = if (carry.isEmpty()) bytes else carry + bytes
                    if (combined.isEmpty() && !endOfInput) return ""
                    val inBuf = ByteBuffer.wrap(combined)
                    val outBuf = CharBuffer.allocate(combined.size + 4)
                    val result = decoder.decode(inBuf, outBuf, endOfInput)
                    if (endOfInput) {
                        decoder.flush(outBuf)
                        carry = ByteArray(0)
                    } else if (!result.isError && inBuf.hasRemaining()) {
                        carry = ByteArray(inBuf.remaining())
                        inBuf.get(carry)
                    } else {
                        carry = ByteArray(0)
                    }
                    outBuf.flip()
                    return outBuf.toString()
                }

                fun flushPending(endOfInput: Boolean) {
                    if (pending.size() == 0 && !(endOfInput && carry.isNotEmpty())) return
                    val text = decodeBytes(pending.toByteArray(), endOfInput)
                    pending.reset()
                    lastFlushMs = System.currentTimeMillis()
                    emitChunk(text)
                }

                fun appendOutputBytes(buf: ByteArray, offset: Int, len: Int) {
                    if (len <= 0 || truncated) return
                    val remaining = maxOutputBytes - totalBytes
                    val toTake = minOf(len, remaining)
                    if (toTake > 0) {
                        pending.write(buf, offset, toTake)
                        totalBytes += toTake
                    }
                    if (totalBytes >= maxOutputBytes) {
                        truncated = true
                        flushPending(endOfInput = true)
                        emitChunk("\n[output truncated at ${maxOutputBytes / 1024} KB]")
                    } else if (
                        pending.size() >= chunkBytes ||
                        System.currentTimeMillis() - lastFlushMs >= flushIntervalMs
                    ) {
                        flushPending(endOfInput = false)
                    }
                }

                var awaitingPidLine = true
                var pidScanLines = 0
                var skippingLongLine = false
                val pidHeaderBuf = ByteArrayOutputStream(64)

                fun handlePidHeader(completeLine: Boolean) {
                    val raw = pidHeaderBuf.toByteArray()
                    pidHeaderBuf.reset()
                    val text = String(raw, Charsets.UTF_8).trimEnd('\r', '\n')
                    val pid = if (completeLine) parsePidMarker(text) else null
                    if (pid != null) {
                        awaitingPidLine = false
                        val killedMeanwhile = synchronized(lock) {
                            if (activeExec === exec) {
                                exec.rootPid = pid
                                false
                            } else {
                                true
                            }
                        }
                        if (killedMeanwhile) killPidTreeAsync(pid, exec.useRoot)
                        return
                    }
                    appendOutputBytes(raw, 0, raw.size)
                    if (completeLine) {
                        pidScanLines++
                        if (pidScanLines >= MAX_PID_SCAN_LINES) {
                            awaitingPidLine = false
                        }
                    } else {
                        skippingLongLine = true
                    }
                }

                val readBuf = ByteArray(minOf(4096, chunkBytes).coerceAtLeast(64))
                started.inputStream.use { input ->
                    var n = input.read(readBuf)
                    while (n >= 0) {
                        if (n > 0 && !truncated) {
                            var startOff = 0
                            if (awaitingPidLine) {
                                var i = 0
                                while (i < n && awaitingPidLine) {
                                    val b = readBuf[i++]
                                    if (skippingLongLine) {
                                        appendOutputBytes(readBuf, i - 1, 1)
                                        if (b == '\n'.code.toByte()) {
                                            skippingLongLine = false
                                            pidScanLines++
                                            if (pidScanLines >= MAX_PID_SCAN_LINES) {
                                                awaitingPidLine = false
                                            }
                                        }
                                        startOff = i
                                    } else {
                                        pidHeaderBuf.write(b.toInt())
                                        if (b == '\n'.code.toByte()) {
                                            handlePidHeader(completeLine = true)
                                            startOff = i
                                        } else if (pidHeaderBuf.size() >= MAX_PID_LINE_BYTES) {
                                            handlePidHeader(completeLine = false)
                                            startOff = i
                                        }
                                    }
                                }
                                if (awaitingPidLine) startOff = n
                            }
                            if (!awaitingPidLine && startOff < n) {
                                appendOutputBytes(readBuf, startOff, n - startOff)
                            }
                        }
                        n = input.read(readBuf)
                    }
                }
                if (awaitingPidLine && pidHeaderBuf.size() > 0) {
                    handlePidHeader(completeLine = true)
                }
                if (!truncated) {
                    flushPending(endOfInput = true)
                }

                if (timedOut.get() || !isCurrentExec(exec)) {
                    runCatching { started.waitFor(500, TimeUnit.MILLISECONDS) }
                } else {
                    started.waitFor()
                }
                exitCode = runCatching { started.exitValue() }.getOrDefault(-1)
            } catch (e: Exception) {
                if (!timedOut.get() && isCurrentExec(exec)) {
                    runCatching { onChunk(execId, "ERROR: ${e.message}") }
                }
            } finally {
                workerDone.countDown()
                watchdog?.interrupt()
                runCatching { watchdog?.join(500) }
                if (proc != null && proc.isAlive) {
                    runCatching { proc.destroy() }
                    runCatching { proc.destroyForcibly() }
                }
                val shouldEmitExit = synchronized(lock) {
                    if (activeExec === exec) {
                        activeExec = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldEmitExit) {
                    emitExitOnce(exitCode, timedOut.get(), truncated)
                }
            }
        }, "tone-shell-$execId")
        synchronized(lock) {
            if (activeExec === exec) {
                exec.workerThread = worker
            }
        }
        worker.isDaemon = true
        worker.start()
        return true
    }

    fun kill(execId: String? = null): Boolean {
        val emitExit: (Int, Boolean, Boolean) -> Unit
        val rootPid: Int?
        val useRoot: Boolean
        val proc: Process?
        val worker: Thread?
        synchronized(lock) {
            val current = activeExec ?: return false
            if (execId != null && current.execId != execId) return false
            activeExec = null
            emitExit = current.emitExitOnce
            rootPid = current.rootPid
            useRoot = current.useRoot
            proc = current.process
            worker = current.workerThread
        }
        if (rootPid != null && rootPid > 0) {
            killPidTreeAsync(rootPid, useRoot)
        }
        if (proc != null) {
            runCatching { proc.destroy() }
            runCatching { proc.destroyForcibly() }
            runCatching { proc.inputStream.close() }
        }
        runCatching { worker?.interrupt() }
        emitExit(-1, false, false)
        return true
    }

    companion object {
        internal const val PID_MARKER = "__TONE_PID__"
        private const val MAX_PID_LINE_BYTES = 64
        private const val MAX_PID_SCAN_LINES = 8

        internal fun parsePidMarker(line: String): Int? {
            if (!line.startsWith(PID_MARKER)) return null
            val num = line.removePrefix(PID_MARKER).trim()
            if (num.isEmpty() || !num.all { it.isDigit() }) return null
            return num.toIntOrNull()?.takeIf { it > 0 }
        }
    }
}
