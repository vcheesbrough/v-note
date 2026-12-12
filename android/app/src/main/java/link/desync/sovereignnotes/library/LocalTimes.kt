package link.desync.sovereignnotes.library

import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.PageSummary

// The pages whose last-updated time in the library is this device's own,
// from an edit made here (#657), until the server says otherwise. The
// server's next time for one of them is taken as it is, earlier or not, so a
// device clock running ahead cannot keep the server's time out: the ordinary
// rule ([applying]) takes only a newer time, and would drop it. Not
// thread-safe: the library holder uses it on the UI thread.
internal class LocalTimes {
    private val ids = mutableSetOf<String>()

    // The device's copy ([stored]) replaces the list as [shown]: each page
    // whose time moved is marked as holding this device's time.
    fun shown(
        shown: List<PageSummary>,
        stored: List<PageSummary>,
    ): List<PageSummary> {
        val before = shown.associateBy { it.id }
        stored.forEach { page ->
            if (before[page.id]?.let { it.updatedAt != page.updatedAt } == true) ids += page.id
        }
        return stored
    }

    // One library-channel event on [pages]: the server's time for a marked
    // page wins, and the mark goes; everything else follows the list rules.
    fun applying(
        pages: List<PageSummary>,
        event: LibraryEvent,
    ): List<PageSummary> =
        if (event is LibraryEvent.PageUpdated && ids.remove(event.pageId)) {
            pages.withServerTime(event)
        } else {
            pages.applying(event)
        }

    // A snapshot's rows carry the server's times.
    fun listedByServer(pages: List<PageSummary>) {
        ids.removeAll(pages.map { it.id }.toSet())
    }

    fun clear() = ids.clear()
}
