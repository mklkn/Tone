package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ServerLogStoreTest {

    @Test
    fun append_flattensNewlinesAndTrimsToRingLimit() {
        val dir = createTempDir(prefix = "tone-log-test")
        try {
            val file = File(dir, "server.log")
            val store = ServerLogStore(file, maxLines = 3, trimAtLines = 5)
            store.append("line 1\nwith newline", timestamp = "12:00:01.000")
            store.append("line 2", timestamp = "12:00:02.000")
            store.append("line 3", timestamp = "12:00:03.000")
            store.append("line 4", timestamp = "12:00:04.000")
            assertEquals(4, file.readLines().size)
            assertTrue(file.readLines()[0].endsWith("line 1 with newline"))

            store.append("line 5", timestamp = "12:00:05.000")
            val trimmed = file.readLines()
            assertEquals(3, trimmed.size)
            assertEquals("12:00:03.000 line 3", trimmed[0])
            assertEquals("12:00:05.000 line 5", trimmed[2])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun append_ignoresBlankMessages() {
        val dir = createTempDir(prefix = "tone-log-blank")
        try {
            val file = File(dir, "server.log")
            val store = ServerLogStore(file)
            store.append("   \n\r  ", timestamp = "12:00:00.000")
            assertFalse(file.exists())
            assertEquals("", store.readTail())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun readTail_capsByLinesAndChars() {
        val dir = createTempDir(prefix = "tone-log-tail")
        try {
            val file = File(dir, "server.log")
            val store = ServerLogStore(file, maxLines = 20, trimAtLines = 30)
            for (i in 1..10) {
                store.append("entry-$i-payload", timestamp = "12:00:${"%02d".format(i)}.000")
            }
            val last3 = store.readTail(maxLines = 3, maxChars = 10_000).lines()
            assertEquals(3, last3.size)
            assertTrue(last3[0].endsWith("entry-8-payload"))
            assertTrue(last3[2].endsWith("entry-10-payload"))

            val capped = store.readTail(maxLines = 10, maxChars = 40)
            assertTrue(capped.length <= 40)
            assertTrue(capped.endsWith("entry-10-payload"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
