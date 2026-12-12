package link.desync.sovereignnotes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.LibraryEventListener
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.PageInkSession
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.ink.SessionSync
import link.desync.sovereignnotes.library.LibraryLocal
import link.desync.sovereignnotes.library.LibraryStateHolder
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.sync.Backoff
import link.desync.sovereignnotes.sync.ErrorClass
import link.desync.sovereignnotes.sync.PageCreates
import link.desync.sovereignnotes.sync.SyncIndicator
import link.desync.sovereignnotes.sync.SyncStatus
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #688: the library channel's problem is a source of its own in the sync
 * status. While only the library's WebSocket is refused — REST and the page
 * channels fine — a page that opens, a commit that lands or a create that
 * lands each clear what they themselves had reported, but the indicator stays
 * Offline: none of them says the library is live. Only the library channel
 * opening clears it.
 */
@RunWith(AndroidJUnit4::class)
class LibraryChannelProblemInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = LocalStore.inMemory(context)
    private lateinit var tokenStore: TokenStore
    private val server = MockWebServer()

    // Main-dispatched, as the activity's lifecycle scope is.
    private val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
    private lateinit var status: SyncStatus
    private lateinit var apiClient: ApiClient

    // The newest library channel's listener, driven by hand.
    private var listener: LibraryEventListener? = null

    // When set, every list waits for it: a list in flight.
    @Volatile private var listGate: CompletableDeferred<Unit>? = null

    // Each time the library told the sync engine the server is back.
    private val retries = AtomicInteger()

    @Before
    fun setUp() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        tokenStore = TokenStore(context)
        tokenStore.clear()
        tokenStore.saveTokens("access-token", "refresh-token", System.currentTimeMillis() / 1000 + 3600)
        val provider =
            object : AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore) {
                override suspend fun refreshAccessTokenIfNeeded(force: Boolean): Boolean = true
            }
        // REST answers at once; the page channel is the mock server's.
        apiClient =
            object : ApiClient by OkHttpApiClient(server.url("/").toString().removeSuffix("/"), tokenStore, provider) {
                override suspend fun listPages(): Result<List<PageSummary>> {
                    listGate?.await()
                    return Result.success(listOf(page(PAGE_ID)))
                }

                override suspend fun createPage(
                    title: String?,
                    paper: Paper,
                    id: String?,
                ): Result<PageSummary> = Result.success(page(checkNotNull(id)))

                override fun openLibrarySocket(listener: LibraryEventListener): WebSocket {
                    this@LibraryChannelProblemInstrumentedTest.listener = listener
                    return ClosableSocket
                }
            }
    }

    @After
    fun tearDown() {
        scope.cancel()
        apiClient.shutdown()
        tokenStore.clear()
        server.close()
    }

    @Test
    fun aPageThatOpensAndACommitThatLandsLeaveTheLibraryChannelsProblem() {
        startedHolderWithTheChannelDown()
        val channelProblem = checkNotNull(onMain { status.libraryChannelProblem })
        val echoed = AtomicReference<String>()
        openPage(echoed)

        // Something the page channel reaching the server clears.
        onMain { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }
        val session =
            onMain {
                PageInkSession(apiClient, PAGE_ID, scope, sync = SessionSync(store, status)).also { it.connect() }
            }
        assertTrue("the page channel opens", awaitUntil { onMain { session.canEdit } })
        assertSame("the page's welcome cleared its own report, not the channel's", channelProblem, onMain { status.problem })
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })

        onMain { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }
        onMain { session.commitStroke(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0), StrokePoint(3.0, 4.0, 16)))) }
        assertTrue("the commit is confirmed", awaitUntil { echoed.get() != null && onMain { session.pendingBatchCount == 0 } })
        assertTrue(
            "the confirmed commit cleared its own report, not the channel's",
            awaitUntil { onMain { status.problem } === channelProblem },
        )
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })

        onMain { checkNotNull(listener).onOpen() }
        assertNull("the library channel opening clears it", onMain { status.problem })
        assertEquals(SyncIndicator.Synced, onMain { status.indicator })
        onMain { session.disconnect() }
    }

    @Test
    fun aCreateThatLandsLeavesTheLibraryChannelsProblem() {
        startedHolderWithTheChannelDown()
        val channelProblem = checkNotNull(onMain { status.libraryChannelProblem })
        onMain {
            store.outbox.createPage(page(CREATED_ID))
            status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null)
        }

        val landed = onMain { runBlocking { PageCreates(apiClient, store, status).push {} } }

        assertTrue("the create landed", landed)
        assertSame("the create cleared its own report, not the channel's", channelProblem, onMain { status.problem })
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })

        onMain { checkNotNull(listener).onOpen() }
        assertNull("the library channel opening clears it", onMain { status.problem })
        assertEquals(SyncIndicator.Synced, onMain { status.indicator })
    }

    /**
     * Both problems at once: the details name the newer. Once the other
     * clears, the one that still stands is what they show.
     */
    @Test
    fun theDetailsShowTheNewerProblemAndWhatStandsOnceTheOtherClears() {
        var now = 1_000L
        val status = onMain { SyncStatus(store, clock = { now }) }

        onMain { status.reportFailure("library.host", ErrorClass.http(503), "corr-library", libraryChannel = true) }
        now = 2_000L
        onMain { status.reportFailure("rest.host", ErrorClass.OFFLINE, null) }
        assertEquals("the newer failure is named", "rest.host", onMain { status.problem?.host })

        now = 3_000L
        onMain { status.reportFailure("library.host", ErrorClass.http(503), "corr-library-2", libraryChannel = true) }
        assertEquals("a newer channel failure is named", "corr-library-2", onMain { status.problem?.correlationId })

        onMain { status.reportReachable() }
        assertEquals("the channel's problem still stands", "library.host", onMain { status.problem?.host })
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })

        onMain { status.reportFailure("rest.host", ErrorClass.OFFLINE, null) }
        onMain { status.reportReachable(libraryChannelOpen = true) }
        assertNull("an open channel clears both", onMain { status.problem })
        assertNull(onMain { status.libraryChannelProblem })
        assertEquals(SyncIndicator.Synced, onMain { status.indicator })
    }

    /**
     * A channel that opens and fails again while the list it opened with is
     * in flight (a proxy that accepts the upgrade and drops it): that list
     * landing does not clear the failure that came after the open.
     */
    @Test
    fun aChannelThatFailsWhileItsListIsInFlightKeepsItsProblem() {
        startedHolder()
        val gate = CompletableDeferred<Unit>()
        listGate = gate
        onMain { checkNotNull(listener).onOpen() }
        onMain { checkNotNull(listener).onError("Realtime disconnected") }
        val channelProblem = checkNotNull(onMain { status.libraryChannelProblem })

        listGate = null
        onMain { gate.complete(Unit) }

        assertTrue("the list landed and the server is reported back", awaitUntil { retries.get() == 1 })
        assertSame("the failure after the open stands", channelProblem, onMain { status.libraryChannelProblem })
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })
    }

    /**
     * Back to the library while the channel is down (#638): the refetch
     * clears what a REST call or a push reported, and only that.
     */
    @Test
    fun aRefetchWhileTheChannelIsDownClearsOnlyWhatOthersReported() {
        val holder = startedHolderWithTheChannelDown()
        val channelProblem = checkNotNull(onMain { status.libraryChannelProblem })
        onMain { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }
        assertNotSame("the newer report is shown", channelProblem, onMain { status.problem })

        onMain {
            holder.openPage(page(PAGE_ID))
            holder.closePage()
        }

        assertTrue("the refetch cleared its report", awaitUntil { onMain { status.problem } === channelProblem })
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })
    }

    /**
     * A channel refused before it ever opens (#635) takes a list of its own
     * before it waits to reconnect: that list clears what others reported,
     * not the channel's problem.
     */
    @Test
    fun aChannelThatNeverOpensKeepsItsProblemAfterItsFallbackList() {
        startedHolder()
        val gate = CompletableDeferred<Unit>()
        listGate = gate
        onMain { checkNotNull(listener).onError("Realtime connection failed: HTTP 503") }
        val channelProblem = checkNotNull(onMain { status.libraryChannelProblem })
        onMain { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }
        assertNotSame("the newer report is shown", channelProblem, onMain { status.problem })

        listGate = null
        onMain { gate.complete(Unit) }

        assertTrue("the fallback list cleared its report", awaitUntil { onMain { status.problem } === channelProblem })
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })
    }

    // The library with a sync status, its channel opened once and then failed.
    private fun startedHolderWithTheChannelDown(): LibraryStateHolder {
        val holder = startedHolder()
        onMain { checkNotNull(listener).onOpen() }
        onMain { checkNotNull(listener).onError("Realtime disconnected") }
        assertNotNull("the channel's failure is reported", onMain { status.libraryChannelProblem })
        assertEquals(SyncIndicator.Offline, onMain { status.indicator })
        return holder
    }

    // The library with a sync status, its channel asked for and not answered.
    private fun startedHolder(): LibraryStateHolder {
        lateinit var holder: LibraryStateHolder
        onMain {
            status = SyncStatus(store)
            holder =
                LibraryStateHolder(
                    apiClient = apiClient,
                    local =
                        LibraryLocal(
                            store = store,
                            status = status,
                            serverHost = "127.0.0.1",
                            retryNow = { retries.incrementAndGet() },
                        ),
                    reconnectScope = scope,
                    isSignedIn = { true },
                    runOnUiThread = { block -> block() },
                    // A reconnect the test would never sit through.
                    reconnectBackoff = Backoff { LONG_WAIT_MILLIS },
                )
            holder.start()
        }
        return holder
    }

    // A page channel that welcomes, catches up at once, and confirms every
    // commit by echoing it.
    private fun openPage(echoed: AtomicReference<String>) {
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: okhttp3.Response,
                        ) {
                            webSocket.send("""{"type":"welcome","session_id":"me","last_seq":0}""")
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val message = JSONObject(text)
                            when (message.getString("type")) {
                                "subscribe" -> webSocket.send("""{"type":"synced","last_seq":0}""")
                                "commit-batch" -> {
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "stroke-batch")
                                            .put("seq", 1)
                                            .put("client_batch_id", message.getString("client_batch_id"))
                                            .put("strokes", message.getJSONArray("strokes"))
                                            .toString(),
                                    )
                                    echoed.set(text)
                                }
                            }
                        }

                        override fun onClosing(
                            webSocket: WebSocket,
                            code: Int,
                            reason: String,
                        ) {
                            webSocket.close(code, reason)
                        }
                    },
                ).build(),
        )
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun awaitUntil(
        timeoutMs: Long = 10_000,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(25)
        }
        return condition()
    }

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
        const val PAGE_ID = "page_688"
        const val CREATED_ID = "page_688_created"
        const val SERVER_TIME = "2026-01-01T00:00:00Z"
        const val LONG_WAIT_MILLIS = 600_000L
    }
}
