package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PendingStartsTest {
    private data class Output(val id: Int)

    @Test
    fun onlyTheArmedOutputCanStartOnce() {
        val pending = PendingStarts<String>()
        val server = Output(1)
        val other = Output(1) // equal value, different object identity
        pending.arm(server, "outgoing")
        assertNull(pending.take(other))
        assertEquals("outgoing", pending.take(server))
        assertNull(pending.take(server))
    }

    @Test
    fun cancelAndReuseCannotConsumeAnEarlierCall() {
        val pending = PendingStarts<String>()
        val server = Output(1)
        val other = Output(2)
        pending.arm(server, "first")
        pending.arm(other, "other")
        pending.take(server)
        assertNull(pending.take(server))
        pending.arm(server, "retry")
        assertEquals("retry", pending.take(server))
        assertEquals("other", pending.take(other))
    }
}
