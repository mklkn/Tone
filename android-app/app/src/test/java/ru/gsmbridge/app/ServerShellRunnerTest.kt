package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ServerShellRunnerTest {

    private val isWindows = (System.getProperty("os.name") ?: "").lowercase().contains("win")

    private fun localArgv(cmd: String): List<String> =
        if (isWindows) listOf("cmd", "/c", cmd) else listOf("/bin/sh", "-c", cmd)

    @Test
    fun runAsync_streamsOutputAndStripsRootPidMarker() {
        val chunks = CopyOnWriteArrayList<String>()
        val exitLatch = CountDownLatch(1)
        val exitCode = AtomicInteger(-99)
        val timedOut = AtomicBoolean(true)

        val runner = ServerShellRunner(
            flushIntervalMs = 10L,
            argvBuilder = { cmd, _ -> localArgv(cmd) },
            rootPidKiller = {}
        )
        val cmd = if (isWindows) "echo __TONE_PID__4242& echo hello-tone" else "echo __TONE_PID__4242; echo hello-tone"

        assertTrue(
            runner.runAsync(
                execId = "e1",
                command = cmd,
                useRoot = true,
                timeoutSec = 10,
                onChunk = { _, text -> chunks.add(text) },
                onExit = { _, code, to, _ ->
                    exitCode.set(code)
                    timedOut.set(to)
                    exitLatch.countDown()
                }
            )
        )
        assertTrue("Command should exit", exitLatch.await(10, TimeUnit.SECONDS))
        val joined = chunks.joinToString("")
        assertFalse("Internal PID marker must be stripped: $joined", joined.contains("__TONE_PID__"))
        assertTrue("Expected command output, got: $joined", joined.contains("hello-tone"))
        assertEquals(0, exitCode.get())
        assertFalse(timedOut.get())
    }

    @Test
    fun runAsync_enforcesTimeoutAndCallsRootPidKiller() {
        val exitLatch = CountDownLatch(1)
        val killerLatch = CountDownLatch(1)
        val killedPid = AtomicInteger(0)
        val timedOut = AtomicBoolean(false)

        val runner = ServerShellRunner(
            flushIntervalMs = 10L,
            argvBuilder = { cmd, _ -> localArgv(cmd) },
            rootPidKiller = { pid ->
                killedPid.set(pid)
                killerLatch.countDown()
            }
        )
        val sleepCmd = if (isWindows) {
            "echo __TONE_PID__7777& ping -n 10 127.0.0.1 >NUL"
        } else {
            "echo __TONE_PID__7777; sleep 10"
        }

        assertTrue(
            runner.runAsync(
                execId = "e-timeout",
                command = sleepCmd,
                useRoot = true,
                timeoutSec = 1,
                onChunk = { _, _ -> },
                onExit = { _, _, to, _ ->
                    timedOut.set(to)
                    exitLatch.countDown()
                }
            )
        )
        assertTrue("Timed-out command should finish", exitLatch.await(10, TimeUnit.SECONDS))
        assertTrue("Expected timedOut=true", timedOut.get())
        assertTrue("Expected rootPidKiller invocation", killerLatch.await(3, TimeUnit.SECONDS))
        assertEquals(7777, killedPid.get())
    }

    @Test
    fun kill_suppressesStaleChunksEmitsSingleExitAndKillsRootPid() {
        val startedLatch = CountDownLatch(1)
        val killerLatch = CountDownLatch(1)
        val exitLatch = CountDownLatch(1)
        val killedPid = AtomicInteger(0)
        val staleChunkAfterKill = AtomicBoolean(false)
        val exitCount = AtomicInteger(0)
        val killedFlag = AtomicBoolean(false)

        val runner = ServerShellRunner(
            flushIntervalMs = 10L,
            argvBuilder = { cmd, _ -> localArgv(cmd) },
            rootPidKiller = { pid ->
                killedPid.set(pid)
                killerLatch.countDown()
            }
        )
        val longCmd = if (isWindows) {
            "echo __TONE_PID__8888& echo READY& ping -n 10 127.0.0.1 >NUL& echo AFTER"
        } else {
            "echo __TONE_PID__8888; echo READY; sleep 10; echo AFTER"
        }

        assertTrue(
            runner.runAsync(
                execId = "e-kill",
                command = longCmd,
                useRoot = true,
                timeoutSec = 15,
                onChunk = { _, text ->
                    if (killedFlag.get()) {
                        staleChunkAfterKill.set(true)
                    } else if (text.contains("READY")) {
                        startedLatch.countDown()
                    }
                },
                onExit = { _, _, _, _ ->
                    exitCount.incrementAndGet()
                    exitLatch.countDown()
                }
            )
        )
        assertTrue("Waiting for READY chunk", startedLatch.await(5, TimeUnit.SECONDS))
        killedFlag.set(true)
        assertTrue(runner.kill("e-kill"))
        assertTrue("Expected rootPidKiller on kill()", killerLatch.await(3, TimeUnit.SECONDS))
        assertEquals(8888, killedPid.get())
        assertTrue("kill() must emit onExit so Terminal unblocks", exitLatch.await(3, TimeUnit.SECONDS))
        Thread.sleep(300L)
        assertFalse("Stale chunks must be suppressed after kill()", staleChunkAfterKill.get())
        assertEquals("onExit must fire exactly once on kill()", 1, exitCount.get())
    }
}
