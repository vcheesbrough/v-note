package link.desync.vnote.ink

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

// What arrives on a socket, handed to the main thread in batches (#670).
//
// Each event used to be its own main-thread task, and applying one costs a
// durable write. That is nothing for one stroke's echo, but the server answers
// a backlog drawn offline with one echo per entry, all at once: hundreds of
// writes synced to storage back to back on the thread the pen is drawn on,
// just as the page comes online. Here a burst is applied together — the first
// event at once, and whatever arrives within [MIN_GAP_MS] of a batch in the
// next one — so the cost follows the number of batches, not of events, and the
// main thread is free between them.
//
// [offer] is called from the socket's reader thread; everything else runs on
// the thread [schedule] runs its callback on. Events are applied in the order
// they were offered.
internal class EventInbox<T>(
    private val clock: () -> Long,
    // Runs the callback on the applying thread, after the delay.
    private val schedule: (delayMs: Long, run: () -> Unit) -> Unit,
    private val apply: (List<T>) -> Unit,
) {
    private val queue = ConcurrentLinkedQueue<T>()
    private val scheduled = AtomicBoolean(false)

    // When the last batch was applied; null before the first.
    @Volatile
    private var appliedAt: Long? = null

    fun offer(event: T) {
        queue.add(event)
        if (!scheduled.compareAndSet(false, true)) return
        val sinceLast = appliedAt?.let { clock() - it }
        val delayMs = if (sinceLast == null) 0L else (MIN_GAP_MS - sinceLast).coerceIn(0, MIN_GAP_MS)
        schedule(delayMs) {
            // Cleared before the queue is read: an event offered from here on
            // schedules the next batch, and one offered earlier is in this one.
            scheduled.set(false)
            flush()
        }
    }

    // Applies everything waiting, now. For a caller on the applying thread
    // whose own work must come after the events that arrived before it.
    fun flush() {
        val batch = generateSequence(queue::poll).toList()
        if (batch.isEmpty()) return
        appliedAt = clock()
        apply(batch)
    }

    companion object {
        // Three frames: too short to see in another device's ink arriving,
        // long enough that a backlog's echoes land a few dozen at a time.
        const val MIN_GAP_MS = 50L
    }
}
