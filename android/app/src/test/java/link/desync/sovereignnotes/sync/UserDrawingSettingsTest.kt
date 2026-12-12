package link.desync.sovereignnotes.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.HttpStatusException
import link.desync.sovereignnotes.api.ServerUnreachableException
import link.desync.sovereignnotes.api.SessionExpiredException
import link.desync.sovereignnotes.api.UnusedApiClient
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.DrawingSettingsUpdate
import link.desync.sovereignnotes.model.PEN_TOOL_ID
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.model.ToolPreset
import link.desync.sovereignnotes.store.DrawingSettingsCache
import link.desync.sovereignnotes.store.MapKeyValues
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The user's drawing settings on a device (#260), against a server in
 * miniature: they come from the server, a change made here applies at once
 * and reaches the server when it can, and nothing older ever replaces
 * something newer.
 */
class UserDrawingSettingsTest {
    private val server = SettingsServer()
    private val values = MapKeyValues()
    private val scopeJob = Job()

    // Unconfined runs each coroutine inline up to its first suspension, so a
    // call the server answers at once is over when the call that caused it
    // returns: no sleeps, no idling.
    private val scope = CoroutineScope(Dispatchers.Unconfined + scopeJob)
    private var reached = 0
    private val failures = mutableListOf<Throwable?>()
    private var refused = 0

    @After
    fun cancel() {
        scopeJob.cancel()
    }

    // ---- Where the settings come from ----------------------------------------

    @Test
    fun aNewUserHasTheDefaultsWithNothingToSetUp() {
        val settings = signedIn()

        assertEquals(StrokeStyle(), settings.current.pen)
        assertEquals(Paper.None, settings.current.newPagePaper)
        assertEquals(1, server.fetches)
        assertTrue("nothing was sent", server.received.isEmpty())
        assertEquals("the sync status hears the server answered", 1, reached)
    }

    @Test
    fun aNewDeviceTakesTheSettingsTheUserAlreadyHas() {
        server.settings = DrawingSettings(revision = 4, tools = listOf(ToolPreset(PEN_TOOL_ID, RED)), newPagePaper = Paper.RuledWide)

        val settings = signedIn()

        assertEquals(RED, settings.current.pen)
        assertEquals(Paper.RuledWide, settings.current.newPagePaper)
    }

    /** The device's copy is only a cache: with it gone — app data cleared, a reinstall — the server's settings come back. */
    @Test
    fun clearingTheDevicesCopyLosesNothing() {
        val before = signedIn()
        before.setPen(RED)
        before.setNewPagePaper(Paper.SquaredLarge)
        before.stop()
        values.map.clear()

        val after = signedIn()

        assertEquals(RED, after.current.pen)
        assertEquals(Paper.SquaredLarge, after.current.newPagePaper)
    }

    /**
     * A different identity signing in resets the install (`LocalStore.resetAll`
     * empties the table the settings are kept in): the next user starts from
     * nothing — not from the previous user's pen and paper, not owing their
     * change, and under an installation id of their own.
     */
    @Test
    fun aDifferentIdentityStartsFromNothing() {
        val settings = signedIn()
        settings.setPen(RED)
        server.down = ServerUnreachableException(IOException("no route"))
        settings.setNewPagePaper(Paper.SquaredLarge)
        val previousClient = cache().pending()!!.clientId
        val sentBefore = server.received.size

        settings.stop()
        values.map.clear()
        settings.start()

        assertEquals("before any answer from the server", DrawingSettings(), settings.current)
        assertNull("the previous user's change is not owed", cache().pending())

        // The next user's server holds their own settings.
        server.settings = DrawingSettings()
        server.down = null
        settings.refresh()
        assertEquals(DrawingSettings(), settings.current)
        assertEquals("nothing of the previous user's was sent", sentBefore, server.received.size)

        settings.setPen(BLUE)
        val update = server.received.last()
        assertTrue("a new installation id", update.clientId != previousClient)
        assertEquals(1L, update.clientSeq)
    }

    // ---- A change made here --------------------------------------------------

    @Test
    fun aChangeAppliesAtOnceWithoutWaitingForTheServer() {
        val settings = signedIn()
        val answer = server.holdNext()

        settings.setPen(RED)

        assertEquals("drawn with before the server has answered", RED, settings.current.pen)
        answer.complete(Unit)
        assertEquals(RED, settings.current.pen)
        assertEquals(RED, server.settings.pen)
        assertNull("answered for: nothing is owed", cache().pending())
    }

    @Test
    fun eachSettingIsSentOnItsOwn() {
        val settings = signedIn()

        settings.setNewPagePaper(Paper.SquaredSmall)

        val update = server.received.single()
        assertEquals(Paper.SquaredSmall, update.newPagePaper)
        assertTrue("the pen was not touched, so another device's pen is not undone", update.tools.isEmpty())
    }

