package link.desync.sovereignnotes.library

import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.PageSummary
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #657 review: the server's time wins over one from an edit made here, even
 * when the device's clock ran ahead of it, and only until the server has
 * said what the time is.
 */
class LocalTimesTest {
    private val times = LocalTimes()
    private val inList = listOf(page("edited", SERVER), page("other", SERVER))

    // The device's copy after an edit to "edited", at a clock running ahead.
    private val stored = listOf(page("edited", DEVICE), page("other", SERVER))

    @Test
    fun theDevicesCopyIsShownAsItIs() {
        assertEquals(stored, times.shown(inList, stored))
    }

    @Test
    fun theServersTimeWinsOverTheDevicesEvenWhenEarlier() {
        var pages = times.shown(inList, stored)

        pages = times.applying(pages, LibraryEvent.PageUpdated("edited", SERVER_LATER))

        assertEquals(SERVER_LATER, pages.timeOf("edited"))
    }

    @Test
    fun afterTheServersTimeAStaleOneIsDroppedAgain() {
        var pages = times.shown(inList, stored)
        pages = times.applying(pages, LibraryEvent.PageUpdated("edited", SERVER_LATER))

        pages = times.applying(pages, LibraryEvent.PageUpdated("edited", SERVER))

        assertEquals(SERVER_LATER, pages.timeOf("edited"))
    }

    @Test
    fun aPageWhoseTimeDidNotMoveKeepsTheOrdinaryRule() {
        var pages = times.shown(inList, stored)

        pages = times.applying(pages, LibraryEvent.PageUpdated("other", EARLIER))

        assertEquals(SERVER, pages.timeOf("other"))
    }

    @Test
    fun aSnapshotEndsTheDevicesClaim() {
        times.shown(inList, stored)
        val snapshot = listOf(page("edited", SERVER_LATER), page("other", SERVER))
        times.listedByServer(snapshot)

        val pages = times.applying(snapshot, LibraryEvent.PageUpdated("edited", SERVER))

        assertEquals("an older event no longer moves it back", SERVER_LATER, pages.timeOf("edited"))
    }

    @Test
    fun signingOutForgetsEveryClaim() {
        times.shown(inList, stored)
        times.clear()

        val pages = times.applying(stored, LibraryEvent.PageUpdated("edited", SERVER_LATER))

        assertEquals(DEVICE, pages.timeOf("edited"))
    }

    private fun List<PageSummary>.timeOf(id: String): String = single { it.id == id }.updatedAt

    private fun page(
        id: String,
        updatedAt: String,
    ) = PageSummary(id = id, title = id, createdAt = SERVER, updatedAt = updatedAt)

    private companion object {
        const val EARLIER = "2026-07-22T09:00:00Z"
        const val SERVER = "2026-07-22T10:00:00Z"
        const val SERVER_LATER = "2026-07-22T11:59:58Z"
        const val DEVICE = "2026-07-22T12:00:00Z"
    }
}
