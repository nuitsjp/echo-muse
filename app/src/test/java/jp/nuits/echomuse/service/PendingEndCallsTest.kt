package jp.nuits.echomuse.service

import jp.nuits.muse.protocol.EndCallResult
import org.junit.Assert.*
import org.junit.Test

class PendingEndCallsTest {
    private var now = 0L
    private var owner = "a"
    private val queue = PendingEndCalls({ owner }, { now })

    private fun add(id: String, vm: String = "vm"): PendingEndCalls.Item {
        assertTrue(queue.enqueue(owner, vm, id, id.encodeToByteArray()))
        return queue.snapshot(owner, vm).last()
    }

    @Test fun lateAcknowledgementCannotClearANewerPause() {
        val old = add("call")
        val current = add("call")
        assertFalse(queue.complete(old, EndCallResult.ACKNOWLEDGED))
        assertTrue(queue.paused)
        assertSame(current, queue.snapshot(owner, "vm").single())
        assertTrue(queue.complete(current, EndCallResult.ACKNOWLEDGED))
        assertFalse(queue.paused)
        assertFalse(queue.hasPending(owner))
    }

    @Test fun failedRetriesNeverResumeListening() {
        val item = add("call")
        repeat(3) { attempt ->
            assertFalse(queue.complete(item, EndCallResult.UNCONFIRMED))
            assertEquals(attempt < 2, queue.hasPending(owner))
        }
        assertTrue(queue.paused)
        assertFalse(queue.complete(add("bad"), EndCallResult.REJECTED))
        assertFalse(queue.hasPending(owner))
        assertTrue(queue.paused)
        queue.resumeListening()
        assertFalse(queue.paused)
    }

    @Test fun queueIsBoundedAndExpiresWithoutAssumingSuccess() {
        repeat(5) { add(it.toString()) }
        assertEquals(listOf("1", "2", "3", "4"), queue.snapshot(owner, "vm").map { it.callId })
        now = 600_001L
        assertTrue(queue.snapshot(owner, "vm").isEmpty())
        assertTrue(queue.paused)
    }

    @Test fun eachVmKeepsItsOwnEntryAndOwnerChangesDiscardBoth() {
        val previous = add("call")
        add("call", "other")
        assertSame(previous, queue.snapshot(owner, "vm").single())
        owner = "b"
        queue.retainOwner(owner)
        assertFalse(queue.enqueue("a", "vm", "stale", byteArrayOf()))
        assertFalse(queue.hasPending("a"))
        assertFalse(queue.paused)
    }
}
