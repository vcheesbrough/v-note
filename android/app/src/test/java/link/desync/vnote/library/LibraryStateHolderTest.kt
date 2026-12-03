package link.desync.vnote.library

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import link.desync.vnote.api.ApiClient
import link.desync.vnote.api.LibraryEventListener
import link.desync.vnote.api.PageEventListener
import link.desync.vnote.api.PageSocket
import link.desync.vnote.ink.Paper
import link.desync.vnote.model.LibraryEvent
import link.desync.vnote.model.MeProfile
import link.desync.vnote.model.PageSummary
import link.desync.vnote.sync.Backoff
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The library holder's own decisions, beyond the list rules in
 * [LibraryPagesTest]: closing a deleted open page, refusing to reconnect a
 * stale or signed-out channel (#337 review), and fetching the snapshot only
 * once the channel is open (#635) without letting it roll back an event
 * (#347).
 */
class LibraryStateHolderTest {
    private val holder =
        LibraryStateHolder(
            apiClient = UnusedApiClient,
            local = LibraryLocal.None,
            reconnectScope = CoroutineScope(Job()),
            isSignedIn = { true },
            runOnUiThread = { block -> block() },
        )

    @Test
    fun deletingTheOpenPageClosesIt() {
        holder.applyLibraryEvent(LibraryEvent.PageCreated(page("a")))
        holder.openPage(page("a"))

        holder.applyLibraryEvent(LibraryEvent.PageDeleted("a"))

        assertNull(holder.selectedPage)
        assertTrue(holder.pages.isEmpty())
    }

    // #631: a page binned while it is open stays open — its ink is kept and the
    // page channel's notice offers Restore — while it moves to the bin.
    @Test
    fun binningTheOpenPageKeepsItOpenAndFilesItInTheBin() {
        holder.applyLibraryEvent(LibraryEvent.PageCreated(page("a")))
        holder.openPage(page("a"))

        val binned = page("a").copy(binnedAt = "2026-11-27T21:00:00Z")
        holder.applyLibraryEvent(LibraryEvent.PageBinned(binned))

        assertEquals("a", holder.selectedPage?.id)
        assertTrue(holder.pages.isEmpty())
        assertEquals(listOf(binned), holder.bin.pages)

        holder.applyLibraryEvent(LibraryEvent.PageRestored(page("a")))
        assertEquals(listOf("a"), holder.pages.map { it.id })
        assertTrue(holder.bin.pages.isEmpty())
    }

    // #669: an untitled open page is named by its age, so it follows the
    // server's last-updated time — another device's edit moves it.
    @Test
    fun anEditElsewhereMovesTheOpenPagesTime() {
        holder.applyLibraryEvent(LibraryEvent.PageCreated(page("a")))
        holder.applyLibraryEvent(LibraryEvent.PageCreated(page("b")))
        holder.openPage(page("a"))

        holder.applyLibraryEvent(LibraryEvent.PageUpdated("a", "2026-07-22T10:00:00Z"))
        assertEquals("2026-07-22T10:00:00Z", holder.selectedPage?.updatedAt)

        holder.applyLibraryEvent(LibraryEvent.PageUpdated("b", "2026-07-22T11:00:00Z"))
        assertEquals("another page's edit leaves it", "2026-07-22T10:00:00Z", holder.selectedPage?.updatedAt)
        assertEquals("a", holder.selectedPage?.id)
    }

    @Test
    fun deletingAnotherPageLeavesTheOpenPageOpen() {
        holder.applyLibraryEvent(LibraryEvent.PageCreated(page("a")))
        holder.applyLibraryEvent(LibraryEvent.PageCreated(page("b")))
        holder.openPage(page("a"))

        holder.applyLibraryEvent(LibraryEvent.PageDeleted("b"))

        assertEquals(page("a"), holder.selectedPage)
        assertEquals(listOf("a"), holder.pages.map { it.id })
    }

    @Test
    fun onlyTheNewestChannelMayReconnectAndOnlyWhileSignedIn() {
        assertTrue(channelMayReconnect(generation = 1, currentGeneration = 1, signedIn = true))
        assertFalse("a signed-out channel must not reconnect", channelMayReconnect(1, 1, signedIn = false))
        assertFalse("a superseded channel must not reconnect", channelMayReconnect(1, 2, signedIn = true))
    }

    @Test
    fun signingOutSupersedesEveryOpenChannel() {
        val before = holder.connectionGeneration

        holder.clear()

        assertEquals(before + 1, holder.connectionGeneration)
        assertFalse(channelMayReconnect(before, holder.connectionGeneration, signedIn = true))
    }

    /**
     * #635: the snapshot is read only once the channel is open. The server
     * subscribes a socket before it answers the upgrade (#631), so from
     * `onOpen` on every event is queued on it; fetching first left a window
     * in which an event published elsewhere was lost until the next refetch.
     */
    @Test
    fun theSnapshotIsFetchedOnlyOnceTheChannelHasOpened() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)

        holder.start()

        assertEquals("the channel opens first", 1, api.socketsOpened)
        assertEquals("no snapshot before the channel is open", 0, api.listPagesCalls)

        api.openChannel()
        assertEquals("the snapshot follows the open", 1, api.listPagesCalls)

        api.completeListPages(Result.success(listOf(page("new"), page("old"))))
        assertEquals(listOf("new", "old"), holder.pages.map { it.id })
    }

    /**
     * The #347 guarantee, kept: the snapshot assigns the whole list, so an
     * event that arrives while it is in flight must not be rolled back when
     * it lands. Here a page created elsewhere arrives mid-fetch, and the
     * snapshot (read before it) does not have it.
     */
    @Test
    fun anEventDuringTheSnapshotIsNotRolledBackByIt() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.openChannel()

        api.sendEvent(LibraryEvent.PageCreated(page("live", updatedAt = "2026-07-23T00:00:00Z")))
        api.completeListPages(Result.success(listOf(page("old"))))

        assertEquals(listOf("live", "old"), holder.pages.map { it.id })
    }

    /** A removal mid-fetch survives a snapshot that still lists the page. */
    @Test
    fun aPageBinnedDuringTheSnapshotStaysOutOfTheLibrary() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.openChannel()

        api.sendEvent(LibraryEvent.PageBinned(page("gone").copy(binnedAt = "2026-07-23T00:00:00Z")))
        api.completeListPages(Result.success(listOf(page("gone"), page("kept"))))

        assertEquals(listOf("kept"), holder.pages.map { it.id })
    }

    /**
     * Replaying an event the snapshot already reflects changes nothing: the
     * snapshot was read after the page was edited again, and the replayed
     * creation must not undo that edit.
     */
    @Test
    fun replayingAnEventTheSnapshotAlreadyHasIsHarmless() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.openChannel()

        api.sendEvent(LibraryEvent.PageCreated(page("a", updatedAt = "2026-07-23T00:00:00Z")))
        api.sendEvent(LibraryEvent.PageUpdated("a", "2026-07-24T00:00:00Z"))
        api.completeListPages(Result.success(listOf(page("a", updatedAt = "2026-07-24T00:00:00Z"), page("b"))))

        assertEquals(listOf("a", "b"), holder.pages.map { it.id })
        assertEquals("2026-07-24T00:00:00Z", holder.pages.first().updatedAt)
    }

    /** A failed snapshot leaves the live channel and its events in place. */
    @Test
    fun aFailedSnapshotKeepsTheChannelAndItsEvents() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.openChannel()

        api.sendEvent(LibraryEvent.PageCreated(page("live")))
        api.completeListPages(Result.failure(RuntimeException("offline")))

        assertEquals("offline", holder.error)
        assertEquals(listOf("live"), holder.pages.map { it.id })
        assertEquals("no reconnect: the channel is still live", 1, api.socketsOpened)
    }

    /**
     * A channel refused before it opens took no snapshot. The list still
     * loads — its REST call is also what refreshes an expired token, which
     * the upgrade cannot — and the realtime banner stays up, because the
     * library is not live.
     */
    @Test
    fun aChannelThatNeverOpensStillLoadsTheListAndKeepsTheBanner() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()

        api.failChannel("Realtime connection failed: HTTP 503")
        assertEquals(1, api.listPagesCalls)
        api.completeListPages(Result.success(listOf(page("a"))))

        assertEquals(listOf("a"), holder.pages.map { it.id })
        assertEquals("Realtime connection failed: HTTP 503", holder.error)
        assertEquals("then it reconnects", 2, api.socketsOpened)
    }

    /**
     * A channel that had opened already took its snapshot; its reconnect
     * goes straight to a new channel, whose own open fetches the next one.
     */
    @Test
    fun anOpenedChannelReconnectsWithoutASnapshotOfItsOwn() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.openChannel()
        api.completeListPages(Result.success(listOf(page("a"))))

        api.failChannel("Realtime disconnected")

        assertEquals("no snapshot between the close and the reconnect", 1, api.listPagesCalls)
        assertEquals(2, api.socketsOpened)
        assertEquals("Realtime disconnected", holder.error)

        api.openChannel()
        assertEquals("the new channel's open fetches", 2, api.listPagesCalls)
        api.completeListPages(Result.success(listOf(page("b"), page("a"))))
        assertEquals(listOf("b", "a"), holder.pages.map { it.id })
        assertNull("a live channel with a fresh list clears the banner", holder.error)
    }

    /**
     * #638: back from a page while the channel is down, the refetch loads the
     * list but leaves the banner. Clearing it would claim a live library, and
     * the next failed reconnect would only put it back: a flicker.
     */
    @Test
    fun backToTheLibraryWhileTheChannelIsDownKeepsTheBanner() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.openChannel()
        api.completeListPages(Result.success(listOf(page("a"))))
        api.failChannel("Realtime disconnected")
        assertEquals("reconnecting, not open yet", 2, api.socketsOpened)
        holder.openPage(page("a"))

        holder.closePage()
        assertEquals("closing the page refetches", 2, api.listPagesCalls)
        api.completeListPages(Result.success(listOf(page("b"), page("a"))))

        assertEquals(listOf("b", "a"), holder.pages.map { it.id })
        assertEquals("Realtime disconnected", holder.error)
    }

    /**
     * What counts is whether the channel is down when the refetch lands, not
     * when it started: here the channel fails while the list is on its way,
     * and the refetch lands during the reconnect's wait.
     */
    @Test
    fun aChannelThatFailsWhileTheRefetchIsInFlightKeepsTheBanner() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api, Backoff { LONG_WAIT_MILLIS })
        holder.start()
        api.openChannel()
        api.completeListPages(Result.success(listOf(page("a"))))
        holder.openPage(page("a"))

        holder.closePage()
        api.failChannel("Realtime disconnected")
        assertEquals("waiting out the backoff, no new channel yet", 1, api.socketsOpened)
        api.completeListPages(Result.success(listOf(page("b"), page("a"))))

        assertEquals(listOf("b", "a"), holder.pages.map { it.id })
        assertEquals("Realtime disconnected", holder.error)
    }

    /** The same refetch with the channel open does clear a stale banner. */
    @Test
    fun backToTheLibraryWithTheChannelOpenClearsTheBanner() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.openChannel()
        api.completeListPages(Result.failure(RuntimeException("offline")))
        assertEquals("offline", holder.error)
        holder.openPage(page("a"))

        holder.closePage()
        api.completeListPages(Result.success(listOf(page("a"))))

        assertEquals(listOf("a"), holder.pages.map { it.id })
        assertNull(holder.error)
    }

    /**
     * Once the channel that replaced a failed one opens, the library is live
     * again, and the refetch on the way back from a page clears the banner.
     */
    @Test
    fun backToTheLibraryAfterTheChannelReopensClearsTheBanner() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()
        api.failChannel("Realtime connection failed: HTTP 503")
        api.completeListPages(Result.success(listOf(page("a"))))
        api.openChannel()
        api.completeListPages(Result.failure(RuntimeException("offline")))
        assertEquals("offline", holder.error)

        holder.closePage()
        api.completeListPages(Result.success(listOf(page("a"))))

        assertNull(holder.error)
    }

    /**
     * A refused channel's snapshot that lands after sign-out is dropped, and
     * the channel it was taken for does not reconnect: no stray socket.
     */
    @Test
    fun aRefusedChannelWhoseSnapshotIsSupersededDoesNotReconnect() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()

        api.failChannel("Realtime connection failed: HTTP 503")
        holder.clear()
        api.completeListPages(Result.success(listOf(page("a"))))

        assertTrue("a superseded snapshot must not repopulate the library", holder.pages.isEmpty())
        assertEquals("a superseded channel must not reconnect", 1, api.socketsOpened)
    }

    /**
     * With no access token there is no channel to wait for, so the list is
     * loaded at once; nothing else would ever load it.
     */
    @Test
    fun withNoChannelTheListStillLoads() {
        val api = ChannelControlledApiClient(hasAccessToken = false)
        val holder = holderWith(api)

        holder.start()

        assertEquals(1, api.listPagesCalls)
        api.completeListPages(Result.success(listOf(page("a"))))
        assertEquals(listOf("a"), holder.pages.map { it.id })
    }

    /**
     * The sign-out guard holds across the fetch: a snapshot that lands after
     * sign-out neither repopulates the library, and nor does a late event
     * from the channel sign-out closed.
     */
    @Test
    fun signingOutWhileTheSnapshotIsInFlightNeitherRepopulatesNorApplies() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)

        holder.start()
        api.openChannel()
        holder.clear()
        api.completeListPages(Result.success(listOf(page("new"))))
        api.sendEvent(LibraryEvent.PageCreated(page("late")))

        assertTrue("a superseded snapshot must not repopulate the library", holder.pages.isEmpty())
        assertEquals("no reconnect after sign-out", 1, api.socketsOpened)
    }

    /**
     * #651: the channel never gives up. Driven through more failures than the
     * backoff has steps, it reconnects after every one, waiting 1 s doubling
     * to 30 s and then 30 s each time — not the flat 1 s it used to poll at.
     */
    @Test
    fun theChannelReconnectsAfterEveryFailureForeverAtThirtySeconds() {
        val api = ChannelControlledApiClient()
        val waits = mutableListOf<Long>()
        val holder =
            holderWith(
                api,
                Backoff { step ->
                    waits += Backoff.delayMs(step)
                    0
                },
            )
        holder.start()

        repeat(FAILURES) {
            api.failChannel("Realtime connection failed: HTTP 404")
            // A channel that never opened takes a snapshot before it waits.
            api.completeListPages(Result.failure(IllegalStateException("HTTP 404")))
        }

        assertEquals("a new channel after every failure", FAILURES + 1, api.socketsOpened)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L), waits.take(5))
        assertEquals("then every 30 s, with no last attempt", List(FAILURES - 5) { 30_000L }, waits.drop(5))
    }

    /** Any success starts the backoff over: the next outage is retried promptly. */
    @Test
    fun aChannelThatOpensStartsTheBackoffOver() {
        val api = ChannelControlledApiClient()
        val steps = mutableListOf<Int>()
        val holder =
            holderWith(
                api,
                Backoff { step ->
                    steps += step
                    0
                },
            )
        holder.start()
        repeat(3) {
            api.failChannel("down")
            api.completeListPages(Result.failure(IllegalStateException("down")))
        }

        api.openChannel()
        api.completeListPages(Result.success(emptyList()))
        api.failChannel("down again")

        assertEquals(listOf(0, 1, 2, 0), steps)
    }

    /**
     * #651: when the network returns, a channel waiting out its backoff
     * reconnects at once, and the backoff starts over.
     */
    @Test
    fun aReturningNetworkReconnectsNowAndStartsTheBackoffOver() {
        val api = ChannelControlledApiClient()
        val steps = mutableListOf<Int>()
        val holder =
            holderWith(
                api,
                Backoff { step ->
                    steps += step
                    // The third wait is one the test would never sit through.
                    if (steps.size < 3) 0 else LONG_WAIT_MILLIS
                },
            )
        holder.start()
        repeat(3) {
            api.failChannel("down")
            api.completeListPages(Result.failure(IllegalStateException("down")))
        }
        assertEquals("waiting out the third backoff step", 3, api.socketsOpened)

        holder.retryNow()

        assertEquals("reconnected without waiting", 4, api.socketsOpened)
        api.failChannel("still down")
        api.completeListPages(Result.failure(IllegalStateException("down")))
        assertEquals("the backoff started over", listOf(0, 1, 2, 0), steps)
    }

    /** A channel that is open, or connecting, is not torn down by a network callback. */
    @Test
    fun aReturningNetworkLeavesAChannelThatIsNotWaitingAlone() {
        val api = ChannelControlledApiClient()
        val holder = holderWith(api)
        holder.start()

        holder.retryNow()
        api.openChannel()
        holder.retryNow()

        assertEquals(1, api.socketsOpened)
    }

    // Unconfined runs each coroutine inline on this thread up to its first
    // suspension and resumes it inline on the thread that completes it, so the
    // tests above step the fetch by hand with no sleeps or idling. A zero
    // reconnect delay runs each reconnect inline too. Cancelled after each
    // test, so nothing still suspended carries into the next one.
    private val scopeJob = Job()

    @After
    fun cancelReconnects() {
        scopeJob.cancel()
    }

    private fun holderWith(
        api: ApiClient,
        backoff: Backoff = Backoff { 0 },
    ): LibraryStateHolder =
        LibraryStateHolder(
            apiClient = api,
            local = LibraryLocal.None,
            reconnectScope = CoroutineScope(Dispatchers.Unconfined + scopeJob),
            isSignedIn = { true },
            runOnUiThread = { block -> block() },
            reconnectBackoff = backoff,
        )

    private fun page(
        id: String,
        updatedAt: String = "2026-07-22T00:00:00Z",
    ): PageSummary = PageSummary(id = id, title = id, createdAt = "2026-07-22T00:00:00Z", updatedAt = updatedAt)

    // Holds each `listPages` open until the test releases it, and drives the
    // newest channel's listener by hand, so the order of channel, snapshot and
    // events is observable. Without an access token it opens no channel, as
    // the real client does.
    private class ChannelControlledApiClient(
        private val hasAccessToken: Boolean = true,
    ) : ApiClient by UnusedApiClient {
        private val pending = ArrayDeque<CompletableDeferred<Result<List<PageSummary>>>>()
        private var listener: LibraryEventListener? = null

        var socketsOpened = 0
            private set

        var listPagesCalls = 0
            private set

        fun openChannel() = checkNotNull(listener).onOpen()

        fun sendEvent(event: LibraryEvent) = checkNotNull(listener).onEvent(event)

        fun failChannel(message: String) = checkNotNull(listener).onError(message)

        fun completeListPages(result: Result<List<PageSummary>>) {
            pending.removeFirst().complete(result)
        }

        override suspend fun listPages(): Result<List<PageSummary>> {
            listPagesCalls += 1
            val reply = CompletableDeferred<Result<List<PageSummary>>>()
            pending.addLast(reply)
            return reply.await()
        }

        // A real socket is not needed: the holder only closes it.
        override fun openLibrarySocket(listener: LibraryEventListener): WebSocket? {
            if (!hasAccessToken) return null
            socketsOpened += 1
            this.listener = listener
            return ClosableSocket
        }
    }

    private object ClosableSocket : WebSocket {
        override fun request(): Request = error("unused")

        override fun queueSize(): Long = 0

        override fun send(text: String): Boolean = false

        override fun send(bytes: ByteString): Boolean = false

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean = true

        override fun cancel() = Unit
    }

    private companion object {
        // More than the backoff's five doublings, several times over.
        const val FAILURES = 20
        const val LONG_WAIT_MILLIS = 600_000L
    }

    // The baseline every fake narrows: a call nobody overrode is a test bug.
    private object UnusedApiClient : ApiClient {
        override val baseUrl: String get() = error("unused")

        override suspend fun checkHealth(): Result<Unit> = error("unused")

        override suspend fun fetchMe(accessToken: String?): Result<MeProfile> = error("unused")

        override suspend fun listPages(): Result<List<PageSummary>> = error("unused")

        override suspend fun createPage(
            title: String?,
            paper: Paper,
            id: String?,
        ): Result<PageSummary> = error("unused")

        override suspend fun deletePage(pageId: String): Result<Unit> = error("unused")

        override suspend fun listBin(): Result<List<PageSummary>> = error("unused")

        override suspend fun restorePage(pageId: String): Result<PageSummary> = error("unused")

        override suspend fun deletePagePermanently(pageId: String): Result<Unit> = error("unused")

        override suspend fun emptyBin(pageIds: List<String>): Result<List<String>> = error("unused")

        override suspend fun fetchThumbnail(url: String): Result<ByteArray> = error("unused")

        override fun openLibrarySocket(listener: LibraryEventListener): WebSocket? = error("unused")

        override fun openPageSocket(
            pageId: String,
            listener: PageEventListener,
        ): PageSocket? = error("unused")

        override fun shutdown() = error("unused")
    }
}
