package link.desync.sovereignnotes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.MeProfile
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.store.ConfirmedBatch
import link.desync.sovereignnotes.store.Edit
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.sync.SyncStatus
import link.desync.sovereignnotes.sync.resetInstallFor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #659 in the device's own copy: which pages' tiles are marked "edited,
 * pending" — those with an edit made here the server has not acknowledged —
 * and what happens to the stored thumbnail images when the process restarts
 * and when the install starts over for another identity.
 * The shared store is emptied before every test by [FreshLocalStore].
 */
@RunWith(AndroidJUnit4::class)
class ThumbnailStateInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = LocalStore.shared(context)
    private val status = SyncStatus(store)

    @Test
    fun aPageIsPendingFromItsEditUntilTheServerAcknowledgesIt() {
        assertEquals(emptySet<String>(), pendingPages())

        store.outbox.enqueue(PAGE, Edit.Batch("batch_1", listOf(stroke("s1"))))
        assertEquals("an edit not sent yet", setOf(PAGE), pendingPages())

        store.outbox.markSent("batch_1")
        assertEquals("sent is not acknowledged: the answer may never have come", setOf(PAGE), pendingPages())

        store.ink.confirmBatch(PAGE, ConfirmedBatch(seq = 7, clientBatchId = "batch_1", strokes = listOf(stroke("s1"))))
        assertEquals("the server has it: its render is on the way", emptySet<String>(), pendingPages())
    }

    @Test
    fun everyKindOfEditMakesItsPagePendingAndOnlyItsPage() {
        store.outbox.enqueue("page_erased", Edit.Erase("erase_1", listOf("s0")))
        store.outbox.enqueue("page_papered", Edit.SetPaper("paper_1", Paper.RuledWide))

        assertEquals(setOf("page_erased", "page_papered"), pendingPages())
    }

    /** A page made here and not drawn on has no ink for an image to be behind. */
    @Test
    fun aPageOnlyCreatedHereIsNotPending() {
        store.outbox.createPage(page("page_made_here"))

        assertEquals(emptySet<String>(), pendingPages())
    }

    @Test
    fun aStoredImageIsThereForTheNextProcess() {
        store.thumbnails.write(PAGE, 3, IMAGE)

        val restarted = LocalStore(context, "sovereign-notes-local.db")

        assertArrayEquals(IMAGE, restarted.thumbnails.read(PAGE, 3))
    }

    /** One identity per install (#159): another identity never sees these pages' images. */
    @Test
    fun startingOverForADifferentIdentityRemovesEveryStoredImage() {
        store.identity.save(ME)
        store.thumbnails.write(PAGE, 3, IMAGE)

        resetInstallFor(store, OTHER)

        assertNull(store.thumbnails.readAny(PAGE))
    }

    private fun pendingPages(): Set<String> {
        var pending = emptySet<String>()
        // Compose state: written and read on the main thread, as in the app.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            status.refresh()
            pending = status.pendingPages
        }
        return pending
    }

    private fun stroke(id: String) = Stroke(points = listOf(StrokePoint(1.0, 2.0, 0), StrokePoint(3.0, 4.0, 16)), id = id)

    private fun page(id: String) = PageSummary(id = id, title = "", createdAt = "2026-11-28T00:00:00Z", updatedAt = "2026-11-28T00:00:00Z")

    private companion object {
        const val PAGE = "page_1"
        val IMAGE = byteArrayOf(1, 2, 3, 4)
        val ME = MeProfile(sub = "user-me", email = "me@example.com")
        val OTHER = MeProfile(sub = "user-other", email = "other@example.com")
    }
}
