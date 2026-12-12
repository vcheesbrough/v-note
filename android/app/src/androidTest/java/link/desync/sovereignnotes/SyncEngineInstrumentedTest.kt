package link.desync.sovereignnotes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.HttpStatusException
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.api.ServerUnreachableException
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.store.Edit
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.sync.PageCreates
import link.desync.sovereignnotes.sync.SyncEngine
import link.desync.sovereignnotes.sync.SyncStatus
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * #651: the sync engine's own retry rules, with no screen. Nothing it owes is
 * ever given up on; a page that cannot succeed does not stand in the way of
 * the ones that can; and a returning network is acted on at once rather than
 * after the backoff step it interrupts.
 */
@RunWith(AndroidJUnit4::class)
class SyncEngineInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = LocalStore.shared(context)
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var tokenStore: TokenStore
    private lateinit var client: SwitchableApiClient
    private lateinit var status: SyncStatus
    private lateinit var engine: SyncEngine

    // Pages the server answers 410 for: permanently deleted.
    private val purged = ConcurrentHashMap.newKeySet<String>()
    private val upgrades = ConcurrentHashMap<String, AtomicInteger>()
    private val stored = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()

    // What each page's server holds, in the order it took it: replayed to
    // every later `subscribe`, as the real server does.
    private val storedBatches = ConcurrentHashMap<String, CopyOnWriteArrayList<JSONObject>>()

    // Batches the server answers `invalid_stroke_style` for, every time (#647).
    private val refused = ConcurrentHashMap.newKeySet<String>()
    private val commitsSent = ConcurrentHashMap<String, AtomicInteger>()

    @Before
    fun setUp() {
        server.dispatcher = dispatcher()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        tokenStore = TokenStore(context)
        tokenStore.clear()
        tokenStore.saveTokens("access-token", "refresh-token", System.currentTimeMillis() / 1000 + 3600)
        val provider =
            object : AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore) {
                override suspend fun refreshAccessTokenIfNeeded(force: Boolean): Boolean = true
            }
        client = SwitchableApiClient(OkHttpApiClient(server.url("/").toString().removeSuffix("/"), tokenStore, provider))
        onMain {
            status = SyncStatus(store)
            engine = SyncEngine(client, store, status, scope)
        }
    }

    @After
    fun tearDown() {
        onMain { engine.stop() }
        scope.cancel()
        client.shutdown()
        tokenStore.clear()
        server.close()
    }

    /**
     * More pages are permanently deleted than the engine has background
     * slots, each owing an edit that can never land. They are retried for as
     * long as anyone looks — and a healthy page's edit still gets through,
     * rather than waiting behind them forever.
     */
    @Test
    fun pagesThatCanNeverSucceedAreRetriedForeverWithoutStarvingTheRest() {
        val gone = listOf("page_gone_1", "page_gone_2", "page_gone_3", "page_gone_4")
        purged += gone
        onMain {
            store.library.write((gone + HEALTHY).map(::page))
            gone.forEach { owe(it) }
            owe(HEALTHY)
            engine.start()
        }

        assertTrue("the healthy page's edit lands", awaitUntil(20_000) { stored[HEALTHY]?.size == 1 })
        assertTrue(
            "every deleted page goes on being retried, past the backoff's first steps",
            awaitUntil(60_000) { gone.all { (upgrades[it]?.get() ?: 0) >= 3 } },
        )
        assertEquals(
            "their edits are all still owed",
            gone.toSet(),
            onMain {
                store.outbox.read
                    .pagesWithWork()
                    .toSet()
            },
        )
        assertEquals("and each is offered as a new page", gone.toSet(), onMain { status.gonePages.map { it.pageId }.toSet() })
        assertTrue("nothing was stored for them", gone.all { stored[it].isNullOrEmpty() })
    }

    /**
     * #647: in the background too, a code that names one edit holds back that
     * edit and nothing else. The server refuses one of a page's two batches
     * every time. The other lands and stops being owed; the refused one stays
     * owed and goes on being retried on the backoff (#651).
     */
    @Test
    fun anEditTheServerKeepsRefusingDoesNotHoldBackTheRestOfItsPage() {
        refused += REFUSED_BATCH
        onMain {
            store.library.write(listOf(page(HEALTHY)))
            store.outbox.enqueue(HEALTHY, Edit.Batch(REFUSED_BATCH, listOf(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))))))
            owe(HEALTHY)
            engine.start()
        }

        assertTrue("the other batch lands", awaitUntil(10_000) { stored[HEALTHY]?.toList() == listOf("batch_$HEALTHY") })
        assertTrue(
            "the refused batch goes on being retried, past the backoff's first steps",
            awaitUntil(20_000) { (commitsSent[REFUSED_BATCH]?.get() ?: 0) >= 3 },
        )
        assertEquals(
            "only the refused batch is owed",
            listOf(REFUSED_BATCH),
            onMain {
                store.outbox.read
                    .forPage(HEALTHY)
                    .map { it.opId }
            },
        )
        assertEquals("the one that landed is not sent again", 1, commitsSent["batch_$HEALTHY"]?.get())
    }

    /**
     * A page that fails is asked once per backoff step, not once for every
     * pass the engine makes within the step: a server that is down, or a
     * page that can never succeed, is not hammered. Attempts fall at 0, 1
     * and 3 s, and the next is due at 7 s.
     */
    @Test
    fun aFailedPageIsTriedOncePerBackoffStep() {
        purged += GONE
        onMain {
            store.library.write(listOf(page(GONE)))
            owe(GONE)
            engine.start()
        }

        assertTrue("retried on the backoff", awaitUntil(10_000) { (upgrades[GONE]?.get() ?: 0) >= 3 })
        Thread.sleep(SETTLE_MILLIS)

        assertEquals("three steps, three attempts", 3, upgrades.getValue(GONE).get())
    }

    /**
     * With the server or the network away, the first create that cannot be
     * sent ends the pass: the others would only fail the same way, one
     * timeout after another, ahead of the replays behind them.
     */
    @Test
    fun aCreateThatCannotReachTheServerEndsThePass() {
        val creates = CountingCreates { Result.failure(ServerUnreachableException(java.io.IOException("no route"))) }
        onMain { LOCAL_PAGES.forEach { store.outbox.createPage(page(it)) } }

        val allLanded = onMain { runBlocking { PageCreates(creates, store, status).push {} } }

        assertEquals(false, allLanded)
        assertEquals("only the first was tried", LOCAL_PAGES.take(1), creates.asked)
        assertEquals(
            "all three are still owed",
            3,
            onMain {
                store.outbox.read
                    .pendingCreates()
                    .size
            },
        )
    }

    /**
     * A create the server answers with an error is that create's failure:
     * it stays owed, and the ones behind it are still sent.
     */
    @Test
    fun aCreateTheServerAnswersWithAnErrorDoesNotHoldTheOthersBack() {
        val creates =
            CountingCreates { id ->
                if (id == LOCAL_PAGES.first()) Result.failure(HttpStatusException(400, "Bad Request", null)) else Result.success(page(id))
            }
        onMain { LOCAL_PAGES.forEach { store.outbox.createPage(page(it)) } }
        val landed = mutableListOf<String>()

        val allLanded = onMain { runBlocking { PageCreates(creates, store, status).push { landed += it.id } } }

        assertEquals("one is still owed", false, allLanded)
        assertEquals("every create was tried", LOCAL_PAGES, creates.asked)
        assertEquals("the others landed", LOCAL_PAGES.drop(1), landed)
        assertEquals(
            "the refused one stays owed",
            LOCAL_PAGES.take(1),
            onMain {
                store.outbox.read
                    .pendingCreates()
                    .map { it.pageId }
            },
        )
    }

    // The real client, but for creates: answered by [answer], and counted.
    private inner class CountingCreates(
        private val answer: (String) -> Result<PageSummary>,
    ) : ApiClient by client {
        val asked = CopyOnWriteArrayList<String>()

        override suspend fun createPage(
            title: String?,
            paper: Paper,
            id: String?,
        ): Result<PageSummary> {
            asked += checkNotNull(id)
            return answer(id)
        }
    }

    /**
     * The server cannot be found for long enough that the next retry is 16 s
     * away. When the network returns, [SyncEngine.retryNow] sends what is
     * owed at once — well inside that step.
     */
    @Test
    fun aReturningNetworkIsActedOnAtOnceNotAfterTheBackoff() {
        client.dnsDown = true
        onMain {
            store.library.write(listOf(page(HEALTHY)))
            owe(HEALTHY)
            engine.start()
        }
        // Attempts at 0, 1, 3, 7 and 15 s: after the fifth, the next is 16 s on.
        assertTrue("retried on the backoff", awaitUntil(30_000) { client.pageSocketsRefused >= 5 })
        assertEquals("still owed", 1, onMain { store.outbox.read.unsyncedCount() })

        client.dnsDown = false
        onMain { engine.retryNow() }

        assertTrue("sent without waiting out the step", awaitUntil(RETRY_NOW_WITHIN_MILLIS) { stored[HEALTHY]?.size == 1 })
        assertTrue("nothing owed", awaitUntil(5_000) { onMain { store.outbox.read.unsyncedCount() } == 0 })
        assertEquals("reachable again", null, onMain { status.problem })
    }

    /**
     * #670: the app runs the engine on an immediate main dispatcher
     * (`lifecycleScope`), where a session's "nothing more to do" reaches the
     * engine inline rather than on a later turn. A background fetch that
     * caught up must be taken as caught up there too: its page's ink is
     * marked current and it is not tried again as though it had failed.
     */
    @Test
    fun aFetchThatCatchesUpIsDoneOnAnImmediateDispatcherToo() {
        val immediate = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val appEngine = onMain { SyncEngine(client, store, status, immediate) }
        try {
            onMain {
                store.library.write(listOf(page(HEALTHY)))
                appEngine.start()
            }

            assertTrue("the page's ink is marked current", awaitUntil(5_000) { onMain { store.library.staleInk().isEmpty() } })
            // Past the first backoff step: a fetch filed as failed is retried there.
            Thread.sleep(1_500)
            assertEquals("fetched once, not retried as a failure", 1, upgrades[HEALTHY]?.get())
            assertEquals("nothing to report", null, onMain { status.problem })
        } finally {
            onMain { appEngine.stop() }
            immediate.cancel()
        }
    }

    /** The same on the replay path: an edit owed is sent, lands, and the page is done. */
    @Test
    fun aReplayThatLandsIsDoneOnAnImmediateDispatcherToo() {
        val immediate = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val appEngine = onMain { SyncEngine(client, store, status, immediate) }
        try {
            onMain {
                store.library.write(listOf(page(HEALTHY)))
                owe(HEALTHY)
                appEngine.start()
            }

            assertTrue("the edit lands", awaitUntil(5_000) { onMain { store.outbox.read.unsyncedCount() } == 0 })
            assertTrue("the page's ink is marked current", awaitUntil(5_000) { onMain { store.library.staleInk().isEmpty() } })
            Thread.sleep(1_500)
            assertEquals("sent once", 1, stored[HEALTHY]?.size)
            assertEquals("nothing to report", null, onMain { status.problem })
        } finally {
            onMain { appEngine.stop() }
            immediate.cancel()
        }
    }

    private fun owe(pageId: String) {
        store.outbox.enqueue(pageId, Edit.Batch("batch_$pageId", listOf(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))))))
    }

    private fun page(id: String) = PageSummary(id = id, title = "", createdAt = STAMP, updatedAt = STAMP)

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (!path.startsWith("/api/v10/pages/") || !path.endsWith("/realtime")) return MockResponse(code = 404)
                val pageId = path.removePrefix("/api/v10/pages/").removeSuffix("/realtime")
                upgrades.getOrPut(pageId) { AtomicInteger() }.incrementAndGet()
                return if (pageId in
                    purged
                ) {
                    MockResponse(code = 410)
                } else {
                    MockResponse.Builder().webSocketUpgrade(pageChannel(pageId)).build()
                }
            }
        }

    // Welcomes, has nothing to replay, and stores and echoes every commit.
    private fun pageChannel(pageId: String) =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: okhttp3.Response,
            ) {
                webSocket.send("""{"type":"welcome","session_id":"s","last_seq":0}""")
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                val message = JSONObject(text)
                when (message.getString("type")) {
                    "subscribe" -> webSocket.send(replay(pageId))
                    "commit-batch" -> {
                        val id = message.getString("client_batch_id")
                        commitsSent.getOrPut(id) { AtomicInteger() }.incrementAndGet()
                        if (id in refused) {
                            webSocket.send(
                                JSONObject()
                                    .put("type", "error")
                                    .put("code", "invalid_stroke_style")
                                    .put("message", "strokes require a supported immutable solid_round style")
                                    .put("client_mutation_id", id)
                                    .toString(),
                            )
                            return
                        }
                        val batches = storedBatches.getOrPut(pageId) { CopyOnWriteArrayList() }
                        if (stored.getOrPut(pageId) { CopyOnWriteArrayList() }.addIfAbsent(id)) {
                            batches += JSONObject().put("client_batch_id", id).put("strokes", message.getJSONArray("strokes"))
                        }
                        val seq = batches.indexOfFirst { it.getString("client_batch_id") == id } + 1
                        webSocket.send(
                            JSONObject()
                                .put("type", "stroke-batch")
                                .put("seq", seq)
                                .put("client_batch_id", id)
                                .put("strokes", message.getJSONArray("strokes"))
                                .toString(),
                        )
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
        }

    // Everything [pageId]'s server holds, as one `page-replay` frame.
    private fun replay(pageId: String): String {
        val batches = storedBatches[pageId].orEmpty()
        val frames = JSONArray()
        batches.forEachIndexed { index, batch -> frames.put(JSONObject(batch.toString()).put("seq", index + 1)) }
        return JSONObject()
            .put("type", "page-replay")
            .put("page_id", pageId)
            .put("last_seq", batches.size)
            .put("batches", frames)
            .put("tombstones", JSONArray())
            .toString()
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun awaitUntil(
        timeoutMs: Long,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(25)
        }
        return condition()
    }

    private companion object {
        const val HEALTHY = "page_healthy"
        const val GONE = "page_gone"
        const val REFUSED_BATCH = "batch_refused"
        val LOCAL_PAGES = listOf("page_local_1", "page_local_2", "page_local_3")

        // Well inside the 4 s between the third attempt and the fourth.
        const val SETTLE_MILLIS = 1_500L
        const val STAMP = "2026-11-28T00:00:00Z"

        // Far inside the 16 s step the retry cuts short.
        const val RETRY_NOW_WITHIN_MILLIS = 5_000L
    }
}
