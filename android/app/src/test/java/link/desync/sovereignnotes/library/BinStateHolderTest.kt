package link.desync.sovereignnotes.library

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import link.desync.sovereignnotes.api.PageBinApi
import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.ThumbnailMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The bin fetch's race with the library channel (#637): an event applied while
 * `listBin()` is in flight survives a listing that predates it, as the
 * library's snapshot does (#635, #347).
 */
class BinStateHolderTest {
    private val api = HeldBinApi()
    private val errors = mutableListOf<String?>()
    private val holder =
        BinStateHolder(
            api = api,
            applyEvent = { error("unused") },
            reportError = { errors += it },
            dispatcher = Dispatchers.Unconfined,
        )

    @Test
    fun aPageBinnedDuringTheFetchIsStillListedWhenAnOlderListingLands() {
        holder.open()

        holder.apply(LibraryEvent.PageBinned(binned("new", "2026-12-02T00:00:00Z")))
        api.completeListBin(Result.success(listOf(binned("old", "2026-12-01T00:00:00Z"))))

        assertEquals(listOf("new", "old"), holder.pages.map { it.id })
        assertEquals(listOf<String?>(null), errors)
    }

    @Test
    fun aPageRestoredDuringTheFetchStaysOutOfTheBinWhenAnOlderListingLands() {
        holder.open()

        holder.apply(LibraryEvent.PageRestored(page("back")))
        api.completeListBin(
            Result.success(listOf(binned("back", "2026-12-02T00:00:00Z"), binned("kept", "2026-12-01T00:00:00Z"))),
        )

        assertEquals(listOf("kept"), holder.pages.map { it.id })
    }

    @Test
    fun aPageDeletedDuringTheFetchStaysOutOfTheBin() {
        holder.open()

        holder.apply(LibraryEvent.PageDeleted("gone"))
        api.completeListBin(Result.success(listOf(binned("gone", "2026-12-01T00:00:00Z"))))

        assertEquals(emptyList<String>(), holder.pages.map { it.id })
    }

    @Test
    fun aThumbnailUpdatedDuringTheFetchIsKept() {
        holder.open()

        val thumbnail = ThumbnailMetadata.Available(sourceSeq = 7, url = "/t/a")
        holder.apply(LibraryEvent.PageThumbnailUpdated("a", thumbnail))
        api.completeListBin(
            Result.success(listOf(binned("a", "2026-12-01T00:00:00Z").copy(thumbnail = ThumbnailMetadata.Generating(3)))),
        )

        assertEquals(thumbnail, holder.pages.single().thumbnail)
    }

    /** Replaying a binning the listing already has neither duplicates nor reorders it. */
    @Test
    fun replayingAnEventTheListingAlreadyHasIsHarmless() {
        holder.open()

        val a = binned("a", "2026-12-02T00:00:00Z")
        holder.apply(LibraryEvent.PageBinned(a))
        api.completeListBin(Result.success(listOf(a, binned("b", "2026-12-01T00:00:00Z"))))

        assertEquals(listOf("a", "b"), holder.pages.map { it.id })
    }

    /** Events replay in the order they arrived: restored, then binned again, is in the bin. */
    @Test
    fun recordedEventsReplayInOrder() {
        holder.open()

        holder.apply(LibraryEvent.PageRestored(page("a")))
        holder.apply(LibraryEvent.PageBinned(binned("a", "2026-12-02T00:00:00Z")))
        api.completeListBin(Result.success(listOf(binned("a", "2026-12-01T00:00:00Z"))))

        assertEquals(listOf("2026-12-02T00:00:00Z"), holder.pages.map { it.binnedAt })
    }

    /** Only events applied while the fetch is out are replayed onto it. */
    @Test
    fun eventsBeforeTheFetchAreNotReplayedOntoIt() {
        holder.apply(LibraryEvent.PageBinned(binned("restored-since", "2026-12-01T00:00:00Z")))
        holder.open()

        api.completeListBin(Result.success(emptyList()))

        assertEquals(emptyList<String>(), holder.pages.map { it.id })
    }

    /** Two fetches in flight each replay what arrived during their own flight. */
    @Test
    fun overlappingFetchesEachReplayTheirOwnEvents() {
        holder.open()
        holder.apply(LibraryEvent.PageBinned(binned("first", "2026-12-01T00:00:00Z")))
        holder.open()
        holder.apply(LibraryEvent.PageBinned(binned("second", "2026-12-02T00:00:00Z")))

        api.completeListBin(Result.success(emptyList()))
        assertEquals(listOf("second", "first"), holder.pages.map { it.id })

        api.completeListBin(Result.success(listOf(binned("first", "2026-12-01T00:00:00Z"))))
        assertEquals(listOf("second", "first"), holder.pages.map { it.id })
    }

    /** A failed fetch keeps the events already applied to the list, and stops recording. */
    @Test
    fun aFailedFetchKeepsTheEventsApplied() {
        holder.open()

        holder.apply(LibraryEvent.PageBinned(binned("live", "2026-12-02T00:00:00Z")))
        api.completeListBin(Result.failure(RuntimeException("offline")))

        assertEquals(listOf("live"), holder.pages.map { it.id })
        assertEquals(listOf<String?>("offline"), errors)
        assertEquals(0, holder.fetchesInFlight)
    }

    /** Once the fetch has landed it stops recording, and a later event applies straight to the listed pages. */
    @Test
    fun eventsAfterTheFetchLandsApplyDirectly() {
        holder.open()
        assertEquals(1, holder.fetchesInFlight)
        api.completeListBin(Result.success(listOf(binned("a", "2026-12-01T00:00:00Z"))))
        assertEquals(0, holder.fetchesInFlight)

        holder.apply(LibraryEvent.PageRestored(page("a")))

        assertEquals(emptyList<String>(), holder.pages.map { it.id })
        assertNull(errors.single())
    }

    private fun page(id: String): PageSummary =
        PageSummary(id = id, title = id, createdAt = "2026-11-30T00:00:00Z", updatedAt = "2026-11-30T00:00:00Z")

    private fun binned(
        id: String,
        binnedAt: String,
    ): PageSummary = page(id).copy(binnedAt = binnedAt)

    // Holds each `listBin` open until the test releases it, oldest first.
    private class HeldBinApi : PageBinApi {
        private val pending = ArrayDeque<CompletableDeferred<Result<List<PageSummary>>>>()

        fun completeListBin(result: Result<List<PageSummary>>) {
            pending.removeFirst().complete(result)
        }

        override suspend fun listBin(): Result<List<PageSummary>> {
            val reply = CompletableDeferred<Result<List<PageSummary>>>()
            pending.addLast(reply)
            return reply.await()
        }

        override suspend fun restorePage(pageId: String): Result<PageSummary> = error("unused")

        override suspend fun deletePagePermanently(pageId: String): Result<Unit> = error("unused")

        override suspend fun emptyBin(pageIds: List<String>): Result<List<String>> = error("unused")
    }
}
