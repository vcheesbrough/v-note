package link.desync.sovereignnotes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.LibraryEventListener
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.library.LibraryLocal
import link.desync.sovereignnotes.library.LibraryStateHolder
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.sync.Backoff
import link.desync.sovereignnotes.sync.ErrorClass
import link.desync.sovereignnotes.sync.SyncIndicator
import link.desync.sovereignnotes.sync.SyncStatus
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #638: the library as the app builds it, with a sync status. Coming back
 * from a page while the library channel is down refetches the list, and that
 * list loads, but the status keeps the channel's problem: clearing it would
 * show Synced for a library that is not live, until the next failed
 * reconnect put it back a moment later. Once a channel is open the same
 * refetch clears a stale problem as before.
 */
@RunWith(AndroidJUnit4::class)
class LibraryRealtimeBannerInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = LocalStore.inMemory(context)
    private val tokenStore = TokenStore(context)

    // Main-dispatched, as the activity's lifecycle scope is.
    private val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
    private lateinit var status: SyncStatus

    // The newest channel's listener, driven by hand; every list answers at once.
    private var listener: LibraryEventListener? = null
    private var listed = listOf(page("a"))

    private val apiClient: ApiClient =
        object : ApiClient by OkHttpApiClient(UNUSED_URL, tokenStore, AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore)) {
            override suspend fun listPages(): Result<List<PageSummary>> = Result.success(listed)

            override fun openLibrarySocket(listener: LibraryEventListener): WebSocket {
                this@LibraryRealtimeBannerInstrumentedTest.listener = listener
                return ClosableSocket
            }
        }

    @After
    fun tearDown() {
        scope.cancel()
        apiClient.shutdown()
    }

    @Test
    fun backToTheLibraryWhileTheChannelIsDownKeepsTheStatusProblem() {
        val holder = startedHolder()
        onMain { checkNotNull(listener).onOpen() }
        onMain { checkNotNull(listener).onError("Realtime disconnected") }
        assertNotNull("the channel's failure is reported", status.problem)

        listed = listOf(page("b"), page("a"))
        onMain {
            holder.openPage(page("a"))
            holder.closePage()
        }

        assertEquals("the list still loads", listOf("b", "a"), holder.pages.map { it.id })
        assertNotNull("the channel is still down", status.problem)
        assertEquals(SyncIndicator.Offline, status.indicator)
    }

    /**
     * A channel refused before it ever opens (#635) takes a list of its own
     * before it waits to reconnect. That list loads, but the problem stays:
     * clearing it flickered Offline and Synced on every reconnect.
     */
    @Test
    fun aChannelThatNeverOpensKeepsTheStatusProblemAfterItsFallbackList() {
        val holder = startedHolder()

        onMain { checkNotNull(listener).onError("Realtime connection failed: HTTP 503") }

        assertEquals("the fallback list loads", listOf("a"), holder.pages.map { it.id })
        assertNotNull("the channel never opened", status.problem)
        assertEquals(SyncIndicator.Offline, status.indicator)
    }

    @Test
    fun backToTheLibraryWithTheChannelOpenClearsAStaleProblem() {
        val holder = startedHolder()
        onMain { checkNotNull(listener).onOpen() }
        onMain { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }

        onMain {
            holder.openPage(page("a"))
            holder.closePage()
        }

        assertNull(status.problem)
        assertEquals(SyncIndicator.Synced, status.indicator)
    }

    @Test
    fun aChannelThatOpensAgainClearsTheProblemAndSoDoesTheNextRefetch() {
        val holder = startedHolder()
        onMain { checkNotNull(listener).onOpen() }
        onMain { checkNotNull(listener).onError("Realtime disconnected") }

        // The network is back: the waiting reconnect goes now, and opens.
        onMain { holder.retryNow() }
        onMain { checkNotNull(listener).onOpen() }
        assertNull("a live channel clears it", status.problem)

        onMain { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }
        onMain {
            holder.openPage(page("a"))
            holder.closePage()
        }
        assertNull("the channel is open again", status.problem)
    }

    private fun startedHolder(): LibraryStateHolder {
        lateinit var holder: LibraryStateHolder
        onMain {
            status = SyncStatus(store)
            holder =
                LibraryStateHolder(
                    apiClient = apiClient,
                    local = LibraryLocal(store = store, status = status, serverHost = "127.0.0.1"),
                    reconnectScope = scope,
                    isSignedIn = { true },
                    runOnUiThread = { block -> block() },
                    // A reconnect the test would never sit through: only
                    // retryNow() reconnects.
                    reconnectBackoff = Backoff { LONG_WAIT_MILLIS },
                )
            holder.start()
        }
        return holder
    }

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun page(id: String): PageSummary = PageSummary(id = id, title = id, createdAt = SERVER_TIME, updatedAt = SERVER_TIME)

    // A real socket is not needed: the holder only closes it.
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
        const val UNUSED_URL = "http://127.0.0.1:9"
        const val SERVER_TIME = "2026-01-01T00:00:00Z"
        const val LONG_WAIT_MILLIS = 600_000L
    }
}