    @Test
    fun aChangeMadeWhileAnotherIsOnItsWayFollowsIt() {
        val settings = signedIn()
        val answer = server.holdNext()
        settings.setPen(RED)

        settings.setPen(BLUE)
        assertEquals(BLUE, settings.current.pen)
        answer.complete(Unit)

        assertEquals(listOf(1L, 2L), server.received.map { it.clientSeq })
        assertEquals(BLUE, server.settings.pen)
        assertEquals("the first answer did not put the older pen back", BLUE, settings.current.pen)
    }

    // ---- Offline ---------------------------------------------------------------

    @Test
    fun aChangeMadeOfflineWorksHereAndReachesTheServerWhenItIsBack() {
        val settings = signedIn()
        server.down = ServerUnreachableException(IOException("no route"))

        settings.setPen(RED)
        settings.setNewPagePaper(Paper.RuledNarrow)

        assertEquals(RED, settings.current.pen)
        assertEquals(Paper.RuledNarrow, settings.current.newPagePaper)
        assertTrue("the failure is reported to the sync status", failures.isNotEmpty())
        assertEquals(StrokeStyle(), server.settings.pen)

        server.down = null
        settings.refresh()

        assertEquals(RED, server.settings.pen)
        assertEquals(Paper.RuledNarrow, server.settings.newPagePaper)
        assertEquals(RED, settings.current.pen)
        assertNull(cache().pending())
    }

    /** Offline changes outlive the process: they are on the device, and the next run sends them. */
    @Test
    fun aChangeMadeOfflineSurvivesARestart() {
        val before = signedIn()
        server.down = ServerUnreachableException(IOException("no route"))
        before.setPen(BLUE)
        before.stop()

        server.down = null
        val after = signedIn()

        assertEquals(BLUE, after.current.pen)
        assertEquals(BLUE, server.settings.pen)
    }

    @Test
    fun whatFailedIsTriedAgainWithoutAnyoneAsking() {
        val settings = signedIn(Backoff { RETRY_MILLIS })
        server.failNext(2, ServerUnreachableException(IOException("no route")))

        settings.setPen(RED)

        awaitUntil { server.settings.pen == RED }
        assertEquals("the same update each time", setOf(1L), server.received.map { it.clientSeq }.toSet())
    }

    /** No token is the one failure a retry cannot fix: it waits for the sign-in. */
    @Test
    fun withNoTokenTheChangeWaitsForASignIn() {
        val settings = signedIn(Backoff { RETRY_MILLIS })
        server.down = SessionExpiredException()

        settings.setPen(RED)
        Thread.sleep(SETTLE_MILLIS)

        assertEquals("asked once, not on a timer", 1, server.received.size)
        assertEquals(RED, settings.current.pen)

        server.down = null
        settings.refresh()
        assertEquals(RED, server.settings.pen)
    }

    // ---- Newest wins -----------------------------------------------------------

    @Test
    fun anotherDevicesChangeArrivesWithoutAnyoneAsking() {
        val settings = signedIn()
        val fetchesBefore = server.fetches

        settings.onServerSettings(DrawingSettings(revision = 1, tools = listOf(pen(BLUE)), newPagePaper = Paper.RuledWide))

        assertEquals(BLUE, settings.current.pen)
        assertEquals(Paper.RuledWide, settings.current.newPagePaper)
        assertEquals("pushed, not polled", fetchesBefore, server.fetches)
    }

    @Test
    fun anOlderSnapshotArrivingLateNeverPutsAnOlderValueBack() {
        val settings = signedIn()
        settings.onServerSettings(DrawingSettings(revision = 6, tools = listOf(ToolPreset(PEN_TOOL_ID, BLUE))))

        settings.onServerSettings(DrawingSettings(revision = 5, tools = listOf(ToolPreset(PEN_TOOL_ID, RED))))

        assertEquals(BLUE, settings.current.pen)
    }

    /** A read that was overtaken by an event is as old as it was when the server wrote it. */
    @Test
    fun aLateAnswerToAReadDoesNotRollBackAnEvent() {
        val settings = signedIn()
        val answer = server.holdNext()
        settings.refresh()

        // The server moves on while the read's answer is on its way.
        settings.onServerSettings(DrawingSettings(revision = 9, tools = listOf(ToolPreset(PEN_TOOL_ID, BLUE))))
        answer.complete(Unit)

        assertEquals(BLUE, settings.current.pen)
    }

