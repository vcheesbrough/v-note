package link.desync.sovereignnotes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.library.LibraryLocal
import link.desync.sovereignnotes.library.LibraryStateHolder
import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.store.Edit
import link.desync.sovereignnotes.store.LocalStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #657 review: closing a page puts the device's own last-updated time for it
 * into the library — and marks it as the device's, so the server's next
 * `page-updated` for that page wins even when it is earlier than the device's
 * clock. The library holder over the real store; the refetch that closing
 * starts never answers, so only the reload and the event decide the time.
 */
@RunWith(AndroidJUnit4::class)
class LibraryLocalTimesInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = LocalStore.shared(context)
    private val tokenStore = TokenStore(context)

    // Main-dispatched, as the activity's lifecycle scope is: the holder's
    // state, and the refetch closing the page starts, are UI-thread only.
    private val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)

    // Only the refetch on close is ever asked for, and it never answers.
    private val apiClient: ApiClient =
        object : ApiClient by OkHttpApiClient(UNUSED_URL, tokenStore, AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore)) {
            override suspend fun listPages(): Result<List<PageSummary>> = awaitCancellation()
        }

    @After
    fun tearDown() {
        scope.cancel()
        apiClient.shutdown()
    }

    @Test
    fun theServersEarlierTimeWinsOverAnEditMadeHereOnceThePageCloses() {
        val holder =
            LibraryStateHolder(
                apiClient = apiClient,
                local = LibraryLocal(store = store, status = null, serverHost = "127.0.0.1"),
                reconnectScope = scope,
                isSignedIn = { true },
                runOnUiThread = { block -> block() },
            )
        val page = PageSummary(id = PAGE_ID, title = "", createdAt = SERVER_TIME, updatedAt = SERVER_TIME)
        onMain {
            holder.applyLibraryEvent(LibraryEvent.PageCreated(page))
            holder.openPage(page)
        }

        store.outbox.enqueue(PAGE_ID, Edit.Batch("batch_1", listOf(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))))))
        onMain { holder.closePage() }

        val deviceTime = holder.pages.single().updatedAt
        assertTrue("closing shows the edit's time", deviceTime > SERVER_LATER)

        // The server's stamp for the edit, earlier than this device's clock.
        onMain { holder.applyLibraryEvent(LibraryEvent.PageUpdated(PAGE_ID, SERVER_LATER)) }

        assertEquals("the server's time wins", SERVER_LATER, holder.pages.single().updatedAt)
        val stored = store.library.pages().single()
        assertEquals("in the device's copy too", SERVER_LATER, stored.updatedAt)
    }

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private companion object {
        const val PAGE_ID = "page_local_times"
        const val UNUSED_URL = "http://127.0.0.1:9"
        const val SERVER_TIME = "2026-01-01T00:00:00Z"

        // Later than the page's server time, earlier than any test run.
        const val SERVER_LATER = "2026-01-01T00:00:05Z"
    }
}
