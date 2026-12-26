package jp.nuits.echomuse.service

import android.os.SystemClock
import jp.nuits.muse.protocol.EndCallResult

/** Retry only on the original pairing and VM. Nothing here holds a live connection. */
internal class PendingEndCalls(
    private val currentOwner: () -> String?,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
) {
    class Item(
        val ownerKey: String,
        val vmId: String,
        val callId: String,
        val bodyBytes: ByteArray,
        val createdAt: Long,
    ) {
        var attempts = 0
    }

    private val queue = ArrayDeque<Item>()
    // Expiration, rejection and retry exhaustion are not acknowledgements. In those
    // cases the user must explicitly enable listening again.
    @Volatile private var waitingFor: Item? = null
    val paused get() = waitingFor != null

    private fun prune(owner: String?, now: Long) {
        queue.removeIf { (owner != null && it.ownerKey != owner) || now - it.createdAt > 10 * 60_000L }
        if (owner != null && waitingFor?.ownerKey != owner) waitingFor = null
    }

    @Synchronized fun retainOwner(owner: String) {
        prune(currentOwner() ?: owner, elapsedMs())
    }

    @Synchronized fun clear() {
        queue.clear()
        waitingFor = null
    }

    @Synchronized fun resumeListening() {
        waitingFor = null
    }

    @Synchronized fun enqueue(owner: String, vmId: String, callId: String, body: ByteArray): Boolean {
        if (owner.isEmpty() || vmId.isBlank()) return false
        val now = elapsedMs()
        val live = currentOwner() ?: owner
        prune(live, now)
        if (live != owner) return false
        queue.removeIf { it.vmId == vmId && it.callId == callId }
        if (queue.size >= 4) queue.removeFirst()
        val item = Item(owner, vmId, callId, body, now)
        queue.addLast(item)
        waitingFor = item
        return true
    }

    @Synchronized fun snapshot(owner: String, vmId: String): List<Item> {
        prune(currentOwner(), elapsedMs())
        return queue.filter { it.ownerKey == owner && it.vmId == vmId }
    }

    @Synchronized fun hasPending(owner: String) = queue.any { it.ownerKey == owner }

    /** Only the exact entry that paused listening can resume it, even after a replacement. */
    @Synchronized fun complete(item: Item, result: EndCallResult): Boolean {
        prune(currentOwner(), elapsedMs())
        if (result != EndCallResult.UNCONFIRMED || ++item.attempts >= 3) queue.remove(item)
        if (result != EndCallResult.ACKNOWLEDGED || waitingFor !== item) return false
        waitingFor = null
        return true
    }
}