    /** A retry of an update whose answer was lost is one the server has already applied: it changes nothing there. */
    @Test
    fun aRetriedUpdateIsAppliedOnce() {
        val settings = signedIn(Backoff { RETRY_MILLIS })
        server.loseNextAnswer = true

        settings.setPen(RED)
        awaitUntil { server.received.size == 2 && cache().pending() == null }

        assertEquals("applied once", 1L, server.settings.revision)
        assertEquals(RED, settings.current.pen)
    }

    // ---- Refused ---------------------------------------------------------------

    @Test
    fun aChangeTheServerRefusesIsDroppedAndTheDeviceShowsTheServersValue() {
        server.settings = DrawingSettings(revision = 2, tools = listOf(ToolPreset(PEN_TOOL_ID, BLUE)))
        val settings = signedIn()
        server.refuses = true

        settings.setPen(RED)

        assertEquals("back to what the server has", BLUE, settings.current.pen)
        assertNull("not sent again", cache().pending())
        assertEquals(1, server.received.size)
        assertEquals(1, refused)
        assertEquals(BLUE, server.settings.pen)
    }

    // ---- harness ---------------------------------------------------------------

    private fun cache() = DrawingSettingsCache(values)

    private fun pen(style: StrokeStyle) = ToolPreset(PEN_TOOL_ID, style)

    // Sync as the engine starts it for a signed-in user.
    private fun signedIn(backoff: Backoff = Backoff { LONG_WAIT_MILLIS }): UserDrawingSettings =
        UserDrawingSettings(
            api = server,
            cache = cache(),
            scope = scope,
            reports =
                SettingsReports(
                    reached = { reached += 1 },
                    failed = { synchronized(failures) { failures += it } },
                    refused = { refused += 1 },
                ),
            backoff = backoff,
        ).also {
            it.start()
            it.refresh()
        }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + AWAIT_NANOS
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out" }
            Thread.sleep(2)
        }
    }

    // The server's side of the contract (`crates/server/src/routes/settings.rs`):
    // an update is applied only when its counter is above the last applied for
    // its client, and the answer is the settings as they then stand.
    private class SettingsServer : ApiClient by UnusedApiClient {
        @Volatile var settings = DrawingSettings()

        @Volatile var down: Throwable? = null

        @Volatile var refuses = false

        // The next update is applied, but its answer never arrives.
        @Volatile var loseNextAnswer = false

        @Volatile var fetches = 0
        private val updates = mutableListOf<DrawingSettingsUpdate>()
        private val lastSeq = mutableMapOf<String, Long>()
        private var failing = 0
        private var failure: Throwable? = null
        private var held: CompletableDeferred<Unit>? = null

        val received: List<DrawingSettingsUpdate> get() = synchronized(updates) { updates.toList() }

        // The next call is not answered until the returned gate is completed.
        fun holdNext(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { held = it }

        fun failNext(
            calls: Int,
            with: Throwable,
        ) {
            failing = calls
            failure = with
        }

        override suspend fun fetchDrawingSettings(): Result<DrawingSettings> {
            fetches += 1
            // Read when the request arrives; the answer may be held up after.
            val answer = settings
            waitIfHeld()
            return down?.let { Result.failure(it) } ?: Result.success(answer)
        }

        override suspend fun updateDrawingSettings(update: DrawingSettingsUpdate): Result<DrawingSettings> {
            synchronized(updates) { updates += update }
            waitIfHeld()
            down?.let { return Result.failure(it) }
            if (failing > 0) {
                failing -= 1
                return Result.failure(checkNotNull(failure))
            }
            if (refuses) return Result.failure(HttpStatusException(UNPROCESSABLE, "API request failed: HTTP 422", null))
            if (update.clientSeq > (lastSeq[update.clientId] ?: 0)) {
                lastSeq[update.clientId] = update.clientSeq
                settings = settings.with(update).copy(revision = settings.revision + 1)
            }
            if (loseNextAnswer) {
                loseNextAnswer = false
                return Result.failure(ServerUnreachableException(IOException("timeout")))
            }
            return Result.success(settings)
        }

        private suspend fun waitIfHeld() {
            val gate = held ?: return
            held = null
            gate.await()
        }
    }

    private companion object {
        val RED = StrokeStyle(parameters = SolidRoundParameters(color = "#B91C1C", width = 8.0))
        val BLUE = StrokeStyle(parameters = SolidRoundParameters(color = "#1E3A8A", width = 2.5))
        const val LONG_WAIT_MILLIS = 600_000L

        // Long enough that the attempt that failed is over before the retry
        // fires on the timer's thread; on the device both are the main thread.
        const val RETRY_MILLIS = 20L
        const val SETTLE_MILLIS = 200L
        const val AWAIT_NANOS = 5_000_000_000L
        const val UNPROCESSABLE = 422
    }
}
