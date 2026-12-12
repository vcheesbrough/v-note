package link.desync.sovereignnotes.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import link.desync.sovereignnotes.api.PageBinApi
import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.telemetry.Telemetry

// The recycle bin's state (#631): its pages, most recently binned first, and
// whether the bin screen is showing. Owned by [LibraryStateHolder], whose
// library channel keeps the list live; the list itself is fetched each time the
// bin opens. Each action applies what its channel event would, through
// [applyEvent] — so the library and the bin follow at once, and the event, when
// it arrives, changes nothing further. Failures go to the library's banner.
// [dispatcher] is the UI thread's; tests pass one that runs inline.
internal class BinStateHolder(
    private val api: PageBinApi,
    private val applyEvent: (LibraryEvent) -> Unit,
    private val reportError: (String?) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    var pages by mutableStateOf<List<PageSummary>>(emptyList())
        private set

    // One per bin fetch in flight: the events applied while it is out,
    // replayed on top of the list it brings back (see [open]). Only touched on
    // the UI thread.
    private val fetchRecorders = mutableListOf<EventRecorder>()

    // Readable so tests can see each fetch drop its recorder once it lands,
    // rather than leaving one that grows with every later event.
    internal val fetchesInFlight: Int get() = fetchRecorders.size

    var showing by mutableStateOf(false)
        private set

    // The assignment below replaces the whole list, so an event applied while
    // the fetch is in flight — a page binned, restored or deleted elsewhere, a
    // thumbnail update — would be rolled back when it lands (#637, the bin's
    // #347). The fetch therefore records the events applied meanwhile and
    // replays them, in order, on top of what it brought back, as the library's
    // snapshot does (#635). Replaying one the fetch already reflects is
    // harmless: [binApplying]'s reducers are upserts, removals and newer-only
    // thumbnail updates.
    fun open() {
        showing = true
        Telemetry.startScreen(BIN_SCREEN)
        CoroutineScope(dispatcher).launch {
            val recorder = EventRecorder()
            fetchRecorders += recorder
            val fetched =
                try {
                    api.listBin()
                } finally {
                    fetchRecorders -= recorder
                }
            fetched.fold(
                onSuccess = { loaded ->
                    pages = recorder.events.fold(loaded) { list, event -> list.binApplying(event) }
                    reportError(null)
                },
                onFailure = { failure -> reportError(failure.message ?: "Loading the bin failed") },
            )
        }
    }

    fun close() {
        showing = false
        Telemetry.startScreen(LIBRARY_SCREEN)
    }

    fun restore(page: PageSummary) {
        CoroutineScope(dispatcher).launch {
            api.restorePage(page.id).fold(
                onSuccess = { restored -> applyEvent(LibraryEvent.PageRestored(restored)) },
                onFailure = { failure -> reportError(failure.message ?: "Restoring the page failed") },
            )
        }
    }

    fun deletePermanently(page: PageSummary) {
        CoroutineScope(dispatcher).launch {
            api.deletePagePermanently(page.id).fold(
                onSuccess = { applyEvent(LibraryEvent.PageDeleted(page.id)) },
                onFailure = { failure -> reportError(failure.message ?: "Deleting the page failed") },
            )
        }
    }

    // [confirmed] is exactly what the confirmation counted: a page binned
    // elsewhere since is not named, so it is not destroyed unseen.
    fun empty(confirmed: List<PageSummary>) {
        CoroutineScope(dispatcher).launch {
            api.emptyBin(confirmed.map { it.id }).fold(
                // Only what the server says it deleted: a confirmed page that
                // was restored meanwhile survived, and must stay listed.
                onSuccess = { deleted -> deleted.forEach { applyEvent(LibraryEvent.PageDeleted(it)) } },
                onFailure = { failure -> reportError(failure.message ?: "Emptying the bin failed") },
            )
        }
    }

    // One library-channel event: the bin follows it (see [binApplying]).
    fun apply(event: LibraryEvent) {
        fetchRecorders.forEach { it.events += event }
        pages = pages.binApplying(event)
    }

    // Sign-out.
    fun clear() {
        pages = emptyList()
        showing = false
    }

    // Identity, not contents: two fetches in flight with nothing recorded yet
    // must not be mistaken for each other when one of them finishes.
    private class EventRecorder {
        val events = mutableListOf<LibraryEvent>()
    }
}

private const val BIN_SCREEN = "screen.bin"
