package link.desync.sovereignnotes.ink

import org.junit.Assert.assertEquals
import org.junit.Test

// How a socket's events are batched for the main thread (#670). That a page
// session applies a batch in one write is covered against a real socket in
// PageInkInstrumentedTest.
class EventInboxTest {
    private var now = 1_000L
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
    private val applied = mutableListOf<List<String>>()
    private val inbox =
        EventInbox<String>(
            clock = { now },
            schedule = { delayMs, run -> scheduled += delayMs to run },
            apply = { applied += it },
        )

    // Runs what is scheduled, as the main thread would once each delay passed.
    private fun runScheduled() {
        while (scheduled.isNotEmpty()) {
            val (delayMs, run) = scheduled.removeAt(0)
            now += delayMs
            run()
        }
    }

    @Test
    fun theFirstEventIsAppliedWithoutWaiting() {
        inbox.offer("welcome")

        assertEquals(listOf(0L), scheduled.map { it.first })
        runScheduled()
        assertEquals(listOf(listOf("welcome")), applied)
    }

    /** The backlog's echoes: however many arrive together, one batch. */
    @Test
    fun aBurstIsAppliedAsOneBatchInTheOrderItArrived() {
        inbox.offer("welcome")
        runScheduled()
        val echoes = List(300) { "echo-$it" }

        echoes.forEach(inbox::offer)

        assertEquals("one task for the whole burst", 1, scheduled.size)
        runScheduled()
        assertEquals(listOf(listOf("welcome"), echoes), applied)
    }

    @Test
    fun aBatchWaitsOutTheGapSinceTheLastOne() {
        inbox.offer("first")
        runScheduled()
        now += 20

        inbox.offer("second")

        assertEquals(listOf(EventInbox.MIN_GAP_MS - 20), scheduled.map { it.first })
    }

    @Test
    fun eventsFurtherApartThanTheGapAreEachAppliedAtOnce() {
        inbox.offer("first")
        runScheduled()
        now += EventInbox.MIN_GAP_MS + 1

        inbox.offer("second")

        assertEquals(listOf(0L), scheduled.map { it.first })
        runScheduled()
        assertEquals(listOf(listOf("first"), listOf("second")), applied)
    }

    /** An event that arrives while a batch is being applied is not lost. */
    @Test
    fun anEventOfferedWhileABatchIsAppliedGoesInTheNext() {
        var reentered = false
        val reentrant = mutableListOf<List<String>>()
        lateinit var inbox: EventInbox<String>
        inbox =
            EventInbox(
                clock = { now },
                schedule = { delayMs, run -> scheduled += delayMs to run },
                apply = { batch ->
                    reentrant += batch
                    if (!reentered) {
                        reentered = true
                        inbox.offer("during")
                    }
                },
            )
        inbox.offer("before")

        runScheduled()

        assertEquals(listOf(listOf("before"), listOf("during")), reentrant)
    }

    /**
     * The gap is idle time: it runs from the end of a batch. A batch that
     * takes longer than the gap to apply — a long backlog on a slow device —
     * is not followed at once by the events that arrived while it ran.
     */
    @Test
    fun theGapRunsFromTheEndOfABatchHoweverLongItTook() {
        val started = mutableListOf<Long>()
        val finished = mutableListOf<Long>()
        lateinit var inbox: EventInbox<String>
        inbox =
            EventInbox(
                clock = { now },
                schedule = { delayMs, run -> scheduled += delayMs to run },
                apply = { batch ->
                    started += now
                    if (batch == listOf("backlog")) {
                        now += 4 * EventInbox.MIN_GAP_MS
                        // Arrives while the batch is still being applied.
                        inbox.offer("during")
                    }
                    finished += now
                },
            )
        inbox.offer("backlog")

        runScheduled()

        assertEquals("both applied", 2, started.size)
        assertEquals("the next batch starts a full gap after the long one ended", finished[0] + EventInbox.MIN_GAP_MS, started[1])
    }

    /** A close flushes: what arrived before it is applied before it is handled. */
    @Test
    fun flushAppliesWhatIsWaitingNowAndLeavesNothingForTheScheduledRun() {
        inbox.offer("first")
        runScheduled()
        inbox.offer("error")
        inbox.offer("echo")

        inbox.flush()

        assertEquals(listOf(listOf("first"), listOf("error", "echo")), applied)
        runScheduled()
        assertEquals("nothing applied twice, and no empty batch", 2, applied.size)
        inbox.flush()
        assertEquals(2, applied.size)
    }

    @Test
    fun anEventAfterAFlushIsStillApplied() {
        inbox.offer("first")
        inbox.flush()
        runScheduled()

        inbox.offer("second")
        runScheduled()

        assertEquals(listOf(listOf("first"), listOf("second")), applied)
    }
}
