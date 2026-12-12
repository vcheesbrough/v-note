package link.desync.sovereignnotes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.PageInkSession
import link.desync.sovereignnotes.ink.PageStatusKind
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.ink.SessionSync
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.store.ConfirmedBatch
import link.desync.sovereignnotes.store.Edit
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.store.OpState
import link.desync.sovereignnotes.sync.SyncStatus
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// Enough batches that a per-batch publish would be unmistakable, while keeping
// the MockWebServer exchange quick.
private const val REPLAY_STROKES = 25

// An offline backlog (#665): enough that per-stroke or per-entry costs show,
// with strokes as long as a written word's.
private const val OFFLINE_STROKES = 40
private const val OFFLINE_STROKE_POINTS = 120

// A backlog that takes many main-thread turns to send (#673).
private const val BACKLOG_STROKES = 200

// Longer than the first resend backoff step (one second).
private const val SLOW_CATCH_UP_MS = 2_500L

// The batch the server refuses every time it is sent (#647).
private const val REFUSED_BATCH = "batch_refused"

// The server's answer to a batch whose stroke has an unsupported style: it
// names the batch, and stores nothing.
private fun invalidStrokeStyle(clientBatchId: String): String =
    JSONObject()
        .put("type", "error")
        .put("code", "invalid_stroke_style")
        .put("message", "strokes require a supported immutable solid_round style with in-range pressure")
        .put("client_mutation_id", clientBatchId)
        .toString()

private val seedStrokeMessage =
    """
    {
      "type": "stroke-batch",
      "seq": 1,
      "client_batch_id": "seed",
      "strokes": [{
        "id": "seed-stroke",
        "style": {
          "tool_kind": "solid_round",
          "style_version": 2,
          "parameters": {
            "color": "#006400",
            "width": 4.0,
            "cap_style": "round",
            "join_style": "round"
          }
        },
        "points": [{"x": 1.0, "y": 2.0, "t": 0}]
      }]
    }
    """.trimIndent()

// A page socket that answers the app's close. The app closes its page socket
// when the session disconnects, and MockWebServer's shutdown waits on a
// half-closed connection until it gives up. The edit lease used to hide this:
// every fake closed its side on `release-lease` (#630).
private open class AnsweringCloses : WebSocketListener() {
    override fun onClosing(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        webSocket.close(code, reason)
    }
}

@RunWith(AndroidJUnit4::class)
class PageInkInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        tokenStore = TokenStore(context)
        tokenStore.clear()
        tokenStore.saveTokens(
            accessToken = "access-token",
            refreshToken = "refresh-token",
            accessTokenExpiryEpochSeconds = System.currentTimeMillis() / 1000 + 3600,
        )
        val authRepository =
            object : AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore) {
                override suspend fun refreshAccessTokenIfNeeded(force: Boolean): Boolean = true
            }
        apiClient = OkHttpApiClient(server.url("/").toString().removeSuffix("/"), tokenStore, authRepository)
    }

    @After
    fun tearDown() {
        apiClient.shutdown()
        tokenStore.clear()
        server.close()
    }

    // The status can clear a beat before the burst's transaction marks the
    // outbox row synced, so "nothing owed" is awaited, never read once (#674).
    private fun awaitNothingOwed(): Boolean {
        val store = LocalStore.shared(context())
        return awaitUntil(timeoutMs = 10_000) { onMain { store.outbox.read.unsyncedCount() == 0 } }
    }

    @Test
    fun rendersSnapshotThenCommitsStroke() {
        val committed = AtomicReference<String>()
        val commitLatch = CountDownLatch(1)
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                            when (JSONObject(text).getString("type")) {
                                "subscribe" -> {
                                    webSocket.send(seedStrokeMessage)
                                    webSocket.send("""{"type":"synced","last_seq":1}""")
                                }
                                "commit-batch" -> {
                                    committed.set(text)
                                    val obj = JSONObject(text)
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "stroke-batch")
                                            .put("seq", 2)
                                            .put("client_batch_id", obj.getString("client_batch_id"))
                                            .put("strokes", obj.getJSONArray("strokes"))
                                            .toString(),
                                    )
                                    commitLatch.countDown()
                                }
                            }
                        }
                    },
                ).build(),
        )

        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = localSync())
        session.connect()

        // Snapshot replayed; the page is open for editing.
        assertTrue("snapshot stroke rendered", awaitUntil { session.strokes.size == 1 })
        assertTrue("page channel caught up", awaitUntil { session.canEdit })

        // Commit a captured stroke; it is sent on the wire and rendered on echo.
        session.commitStroke(
            Stroke(
                points = listOf(StrokePoint(10.0, 20.0, 0), StrokePoint(30.0, 25.0, 16)),
                style =
                    StrokeStyle(
                        parameters = SolidRoundParameters(color = "#C62828", width = 8.5),
                    ),
            ),
        )
        assertTrue("commit sent", commitLatch.await(5, TimeUnit.SECONDS))

        val commitJson = JSONObject(committed.get())
        assertEquals("commit-batch", commitJson.getString("type"))
        assertEquals(
            2,
            commitJson
                .getJSONArray("strokes")
                .getJSONObject(0)
                .getJSONArray("points")
                .length(),
        )
        val style = commitJson.getJSONArray("strokes").getJSONObject(0).getJSONObject("style")
        assertEquals("solid_round", style.getString("tool_kind"))
        assertEquals("#C62828", style.getJSONObject("parameters").getString("color"))
        assertEquals(8.5, style.getJSONObject("parameters").getDouble("width"), 0.0)

        // Snapshot stroke + server echo => exactly two committed strokes.
        assertTrue("no duplicate from echo", awaitUntil { session.strokes.size == 2 })
        Thread.sleep(200)
        assertEquals(2, session.strokes.size)

        session.disconnect()
    }

    @Test
    fun keepsCompletedStrokeVisibleUntilDelayedEchoWithoutDuplication() {
        val commitReceived = CountDownLatch(1)
        val releaseEcho = CountDownLatch(1)
        val echoesSent = CountDownLatch(1)
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                            when (JSONObject(text).getString("type")) {
                                "subscribe" -> webSocket.send("""{"type":"synced","last_seq":0}""")
                                "commit-batch" -> {
                                    val commit = JSONObject(text)
                                    commitReceived.countDown()
                                    releaseEcho.await(5, TimeUnit.SECONDS)
                                    val echo =
                                        JSONObject()
                                            .put("type", "stroke-batch")
                                            .put("seq", 1)
                                            .put("client_batch_id", commit.getString("client_batch_id"))
                                            .put("strokes", commit.getJSONArray("strokes"))
                                            .toString()
                                    webSocket.send(echo)
                                    webSocket.send(echo)
                                    echoesSent.countDown()
                                }
                            }
                        }
                    },
                ).build(),
        )

        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = localSync())
        val stroke = Stroke(points = listOf(StrokePoint(10.0, 20.0, 0), StrokePoint(30.0, 25.0, 16)))
        session.connect()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })

        session.commitStroke(stroke)
        assertTrue("commit sent", commitReceived.await(5, TimeUnit.SECONDS))
        assertEquals("local pending ink remains visible", listOf(stroke), session.strokes)
        assertEquals("one local batch awaits its echo", 1, session.pendingBatchCount)

        releaseEcho.countDown()
        assertTrue("echoes sent", echoesSent.await(5, TimeUnit.SECONDS))
        assertTrue("local batch promoted by echo", awaitUntil { session.pendingBatchCount == 0 })
        assertEquals("confirmed stroke rendered once", listOf(stroke), session.strokes)
        Thread.sleep(200)
        assertEquals("duplicate echo does not duplicate ink", listOf(stroke), session.strokes)

        session.disconnect()
    }

    /**
     * #150, #159: a `commit_failed` while connected (the server is up but could
     * not store the batch) says it is retrying, keeps the stroke on the canvas
     * and in the outbox, re-sends it under the same `client_batch_id`, and
     * clears once the server stores and echoes it. Ink is never refused.
     */
    @Test
    fun aFailedCommitIsKeptAndRetriedUntilStored() {
        val commits = CopyOnWriteArrayList<String>()
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                                    commits += message.getString("client_batch_id")
                                    if (commits.size == 1) {
                                        webSocket.send(
                                            JSONObject()
                                                .put("type", "error")
                                                .put("code", "commit_failed")
                                                .put("message", "could not persist strokes")
                                                .put("client_mutation_id", message.getString("client_batch_id"))
                                                .toString(),
                                        )
                                    } else {
                                        webSocket.send(
                                            JSONObject()
                                                .put("type", "stroke-batch")
                                                .put("seq", 1)
                                                .put("client_batch_id", message.getString("client_batch_id"))
                                                .put("strokes", message.getJSONArray("strokes"))
                                                .toString(),
                                        )
                                    }
                                }
                            }
                        }
                    },
                ).build(),
        )

        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })

        session.commitStroke(Stroke(points = listOf(StrokePoint(10.0, 20.0, 0))))
        assertTrue(
            "retrying shown",
            awaitUntil { session.status?.kind == PageStatusKind.Retrying },
        )
        assertEquals(PageInkSession.SYNC_RETRYING, session.statusBanner)
        assertEquals("the failed batch is kept, not discarded", 1, session.pendingBatchCount)
        assertEquals("and still drawn", 1, session.strokes.size)
        // Retrying is not a disconnect: the socket stays live.
        assertTrue("still live", session.canEdit)

        assertTrue(
            "recovered once the retry is stored",
            awaitUntil(timeoutMs = 10_000) { onMain { session.pendingBatchCount == 0 && session.status == null } },
        )
        assertEquals("confirmed stroke rendered once", 1, session.strokes.size)
        assertTrue(
            "nothing owed once stored",
            awaitNothingOwed(),
        )
        assertEquals("re-sent under the same id", 1, commits.toSet().size)
        assertEquals("sent twice", 2, commits.size)

        session.disconnect()
    }

    /**
     * #651: no error code on an open page channel is a refusal. Whatever the
     * server answers a commit with — codes that used to end the page for
     * good among them — the ink stays drawn and owed, the page takes more of
     * it, and the commit is sent again until the server stores it.
     */
    @Test
    fun anyErrorCodeOnTheChannelIsRetriedUntilTheServerTakesTheEdit() {
        val codes = listOf("forbidden", "page_deleted", "bad_message", "invalid_stroke_style", "commit_failed", "never_heard_of_it")
        for (code in codes) {
            val pageId = "page_$code"
            val commits = CopyOnWriteArrayList<String>()
            server.enqueue(
                MockResponse
                    .Builder()
                    .webSocketUpgrade(
                        object : AnsweringCloses() {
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
                                        commits += message.getString("client_batch_id")
                                        if (commits.size == 1) {
                                            webSocket.send("""{"type":"error","code":"$code","message":"Commit rejected"}""")
                                        } else {
                                            webSocket.send(
                                                JSONObject()
                                                    .put("type", "stroke-batch")
                                                    .put("seq", 1)
                                                    .put("client_batch_id", message.getString("client_batch_id"))
                                                    .put("strokes", message.getJSONArray("strokes"))
                                                    .toString(),
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    ).build(),
            )
            val session = PageInkSession(apiClient, pageId, CoroutineScope(Dispatchers.Main), sync = localSync())
            session.connect()
            assertTrue("$code: page channel caught up", awaitUntil { session.canEdit })

            session.commitStroke(Stroke(points = listOf(StrokePoint(10.0, 20.0, 0))))

            assertTrue("$code: retrying", awaitUntil { session.status?.kind == PageStatusKind.Retrying })
            assertEquals("$code: the ink is kept, owed", 1, session.pendingBatchCount)
            assertEquals("$code: and still drawn", 1, session.strokes.size)
            assertEquals(
                "$code: owed in the outbox, as pending or sent",
                listOf(true),
                LocalStore
                    .shared(context())
                    .outbox.read
                    .forPage(pageId)
                    .map { it.state == OpState.Pending || it.state == OpState.Sent },
            )
            assertTrue(
                "$code: stored once the server takes it",
                awaitUntil(timeoutMs = 10_000) { onMain { session.pendingBatchCount == 0 && session.status == null } },
            )
            assertEquals("$code: re-sent under the same id", 1, commits.toSet().size)
            assertEquals(
                "$code: nothing owed",
                0,
                LocalStore
                    .shared(context())
                    .outbox.read
                    .forPage(pageId)
                    .size,
            )
            session.disconnect()
        }
    }

    /**
     * #647: a code that names one edit holds back that edit and nothing
     * else. The server refuses one batch with `invalid_stroke_style` every
     * time it is sent. The batch owed behind it, and a stroke drawn after
     * the refusal, are still sent and acknowledged; the refused one stays
     * drawn and owed, and is sent again under its own id (#651).
     */
    @Test
    fun anEditTheServerKeepsRefusingHoldsBackOnlyThatEdit() {
        val store = LocalStore.shared(context())
        val refused = Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)), id = "refused-stroke")
        val behind = Stroke(points = listOf(StrokePoint(3.0, 4.0, 0)), id = "behind-stroke")
        val after = Stroke(points = listOf(StrokePoint(5.0, 6.0, 0)), id = "after-stroke")
        store.outbox.enqueue("page_1", Edit.Batch(REFUSED_BATCH, listOf(refused)))
        store.outbox.enqueue("page_1", Edit.Batch("batch_behind", listOf(behind)))
        val commits = CopyOnWriteArrayList<String>()
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
                        private var seq = 0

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
                                    val id = message.getString("client_batch_id")
                                    commits += id
                                    if (id == REFUSED_BATCH) {
                                        webSocket.send(invalidStrokeStyle(id))
                                    } else {
                                        seq += 1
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
                        }
                    },
                ).build(),
        )

        val session = onMain { openSession() }

        assertTrue(
            "the batch behind the refused one is acknowledged",
            awaitUntil { onMain { session.canEdit && session.pendingBatchCount == 1 } },
        )
        assertEquals("the refusal is retried, not a disconnect", PageStatusKind.Retrying, onMain { session.status?.kind })

        onMain { session.commitStroke(after) }
        assertTrue(
            "a stroke drawn after the refusal is acknowledged too",
            awaitUntil { commits.filterNot { it == REFUSED_BATCH }.toSet().size == 2 && onMain { session.pendingBatchCount == 1 } },
        )
        assertTrue(
            "the refused batch is sent again under its own id",
            awaitUntil(timeoutMs = 10_000) { commits.count { it == REFUSED_BATCH } >= 2 },
        )

        assertEquals(
            "only the refused batch is owed",
            listOf(REFUSED_BATCH),
            store.outbox.read
                .forPage("page_1")
                .map { it.opId },
        )
        assertEquals(
            "everything is still drawn",
            setOf("refused-stroke", "behind-stroke", "after-stroke"),
            onMain { session.strokes.map { it.id }.toSet() },
        )
        assertTrue("the channel stays live", onMain { session.canEdit })

        onMain { session.disconnect() }
    }

    @Test
    fun erasingVisibleStrokeHidesItImmediatelyAndCommitsTombstone() {
        val tombstone = AtomicReference<String>()
        val tombstoneLatch = CountDownLatch(1)
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: okhttp3.Response,
                        ) {
                            webSocket.send("""{"type":"welcome","session_id":"me","last_seq":1}""")
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            when (JSONObject(text).getString("type")) {
                                "subscribe" -> {
                                    webSocket.send(seedStrokeMessage)
                                    webSocket.send("""{"type":"synced","last_seq":1}""")
                                }
                                "commit-tombstones" -> {
                                    tombstone.set(text)
                                    val message = JSONObject(text)
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "tombstone-batch")
                                            .put("revision", 2)
                                            .put(
                                                "client_mutation_id",
                                                message.getString("client_mutation_id"),
                                            ).put("stroke_ids", message.getJSONArray("stroke_ids"))
                                            .toString(),
                                    )
                                    tombstoneLatch.countDown()
                                }
                            }
                        }
                    },
                ).build(),
        )

        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = localSync())
        session.connect()
        assertTrue("stroke loaded", awaitUntil { session.strokes.singleOrNull()?.id == "seed-stroke" })
        assertTrue("page channel caught up", awaitUntil { session.canEdit })

        session.eraseStrokes(listOf("seed-stroke", "seed-stroke"))

        assertEquals("stroke hidden before acknowledgement", emptyList<Stroke>(), session.strokes)
        assertTrue("tombstone sent", tombstoneLatch.await(5, TimeUnit.SECONDS))
        val message = JSONObject(tombstone.get())
        assertEquals("commit-tombstones", message.getString("type"))
        assertEquals(1, message.getJSONArray("stroke_ids").length())
        assertEquals("seed-stroke", message.getJSONArray("stroke_ids").getString(0))

        session.disconnect()
    }

    /**
     * #159: `tombstone_failed` is the server failing to store an erase, not a
     * refusal. The stroke stays erased here, the erase stays owed, and it is
     * sent again with the backoff until the server takes it.
     */
    @Test
    fun aFailedEraseStaysErasedAndIsRetried() {
        val tombstoneReceived = CountDownLatch(1)
        val allowFailure = CountDownLatch(1)
        val mutationId = AtomicReference<String>()
        val erases =
            java.util.concurrent.atomic
                .AtomicInteger()
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: okhttp3.Response,
                        ) {
                            webSocket.send("""{"type":"welcome","session_id":"me","last_seq":1}""")
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            when (JSONObject(text).getString("type")) {
                                "subscribe" -> {
                                    webSocket.send(seedStrokeMessage)
                                    webSocket.send("""{"type":"synced","last_seq":1}""")
                                }
                                "commit-tombstones" -> {
                                    val message = JSONObject(text)
                                    mutationId.set(message.getString("client_mutation_id"))
                                    if (erases.incrementAndGet() == 1) {
                                        tombstoneReceived.countDown()
                                        allowFailure.await(5, TimeUnit.SECONDS)
                                        webSocket.send(
                                            JSONObject()
                                                .put("type", "error")
                                                .put("code", "tombstone_failed")
                                                .put("message", "Could not erase stroke")
                                                .put("client_mutation_id", mutationId.get())
                                                .toString(),
                                        )
                                    } else {
                                        webSocket.send(
                                            JSONObject()
                                                .put("type", "tombstone-batch")
                                                .put("revision", 2)
                                                .put("client_mutation_id", mutationId.get())
                                                .put("stroke_ids", message.getJSONArray("stroke_ids"))
                                                .toString(),
                                        )
                                    }
                                }
                            }
                        }
                    },
                ).build(),
        )

        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = localSync())
        session.connect()
        assertTrue("stroke loaded", awaitUntil { session.strokes.singleOrNull()?.id == "seed-stroke" })
        assertTrue("page channel caught up", awaitUntil { session.canEdit })

        try {
            session.eraseStrokes(listOf("seed-stroke"))
            assertTrue("tombstone sent", tombstoneReceived.await(5, TimeUnit.SECONDS))
            assertEquals("stroke hidden before failure", emptyList<Stroke>(), session.strokes)
        } finally {
            allowFailure.countDown()
        }

        assertTrue("retrying shown", awaitUntil { session.status?.kind == PageStatusKind.Retrying })
        assertEquals("the stroke stays erased", emptyList<Stroke>(), session.strokes)
        assertTrue("still live", session.canEdit)
        assertTrue("the erase is sent again", awaitUntil(timeoutMs = 10_000) { erases.get() >= 2 })
        assertTrue("and settles once stored", awaitUntil(timeoutMs = 10_000) { session.status == null })
        assertTrue(
            "nothing owed",
            awaitNothingOwed(),
        )

        session.disconnect()
    }

    /**
     * #390: the page is drawn a round trip before its replay lands. A stroke
     * finished before then is drawn and held — not refused — and sent exactly
     * once when the replay is applied.
     */
    @Test
    fun aStrokeDrawnBeforeTheReplayLandsIsHeldThenSentOnce() {
        val subscribed = AtomicReference<WebSocket>()
        val commits = CopyOnWriteArrayList<JSONObject>()
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                                // Parked: the test answers it once a stroke is held.
                                "subscribe" -> subscribed.set(webSocket)
                                "commit-batch" -> {
                                    commits += message
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "stroke-batch")
                                            .put("seq", 1)
                                            .put("client_batch_id", message.getString("client_batch_id"))
                                            .put("strokes", message.getJSONArray("strokes"))
                                            .toString(),
                                    )
                                }
                            }
                        }
                    },
                ).build(),
        )

        val session = openSession()
        assertTrue("replay requested", awaitUntil { subscribed.get() != null })
        val stroke = Stroke(points = listOf(StrokePoint(10.0, 20.0, 0), StrokePoint(30.0, 25.0, 16)))
        onMain { session.commitStroke(stroke) }

        assertEquals("held stroke is drawn", listOf(stroke.id), onMain { session.strokes.map { it.id } })
        assertEquals("and waits", 1, onMain { session.pendingBatchCount })
        Thread.sleep(300)
        assertEquals("nothing is sent before the replay lands", 0, commits.size)

        subscribed.get().send("""{"type":"page-replay","page_id":"page_1","last_seq":0,"batches":[],"tombstones":[]}""")
        assertTrue("sent once caught up", awaitUntil { commits.size == 1 })
        assertEquals(
            stroke.id,
            commits[0].getJSONArray("strokes").getJSONObject(0).getString("id"),
        )
        assertTrue("confirmed by the echo", awaitUntil { onMain { session.pendingBatchCount == 0 } })
        Thread.sleep(300)
        assertEquals("sent exactly once", 1, commits.size)
        assertEquals(listOf(stroke.id), onMain { session.strokes.map { it.id } })

        session.disconnect()
    }

    /**
     * #630 acceptance 1: there is no edit lease. Another device inks the same
     * page while this one does: neither is refused, each of this session's
     * commits is echoed in place, and the other device's batches land live in
     * server order, so the page is the union.
     */
    @Test
    fun anotherDevicesInkArrivesLiveWhileThisDeviceInks() {
        val live = AtomicReference<WebSocket>()
        val commits = CopyOnWriteArrayList<JSONObject>()
        openPage(live) { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })
        echoCommits(commits)

        // The other device inks first, then this one, then the other again.
        live.get().send(remoteBatch(seq = 1, id = "remote-1"))
        assertTrue("the other device's ink arrives live", awaitUntil { onMain { session.strokes.map { it.id } == listOf("remote-1") } })
        val mine = Stroke(points = listOf(StrokePoint(10.0, 20.0, 0), StrokePoint(30.0, 25.0, 16)))
        onMain { session.commitStroke(mine) }
        assertTrue("this device's stroke committed", awaitUntil { commits.size == 1 })
        live.get().send(remoteBatch(seq = 3, id = "remote-2"))

        assertTrue(
            "both devices' ink on the page",
            awaitUntil { onMain { session.strokes.map { it.id }.toSet() == setOf("remote-1", mine.id, "remote-2") } },
        )
        assertTrue("own stroke confirmed", awaitUntil { onMain { session.pendingBatchCount == 0 } })
        assertEquals(
            "stacked in server arrival order",
            listOf("remote-1", mine.id, "remote-2"),
            onMain { session.strokes.map { it.id } },
        )
        assertEquals("never refused", null, session.status)
        assertTrue("still editing", session.canEdit)

        session.disconnect()
    }

    /**
     * #318 acceptance 5: the server's echo of a stroke this device already
     * drew changes nothing on the page, so it must not hand the committed
     * layer a new list — that re-records every stroke on a dense page. Ink
     * that does change the page still publishes.
     */
    @Test
    fun theEchoOfThisDevicesOwnStrokeKeepsTheSameStrokes() {
        val live = AtomicReference<WebSocket>()
        val commits = CopyOnWriteArrayList<JSONObject>()
        openPage(live) { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })
        echoCommits(commits)

        val mine = Stroke(points = listOf(StrokePoint(10.0, 20.0, 0, 0.5), StrokePoint(30.0, 25.0, 16, 0.7)))
        val drawn =
            onMain {
                session.commitStroke(mine)
                session.strokes
            }
        assertEquals(listOf(mine), drawn)
        assertTrue("the echo arrived", awaitUntil { commits.size == 1 })
        assertTrue("own stroke confirmed", awaitUntil { onMain { session.pendingBatchCount == 0 } })
        assertSame("the echo published nothing", drawn, onMain { session.strokes })

        live.get().send(remoteBatch(seq = 3, id = "remote-1"))
        assertTrue(
            "another device's ink still publishes",
            awaitUntil { onMain { session.strokes.map { it.id } == listOf(mine.id, "remote-1") } },
        )

        session.disconnect()
    }

    /**
     * #630 acceptance 2: another device erases while this one draws. The
     * erasure reaches this session live, removes only the strokes it names
     * (one of them this device's own, already confirmed), and leaves ink this
     * device is still waiting on untouched.
     */
    @Test
    fun anotherDevicesErasureAppliesLiveWithoutTouchingPendingInk() {
        val live = AtomicReference<WebSocket>()
        openPage(live) { webSocket, type ->
            if (type == "subscribe") webSocket.send(replayFrame(batchCount = 2))
        }
        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })
        assertEquals(listOf("replay-stroke-0", "replay-stroke-1"), onMain { session.strokes.map { it.id } })

        // A commit the server has not echoed yet: the eraser on the other
        // device cannot have seen it.
        val pending = Stroke(points = listOf(StrokePoint(5.0, 5.0, 0)))
        onMain { session.commitStroke(pending) }
        live.get().send(
            """{"type":"tombstone-batch","revision":3,"client_mutation_id":"remote-erase","stroke_ids":["replay-stroke-0"]}""",
        )

        assertTrue(
            "the erased stroke leaves the canvas",
            awaitUntil { onMain { session.strokes.map { it.id } == listOf("replay-stroke-1", pending.id) } },
        )
        assertEquals("pending ink kept", 1, onMain { session.pendingBatchCount })
        assertEquals("never refused", null, session.status)

        session.disconnect()
    }

    /**
     * #630 acceptance 3: paper set on two devices converges on the last
     * arrival. This session's own request is overtaken by another device's
     * change landing after it; every `paper-changed` is applied in order.
     */
    @Test
    fun paperChangesFromTwoDevicesConvergeOnTheLastArrival() {
        val live = AtomicReference<WebSocket>()
        val requested = CountDownLatch(1)
        openPage(live) { webSocket, type ->
            when (type) {
                "subscribe" -> webSocket.send("""{"type":"synced","last_seq":0}""")
                "set-paper" -> requested.countDown()
            }
        }
        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })

        onMain { session.setPaper(Paper.RuledWide) }
        assertTrue("paper requested", requested.await(5, TimeUnit.SECONDS))
        live.get().send("""{"type":"paper-changed","paper":"ruled-wide","revision":2}""")
        live.get().send("""{"type":"paper-changed","paper":"squared-small","revision":3}""")

        assertTrue("last arrival wins", awaitUntil { onMain { session.paper == Paper.SquaredSmall } })
        Thread.sleep(200)
        assertEquals(Paper.SquaredSmall, onMain { session.paper })

        session.disconnect()
    }

    /**
     * Individual `stroke-batch` messages arriving inside the replay window —
     * which is what a sibling device's live commit looks like while this
     * session is still catching up — must land on the canvas as one paint at
     * `synced`, not N. That stepwise reveal is the bug in #312.
     *
     * A `paper-changed` is sent *after* the batches and the channel is
     * ordered, so seeing its paper proves every batch has already been
     * handled: the emptiness asserted here is held-back ink, not ink that has
     * yet to arrive.
     */
    @Test
    fun batchesArrivingDuringReplayAreWithheldUntilSyncedThenPublishedInOneStep() {
        val socket = AtomicReference<WebSocket>()
        openPage(socket) { webSocket, type ->
            if (type == "subscribe") {
                repeat(REPLAY_STROKES) { index -> webSocket.send(replayBatch(index)) }
                webSocket.send("""{"type":"paper-changed","paper":"ruled-wide","revision":1}""")
            }
        }

        val session = openSession()

        assertTrue("replay delivered", awaitUntil { session.paper == Paper.RuledWide })
        assertEquals("not live until synced", false, session.canEdit)
        assertEquals("no ink painted mid-replay", 0, session.strokes.size)

        socket.get().send("""{"type":"synced","last_seq":$REPLAY_STROKES}""")

        assertTrue("whole page painted at synced", awaitUntil { session.strokes.size == REPLAY_STROKES })
        session.disconnect()
    }

    /**
     * What the server actually sends since #323: the whole replay in **one**
     * `page-replay` frame. N stored batches cost one message, and the page is
     * painted once — no `synced` follows, because the frame carries it.
     */
    @Test
    fun aCoalescedReplayFramePaintsTheWholePageInOneStep() {
        openPage { webSocket, type ->
            if (type == "subscribe") {
                webSocket.send(replayFrame(REPLAY_STROKES))
            }
        }

        val session = openSession()

        assertTrue(
            "whole page painted from one frame",
            awaitUntil { session.strokes.size == REPLAY_STROKES },
        )
        assertEquals(
            (0 until REPLAY_STROKES).map { "replay-stroke-$it" },
            session.strokes.map { it.id },
        )
        session.disconnect()
    }

    /** A tombstone inside the replay frame is applied in that same publish. */
    @Test
    fun replayAppliesItsOwnTombstonesBeforePublishing() {
        openPage { webSocket, type ->
            if (type == "subscribe") {
                webSocket.send(
                    replayFrame(
                        batchCount = 2,
                        tombstonedStrokeIds = listOf("replay-stroke-0"),
                    ),
                )
            }
        }

        val session = openSession()

        assertTrue("surviving stroke painted", awaitUntil { session.strokes.size == 1 })
        assertEquals("replay-stroke-1", session.strokes[0].id)
        session.disconnect()
    }

    /** `replay_failed` must show the ink that did arrive, not a blank page. */
    @Test
    fun failureDuringReplayPublishesWhatArrived() {
        openPage { webSocket, type ->
            if (type == "subscribe") {
                webSocket.send(replayBatch(0))
                webSocket.send(replayBatch(1))
                webSocket.send(
                    """{"type":"error","code":"replay_failed","message":"could not load page ink"}""",
                )
            }
        }

        val session = openSession()

        assertTrue("partial ink painted", awaitUntil { session.strokes.size == 2 })
        assertTrue("error surfaced", awaitUntil { session.statusBanner != null })
        session.disconnect()
    }

    /** Nor may a socket that drops before `synced` leave the page blank. */
    @Test
    fun socketCloseDuringReplayPublishesWhatArrived() {
        openPage { webSocket, type ->
            if (type == "subscribe") {
                webSocket.send(replayBatch(0))
                webSocket.send(replayBatch(1))
                webSocket.close(1000, "dropped mid-replay")
            }
        }

        val session = openSession()

        assertTrue("partial ink painted", awaitUntil { session.strokes.size == 2 })
        session.disconnect()
    }

    /**
     * #279: the server closes a page subscriber that fell behind its fan-out
     * (1013 "lagged") and relies on the client to come back. The session must
     * reconnect on its own, resubscribe from the last `seq` it holds, and end up
     * with what the server has — here a batch, an erasure of ink it already
     * showed and a paper change, all of which it missed while lagging.
     */
    @Test
    fun reconnectsAfterServerCloseAndConvergesOnMissedInkErasureAndPaper() {
        val resubscribedFrom = AtomicReference<Long>()
        // First connection: one batch, then the server gives up on this socket.
        openPage { webSocket, type ->
            if (type == "subscribe") {
                webSocket.send(replayFrame(batchCount = 1))
                webSocket.close(1013, "lagged")
            }
        }
        // Second: what the server holds now — batches 2 and 3, batch 1's
        // stroke erased, and a different paper.
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: okhttp3.Response,
                        ) {
                            webSocket.send(
                                """{"type":"welcome","session_id":"me-again","last_seq":3,"paper":"ruled-wide"}""",
                            )
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val message = JSONObject(text)
                            when (message.getString("type")) {
                                "subscribe" -> {
                                    resubscribedFrom.set(message.getLong("from_seq"))
                                    val batches = listOf(1, 2).joinToString(",") { replayBatchBody(it) }
                                    webSocket.send(
                                        """{"type":"page-replay","page_id":"page_1","last_seq":3,""" +
                                            """"batches":[$batches],"tombstones":[{"revision":4,""" +
                                            """"client_mutation_id":"m1","stroke_ids":["replay-stroke-0"]}]}""",
                                    )
                                }
                            }
                        }
                    },
                ).build(),
        )

        val session = openSession()

        assertTrue(
            "converged on the server's ink",
            awaitUntil(timeoutMs = 10_000) {
                session.strokes.map { it.id } == listOf("replay-stroke-1", "replay-stroke-2")
            },
        )
        assertEquals("resubscribed from the last seq it held", 1L, resubscribedFrom.get())
        assertEquals("paper from the fresh welcome", Paper.RuledWide, session.paper)
        assertTrue("editing again after reconnecting", awaitUntil { session.canEdit })
        assertEquals("banner cleared", null, session.statusBanner)
        assertEquals("one reconnect, not a loop", 2, server.requestCount)

        session.disconnect()
    }

    /** A page the user left must not reconnect behind their back. */
    @Test
    fun doesNotReconnectAfterDisconnect() {
        openPage { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        val session = openSession()
        assertTrue("connected", awaitUntil { session.canEdit })

        session.disconnect()
        Thread.sleep(2_500)

        assertEquals("no second upgrade", 1, server.requestCount)
    }

    /**
     * The user leaves while a reconnect is scheduled: the pending reconnect is
     * cancelled, not merely made harmless when it fires.
     */
    @Test
    fun leavingWhileAReconnectIsPendingCancelsIt() {
        openPage { webSocket, type ->
            if (type == "subscribe") webSocket.close(1013, "lagged")
        }
        val session = openSession()
        assertTrue(
            "server close seen",
            awaitUntil { session.statusBanner == PageInkSession.DISCONNECTED },
        )

        // Within the 1 s backoff: a reconnect is pending right now.
        session.disconnect()
        Thread.sleep(2_500)

        assertEquals("the pending reconnect never opened a socket", 1, server.requestCount)
    }

    /**
     * #150: the server drops the socket. The banner says disconnected (not
     * "connecting", which reads as healthy) for the whole reconnect, carries
     * the technical cause, and clears only once the next socket welcomes.
     */
    @Test
    fun aDropShowsDisconnectedUntilTheNextWelcome() {
        openPage { webSocket, type ->
            if (type == "subscribe") webSocket.close(1013, "lagged")
        }
        val reconnected = CountDownLatch(1)
        openPage { _, type -> if (type == "subscribe") reconnected.countDown() }

        val session = openSession()
        assertTrue(
            "disconnected shown",
            awaitUntil { session.status?.kind == PageStatusKind.Disconnected },
        )
        assertEquals(PageInkSession.DISCONNECTED, session.statusBanner)
        assertTrue("cause given", session.status?.detail?.isNotBlank() == true)
        session.commitStroke(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))))
        assertEquals("ink is kept, not refused, while disconnected (#390, #159)", 1, session.strokes.size)

        assertTrue("reconnected", reconnected.await(5, TimeUnit.SECONDS))
        assertTrue("banner cleared by the welcome", awaitUntil { session.status == null })
        session.disconnect()
    }

    /**
     * #150: a 401 on the upgrade is a stale token, not a dead network — one
     * forced refresh, and the page reconnects at once with the new token.
     */
    @Test
    fun anUnauthorizedUpgradeRefreshesTheTokenAndReconnects() {
        server.enqueue(MockResponse.Builder().code(401).build())
        openPage { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }

        val session = openSession()

        assertTrue("connected with the refreshed token", awaitUntil { session.canEdit })
        assertEquals("no banner once live", null, session.status)
        assertEquals("one refused upgrade, one accepted", 2, server.requestCount)
        session.disconnect()
    }

    /**
     * #150 review: OIDC discovery throws when the identity provider is
     * unreachable. A refresh that cannot run must end in the session-expired
     * state, not escape the page's coroutine and crash the app.
     */
    @Test
    fun aRefreshThatThrowsEndsInSessionExpiredRatherThanACrash() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val throwingAuth =
            object : AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore) {
                override suspend fun refreshAccessTokenIfNeeded(force: Boolean): Boolean =
                    throw java.io.IOException("identity provider unreachable")
            }
        val client = OkHttpApiClient(server.url("/").toString().removeSuffix("/"), tokenStore, throwingAuth)
        server.enqueue(MockResponse.Builder().code(401).build())
        try {
            val session = PageInkSession(client, "page_1", CoroutineScope(Dispatchers.Main), sync = localSync())
            session.connect()

            assertTrue(
                "session expired shown",
                awaitUntil { session.status?.kind == PageStatusKind.SessionExpired },
            )
            session.commitStroke(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))))
            assertEquals("editing carries on (#159)", 1, session.strokes.size)
            session.disconnect()
        } finally {
            client.shutdown()
        }
    }

    /**
     * #651: a 401 that is still a 401 with a freshly refreshed token is not
     * the session's fault — a captive portal or a proxy answers like that —
     * so it is a connection failure like any other: nothing asks for a
     * sign-in, the page keeps taking ink, and the channel tries again on the
     * backoff (refreshing first) until the server lets it in.
     */
    @Test
    fun aRefusalThatOutlastsARefreshIsRetriedAndNeverAsksForSignIn() {
        // Refused, refreshed, refused again; then, a backoff later, the same.
        repeat(4) { server.enqueue(MockResponse.Builder().code(401).build()) }
        val commits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = commits)
        val status = SyncStatus(LocalStore.shared(context()))
        val session =
            PageInkSession(
                apiClient,
                "page_1",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(LocalStore.shared(context()), status),
            )
        onMain { session.connect() }

        assertTrue("offline, as for any failure", awaitUntil { session.status?.kind == PageStatusKind.Disconnected })
        assertEquals("HTTP 401", onMain { status.problem?.errorClass })
        onMain { session.commitStroke(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)))) }
        assertEquals("editing carries on", 1, session.strokes.size)

        assertTrue("in once the server lets it", awaitUntil(timeoutMs = 15_000) { session.canEdit && session.pendingBatchCount == 0 })
        assertEquals("the stroke drawn meanwhile was stored", 1, commits.size)
        assertEquals("never a sign-in", false, onMain { status.signInNeeded })
        assertEquals("four refusals, then the page", 5, server.requestCount)
        session.disconnect()
    }

    /**
     * #279 review: a batch in flight when the server drops the socket, and which
     * the server never stored, is re-committed on the next socket once it has
     * caught up — under the same `client_batch_id`, so a server that had stored it
     * would only re-echo it — and local state ends equal to the server's.
     */
    @Test
    fun anUnacknowledgedBatchIsRecommittedAfterReconnectAndConverges() {
        val firstCommit = AtomicReference<JSONObject>()
        openPage { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        dropOnCommit(firstCommit)
        val recommits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = recommits)

        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })
        val stroke = Stroke(points = listOf(StrokePoint(10.0, 20.0, 0), StrokePoint(30.0, 25.0, 16)))
        session.commitStroke(stroke)

        assertTrue("re-committed on the new socket", awaitUntil(timeoutMs = 10_000) { recommits.size == 1 })
        assertTrue("confirmed by the echo", awaitUntil { session.pendingBatchCount == 0 })
        assertEquals(
            "same client_batch_id, so the server can dedupe",
            firstCommit.get().getString("client_batch_id"),
            recommits[0].getString("client_batch_id"),
        )
        assertEquals("local ink equals the server's", listOf(stroke.id), session.strokes.map { it.id })
        Thread.sleep(300)
        assertEquals("sent exactly once more", 1, recommits.size)

        session.disconnect()
    }

    /**
     * The other half: the server *did* store the batch before the socket
     * dropped, so the reconnect's replay confirms it and nothing is re-sent.
     */
    @Test
    fun aBatchTheServerStoredIsConfirmedByTheReplayAndNotResent() {
        val stored = AtomicReference<JSONObject>()
        openPage { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        dropOnCommit(stored)
        val recommits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = stored, commits = recommits)

        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })
        val stroke = Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)))
        session.commitStroke(stroke)

        assertTrue(
            "confirmed by the replay",
            awaitUntil(timeoutMs = 10_000) { session.pendingBatchCount == 0 && session.canEdit },
        )
        Thread.sleep(300)
        assertEquals("nothing re-sent", 0, recommits.size)
        assertEquals("local ink equals the server's", listOf(stroke.id), session.strokes.map { it.id })

        session.disconnect()
    }

    /**
     * #159, acceptance 1 and 3 at the session level: a stroke accepted while
     * the server is down outlives its session. The next session — a restarted
     * app opens a new one — draws it from the device's copy before any answer,
     * sends it once, and after the echo a third session sends nothing.
     */
    @Test
    fun aStrokeKeptByOneSessionIsSentOnceByTheNextAndNeverAgain() {
        server.enqueue(MockResponse(code = 503))
        val first = openSession()
        assertTrue("offline", awaitUntil { first.status?.kind == PageStatusKind.Disconnected })
        val stroke = Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)))
        first.commitStroke(stroke)
        first.disconnect()
        assertEquals(
            "owed",
            1,
            LocalStore
                .shared(context())
                .outbox.read
                .unsyncedCount(),
        )

        val commits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = commits)
        val second = openSession()
        assertEquals("drawn from the device's copy at once", listOf(stroke.id), second.strokes.map { it.id })
        assertTrue("acknowledged", awaitUntil(timeoutMs = 10_000) { onMain { second.pendingBatchCount == 0 && second.canEdit } })
        assertEquals("sent once", 1, commits.size)
        assertTrue(
            "nothing owed",
            awaitNothingOwed(),
        )
        second.disconnect()

        val again = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = AtomicReference(commits.single()), commits = again)
        val third = openSession()
        assertTrue("caught up", awaitUntil { third.canEdit })
        Thread.sleep(300)
        assertEquals("nothing sent again", 0, again.size)
        assertEquals("drawn once", listOf(stroke.id), third.strokes.map { it.id })
        third.disconnect()
    }

    /**
     * #159 review: `replay_failed` leaves the socket open but never caught up.
     * The session starts over on a new socket, which replays from its cursor
     * and goes live — it does not sit "retrying" forever.
     */
    @Test
    fun aReplayFailureStartsOverOnANewSocket() {
        openPage { webSocket, type ->
            if (type == "subscribe") {
                webSocket.send("""{"type":"error","code":"replay_failed","message":"could not load the page"}""")
            }
        }
        openPage { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }

        val session = openSession()

        assertTrue("live on the next socket", awaitUntil(timeoutMs = 10_000) { session.canEdit && session.status == null })
        assertEquals("two upgrades", 2, server.requestCount)
        session.disconnect()
    }

    /**
     * #651: an upgrade refused with any status is a connection failure, never
     * a verdict on the page — with the server down a proxy answers 404, and
     * off the VPN it answers 403. What the page owes stays owed and drawn,
     * the channel reconnects, and the edit lands once the server answers.
     * The statuses that used to end the page for good are all here.
     */
    @Test
    fun anUpgradeRefusedWithAnyStatusIsRetriedUntilTheEditLands() {
        for (code in listOf(302, 400, 403, 404, 409, 410, 500, 503)) {
            val pageId = "page_http_$code"
            val store = LocalStore.shared(context())
            val stroke = Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)))
            store.outbox.enqueue(pageId, Edit.Batch("batch_owed_$code", listOf(stroke)))
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(code)
                    .addHeader("Location", "http://127.0.0.1:9/portal")
                    .build(),
            )
            val commits = CopyOnWriteArrayList<JSONObject>()
            enqueueEchoingPage(stored = null, commits = commits)
            val status = SyncStatus(store)
            val session = PageInkSession(apiClient, pageId, CoroutineScope(Dispatchers.Main), sync = SessionSync(store, status))
            onMain { session.connect() }

            assertTrue("$code: offline", awaitUntil { session.status?.kind == PageStatusKind.Disconnected })
            assertEquals("$code: named for the diagnostics", "HTTP $code", onMain { status.problem?.errorClass })
            assertEquals("$code: kept and drawn", listOf(stroke.id), session.strokes.map { it.id })
            assertEquals(
                "$code: still owed",
                listOf(OpState.Pending),
                store.outbox.read
                    .forPage(pageId)
                    .map { it.state },
            )
            assertEquals(
                "$code: only a 410 is offered as a new page",
                code == 410,
                onMain {
                    status.gonePages.map { it.pageId } ==
                        listOf(pageId)
                },
            )

            assertTrue(
                "$code: lands once the server answers",
                awaitUntil(timeoutMs = 10_000) {
                    session.canEdit &&
                        session.pendingBatchCount == 0
                },
            )
            assertEquals("$code: sent once", listOf("batch_owed_$code"), commits.map { it.getString("client_batch_id") })
            assertEquals("$code: reachable again", null, onMain { status.problem })
            assertTrue("$code: no longer offered", onMain { status.gonePages.isEmpty() })
            session.disconnect()
        }
    }

    /**
     * #651 review: a page made on this device and still waiting for its
     * create has no channel yet. A returning network must not open one — the
     * server does not hold the page, so the upgrade could only be refused,
     * reported as a failure and retried behind the create. Nothing is asked
     * of the server until the create lands, and then exactly one channel opens.
     */
    @Test
    fun aReturningNetworkDoesNotOpenAPageStillWaitingForItsCreate() {
        val createPending = AtomicBoolean(true)
        val store = LocalStore.shared(context())
        val status = SyncStatus(store)
        val commits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = commits)
        val session =
            PageInkSession(
                apiClient,
                "page_1",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, status, createPending = { createPending.get() }),
            )
        onMain { session.connect() }
        assertEquals(PageInkSession.WAITING_FOR_CREATE, onMain { session.statusBanner })

        onMain { session.retryNow() }
        // Long enough for an upgrade to have been sent, had one been coming.
        Thread.sleep(1_500)

        assertEquals("nothing asked of the server", 0, server.requestCount)
        assertEquals("and no failure reported", null, onMain { status.problem })

        createPending.set(false)
        onMain { session.createAcknowledged() }
        assertTrue("live once the create landed", awaitUntil { session.canEdit })
        // Longer than the first backoff step: no second channel follows.
        Thread.sleep(1_500)
        assertEquals("one channel, and only one", 1, server.requestCount)
        session.disconnect()
    }

    /**
     * #665: drawing offline costs the same per stroke as drawing online. A
     * stroke kept for sync used to read the page's whole outbox back — every
     * owed entry's payload parsed, on the main thread, between one stroke and
     * the next — so each stroke drawn offline cost more than the one before
     * and the nib fell behind the pen. Keeping a stroke now reads nothing
     * back, however much the page owes.
     */
    @Test
    fun drawingOfflineNeverReadsTheOutboxBackHoweverMuchThePageOwes() {
        val store = LocalStore.inMemory(context())
        val status = SyncStatus(store)
        // The reported session: a page made offline, its create still owed.
        val session =
            PageInkSession(
                apiClient,
                "page_offline",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, status, createPending = { true }),
            )
        onMain { session.connect() }
        val strokes = (0 until OFFLINE_STROKES).map { offlineStroke(it) }
        val readBefore = store.outbox.read.entriesRead

        onMain { strokes.forEach(session::commitStroke) }

        assertEquals("no entry read back while drawing", readBefore, store.outbox.read.entriesRead)
        assertEquals("every stroke drawn", strokes.map { it.id }, onMain { session.strokes.map { it.id } })
        assertEquals("every stroke owed", OFFLINE_STROKES, onMain { session.unsentStrokeCount })
        assertEquals(
            "every stroke kept in the outbox, in order",
            strokes.map { it.id },
            store.outbox.read
                .forPage("page_offline")
                .flatMap { op -> op.strokes.map { it.id } },
        )
        assertEquals("nothing asked of the server", 0, server.requestCount)
        onMain { session.disconnect() }
    }

    /**
     * #666: the sync engine's session for a page — no screen, nothing drawn —
     * leaves the page's confirmed ink in the store. It used to read every
     * stroke back, on the main thread, for the page the user had just left,
     * so closing a full page froze the library as it came up. It still knows
     * what the page owes; the session with a screen still draws everything.
     */
    @Test
    fun aSessionWithNoScreenReadsNoneOfThePagesInk() {
        val store = LocalStore.inMemory(context())
        repeat(REPLAY_STROKES) { index ->
            store.ink.confirmBatch("page_dense", ConfirmedBatch(index + 1L, "batch_$index", listOf(offlineStroke(index))))
        }
        store.outbox.enqueue("page_dense", Edit.Batch("batch_owed", listOf(offlineStroke(REPLAY_STROKES))))
        val readBefore = store.ink.strokesRead
        val scope = CoroutineScope(Dispatchers.Main)

        val background =
            PageInkSession(apiClient, "page_dense", scope, sync = SessionSync(store, headless = true, createPending = { true }))
        onMain { background.connect() }

        assertEquals("no confirmed stroke read", readBefore, store.ink.strokesRead)
        assertEquals("what the page owes is known", 1, onMain { background.unsentStrokeCount })
        onMain { background.disconnect() }

        val open = PageInkSession(apiClient, "page_dense", scope, sync = SessionSync(store, createPending = { true }))
        onMain { open.connect() }

        assertEquals("the open page draws all of it", REPLAY_STROKES + 1, onMain { open.strokes.size })
        assertEquals("having read it", readBefore + REPLAY_STROKES, store.ink.strokesRead)
        onMain { open.disconnect() }
    }

    /**
     * #665: once the channel catches up, a backlog drawn offline is sent in
     * the order it was drawn and marked sent in one durable write. One write
     * per entry was one sync to storage each, on the main thread — hundreds
     * after a long offline session, freezing the page as the server returned.
     */
    @Test
    fun aBacklogDrawnOfflineIsMarkedSentInOneWriteWhenTheChannelCatchesUp() {
        val store = LocalStore.inMemory(context())
        val createPending = AtomicBoolean(true)
        val commits = CopyOnWriteArrayList<JSONObject>()
        // Takes every commit and echoes none, so no confirmation writes to
        // the store while the backlog goes out.
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                                "commit-batch" -> commits += message
                            }
                        }
                    },
                ).build(),
        )
        val session =
            PageInkSession(
                apiClient,
                "page_backlog",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, SyncStatus(store), createPending = { createPending.get() }),
            )
        onMain { session.connect() }
        val strokes = (0 until OFFLINE_STROKES).map { offlineStroke(it) }
        onMain { strokes.forEach(session::commitStroke) }
        val writesBefore = store.changes.value

        createPending.set(false)
        onMain { session.createAcknowledged() }

        assertTrue("the backlog goes out", awaitUntil(timeoutMs = 10_000) { commits.size == OFFLINE_STROKES })
        assertEquals(
            "in the order it was drawn",
            strokes.map { it.id },
            commits.map { it.getJSONArray("strokes").getJSONObject(0).getString("id") },
        )
        assertTrue(
            "every entry marked sent",
            awaitUntil {
                store.outbox.read
                    .forPage("page_backlog")
                    .all { it.state == OpState.Sent }
            },
        )
        // The welcome and the catch-up write too; one write per entry would
        // be at least one for each of them.
        val writes = store.changes.value - writesBefore
        assertTrue("one write for the backlog, not one per entry: $writes writes", writes < OFFLINE_STROKES)
        onMain { session.disconnect() }
    }

    /**
     * #670: the server answers a backlog with one echo per entry, all at
     * once. Each echo used to be confirmed in a write of its own, and the
     * sync time in another — two syncs to storage per entry on the main
     * thread, hundreds after a long offline session, which stalled the pen as
     * the page came online. Echoes that arrive together are now confirmed
     * together, and nothing about the outcome changes: every stroke is
     * confirmed once, in the order the server stored it.
     */
    @Test
    fun aBacklogsEchoesAreConfirmedTogetherNotInOneWriteEach() {
        val store = LocalStore.inMemory(context())
        val status = SyncStatus(store)
        val createPending = AtomicBoolean(true)
        val socket = AtomicReference<WebSocket>()
        val commits = CopyOnWriteArrayList<JSONObject>()
        // Takes every commit and holds its echo until the test asks, so the
        // writes counted below are the echoes' and nothing else's.
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: okhttp3.Response,
                        ) {
                            socket.set(webSocket)
                            webSocket.send("""{"type":"welcome","session_id":"me","last_seq":0}""")
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val message = JSONObject(text)
                            when (message.getString("type")) {
                                "subscribe" -> webSocket.send("""{"type":"synced","last_seq":0}""")
                                "commit-batch" -> commits += message
                            }
                        }
                    },
                ).build(),
        )
        val session =
            PageInkSession(
                apiClient,
                "page_echoes",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, status, createPending = { createPending.get() }),
            )
        onMain { session.connect() }
        val strokes = (0 until OFFLINE_STROKES).map { offlineStroke(it) }
        onMain { strokes.forEach(session::commitStroke) }
        createPending.set(false)
        onMain { session.createAcknowledged() }
        assertTrue("the backlog goes out", awaitUntil(timeoutMs = 10_000) { commits.size == OFFLINE_STROKES })
        assertTrue(
            "every entry marked sent",
            awaitUntil {
                store.outbox.read
                    .forPage("page_echoes")
                    .all { it.state == OpState.Sent }
            },
        )
        val writesBefore = store.changes.value

        commits.forEachIndexed { index, commit ->
            socket.get().send(
                JSONObject()
                    .put("type", "stroke-batch")
                    .put("seq", index + 1)
                    .put("client_batch_id", commit.getString("client_batch_id"))
                    .put("strokes", commit.getJSONArray("strokes"))
                    .toString(),
            )
        }

        assertTrue("every echo confirms its stroke", awaitUntil(timeoutMs = 10_000) { onMain { session.pendingBatchCount == 0 } })
        // One write per echo would be at least one for each of them, and was
        // two. A burst that straddles two batches is still only two writes.
        val writes = store.changes.value - writesBefore
        assertTrue("echoes confirmed together, not one write each: $writes writes", writes < OFFLINE_STROKES / 4)
        assertEquals("every stroke drawn once, in order", strokes.map { it.id }, onMain { session.strokes.map { it.id } })
        assertEquals(
            "every stroke held as confirmed ink, in server order",
            strokes.map { it.id },
            store.ink
                .load("page_echoes")
                .batches
                .flatMap { batch -> batch.strokes.map { it.id } },
        )
        assertEquals("nothing left owed", 0, store.outbox.read.unsyncedCount())
        assertEquals("the replay cursor at the last echo", OFFLINE_STROKES.toLong(), store.ink.load("page_echoes").lastSeq)
        assertTrue("the sync time recorded", onMain { status.lastSyncAt != null && status.pendingCount == 0 })
        onMain { session.disconnect() }
    }

    /**
     * #670: events wait a moment to be applied together, and a close does not
     * overtake them. An echo the server sent just before it dropped the
     * socket still confirms its stroke, so the stroke is not sent again.
     */
    @Test
    fun anEchoSentJustBeforeTheSocketClosesIsStillApplied() {
        val commits = CopyOnWriteArrayList<JSONObject>()
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                                    commits += message
                                    // Another device's ink first, so the echo
                                    // arrives right behind an applied batch
                                    // and waits for the next.
                                    webSocket.send(remoteBatch(seq = 1, id = "remote-1"))
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "stroke-batch")
                                            .put("seq", 2)
                                            .put("client_batch_id", message.getString("client_batch_id"))
                                            .put("strokes", message.getJSONArray("strokes"))
                                            .toString(),
                                    )
                                    webSocket.close(1013, "lagged")
                                }
                            }
                        }
                    },
                ).build(),
        )
        val recommits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = recommits)
        val session = onMain { openSession() }
        assertTrue("page channel caught up", awaitUntil { session.canEdit })
        val mine = offlineStroke(0)

        onMain { session.commitStroke(mine) }

        assertTrue("sent", awaitUntil { commits.size == 1 })
        assertTrue("disconnected", awaitUntil { onMain { session.status?.kind == PageStatusKind.Disconnected } })
        assertEquals("confirmed by the echo that came before the close", 0, onMain { session.pendingBatchCount })
        assertEquals("both strokes drawn", listOf("remote-1", mine.id), onMain { session.strokes.map { it.id } })
        assertTrue("live again on the next socket", awaitUntil(timeoutMs = 10_000) { onMain { session.canEdit } })
        // A resend at catch-up would reach the server ahead of anything drawn
        // after it, so the next stroke arriving alone shows there was none.
        val next = offlineStroke(1)
        onMain { session.commitStroke(next) }
        assertTrue("the next stroke goes out", awaitUntil { recommits.isNotEmpty() })
        assertEquals(
            "and the confirmed one was never sent again",
            listOf(next.id),
            recommits.map { it.getJSONArray("strokes").getJSONObject(0).getString("id") },
        )
        onMain { session.disconnect() }
    }

    /**
     * #670: within one burst, events still count in the order they arrived.
     * An echo followed straight away by an error code for a later edit leaves
     * the error showing — the app is not reported reachable by the older
     * echo after the newer refusal.
     */
    @Test
    fun anErrorCodeRightBehindAnEchoIsWhatIsLeftShowing() {
        val store = LocalStore.inMemory(context())
        val status = SyncStatus(store)
        val commits = CopyOnWriteArrayList<JSONObject>()
        val answered = CountDownLatch(1)
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                                    commits += message
                                    // The first commit waits; the second is
                                    // refused right behind the first's echo;
                                    // from then on every commit is stored.
                                    when (commits.size) {
                                        1 -> Unit
                                        2 -> {
                                            webSocket.send(echoOf(commits[0], seq = 1))
                                            webSocket.send(
                                                JSONObject()
                                                    .put("type", "error")
                                                    .put("code", "commit_failed")
                                                    .put("message", "could not persist strokes")
                                                    .put("client_mutation_id", message.getString("client_batch_id"))
                                                    .toString(),
                                            )
                                            answered.countDown()
                                        }
                                        else -> webSocket.send(echoOf(message, seq = commits.size))
                                    }
                                }
                            }
                        }
                    },
                ).build(),
        )
        val session = PageInkSession(apiClient, "page_burst", CoroutineScope(Dispatchers.Main), sync = SessionSync(store, status))
        onMain { session.connect() }
        assertTrue("page channel caught up", awaitUntil { onMain { session.canEdit } })
        onMain { session.commitStroke(offlineStroke(0)) }
        assertTrue("first stroke sent", awaitUntil { commits.size == 1 })

        // The main thread is held until both answers are in, so they are
        // applied as one burst.
        onMain {
            session.commitStroke(offlineStroke(1))
            answered.await(5, TimeUnit.SECONDS)
            Thread.sleep(200)
        }

        assertTrue("retrying the refused stroke", awaitUntil { onMain { session.status?.kind == PageStatusKind.Retrying } })
        assertEquals("the refusal is what the app reports", "commit_failed", onMain { status.problem?.errorClass })
        assertEquals("the echoed stroke is confirmed, the refused one owed", 1, onMain { session.pendingBatchCount })
        assertTrue(
            "and it recovers once the server takes the stroke",
            awaitUntil(timeoutMs = 10_000) {
                onMain { session.pendingBatchCount == 0 && session.status == null && status.problem == null }
            },
        )
        onMain { session.disconnect() }
    }

    private fun echoOf(
        commit: JSONObject,
        seq: Int,
    ): String =
        JSONObject()
            .put("type", "stroke-batch")
            .put("seq", seq)
            .put("client_batch_id", commit.getString("client_batch_id"))
            .put("strokes", commit.getJSONArray("strokes"))
            .toString()

    /**
     * #656: opening a channel closes whatever socket the session still holds.
     * Every reconnect path retires its socket first; connecting a session that
     * is already live is the one public way to reach the open with a socket
     * held. Without the guard the first channel stayed connected and
     * subscribed for the life of the process, beside the one replacing it.
     */
    @Test
    fun openingAChannelClosesTheSocketTheSessionStillHolds() {
        val firstClosedByClient = CountDownLatch(1)
        val firstCommits = CopyOnWriteArrayList<JSONObject>()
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
                                "commit-batch" -> firstCommits += message
                            }
                        }

                        // Only the app closes this socket: the server never does.
                        override fun onClosing(
                            webSocket: WebSocket,
                            code: Int,
                            reason: String,
                        ) {
                            firstClosedByClient.countDown()
                            webSocket.close(code, reason)
                        }
                    },
                ).build(),
        )
        val commits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = commits)
        val store = LocalStore.inMemory(context())
        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = SessionSync(store))
        onMain { session.connect() }
        assertTrue("first channel caught up", awaitUntil { session.canEdit })

        // Read in the same main-thread turn: the new channel's welcome cannot
        // have been handled yet.
        val liveAfterReconnect =
            onMain {
                session.connect()
                session.canEdit
            }
        assertFalse("not live until the new channel catches up", liveAfterReconnect)

        assertTrue("the first channel is closed, not left connected", firstClosedByClient.await(5, TimeUnit.SECONDS))
        assertTrue("the new channel caught up", awaitUntil { session.canEdit })
        onMain { session.commitStroke(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)))) }
        assertTrue("the stroke went on the new channel", awaitUntil { commits.size == 1 })
        assertTrue("and lands", awaitUntil { onMain { session.pendingBatchCount == 0 } })
        assertEquals("nothing went on the closed one", 0, firstCommits.size)
        assertEquals("two channels opened, one at a time", 2, server.requestCount)
        onMain { session.disconnect() }
    }

    /**
     * #656 review: the socket a new channel replaces takes its resend timer
     * with it. An error code on the held channel schedules a resend; were it
     * left running, it would wake before the new channel had caught up, find
     * the session not live, and take the new channel for a failed one —
     * retiring it and reconnecting a third time.
     */
    @Test
    fun openingAChannelStopsTheResendTimerOfTheSocketItReplaces() {
        val first = AtomicReference<WebSocket>()
        openPage(first) { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        // Catches up only after the held socket's resend would have woken
        // (its first backoff step is one second).
        openPage { webSocket, type ->
            if (type == "subscribe") {
                Thread {
                    Thread.sleep(SLOW_CATCH_UP_MS)
                    webSocket.send("""{"type":"synced","last_seq":0}""")
                }.start()
            }
        }
        val store = LocalStore.inMemory(context())
        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = SessionSync(store))
        onMain { session.connect() }
        assertTrue("first channel caught up", awaitUntil { session.canEdit })
        first.get().send("""{"type":"error","code":"commit_failed","message":"Commit rejected"}""")
        assertTrue("a resend is scheduled", awaitUntil { onMain { session.status?.kind == PageStatusKind.Retrying } })

        onMain { session.connect() }

        assertTrue("the new channel caught up", awaitUntil(timeoutMs = 10_000) { session.canEdit })
        // Past the resend's wake-up and a reconnect's first backoff step.
        Thread.sleep(1_500)
        assertTrue("still live", onMain { session.canEdit })
        assertEquals("nothing to report", null, onMain { session.status })
        assertEquals("the new channel was not taken for a failed one", 2, server.requestCount)
        onMain { session.disconnect() }
    }

    /**
     * #673, item 1: a backlog drawn offline goes out a few main-thread turns
     * at a time, not in one block as the page comes online — the main thread
     * is free while it is sent — and an edit made meanwhile is sent after
     * it, never ahead of older ink. The page is live once the backlog is out.
     */
    @Test
    fun aBacklogGoesOutAFewTurnsAtATimeAndAnEditMadeMeanwhileFollowsIt() {
        val store = LocalStore.inMemory(context())
        val owed = seedBacklog(store)
        val commits = CopyOnWriteArrayList<String>()
        val firstCommit = CountDownLatch(1)
        enqueueRecordingPage(commits) { _, _ -> firstCommit.countDown() }
        val session = PageInkSession(apiClient, "page_backlog", CoroutineScope(Dispatchers.Main), sync = SessionSync(store))
        onMain { session.connect() }
        assertTrue("the backlog starts going out", firstCommit.await(5, TimeUnit.SECONDS))

        // This turn runs while the backlog is still going out.
        val (unsent, liveMeanwhile) =
            onMain {
                val unsent =
                    store.outbox.read
                        .forPage("page_backlog")
                        .count { it.state == OpState.Pending }
                val live = session.canEdit
                session.commitStroke(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)), id = "drawn-meanwhile"))
                unsent to live
            }
        assertTrue("the main thread was free before the backlog was all out: $unsent unsent", unsent > 0)
        assertFalse("not live while the backlog goes out", liveMeanwhile)

        assertTrue("everything is sent", awaitUntil(timeoutMs = 20_000) { commits.size == BACKLOG_STROKES + 1 })
        assertEquals("in the order it was made", owed.map { it.id } + "drawn-meanwhile", commits.toList())
        assertTrue("live once the backlog is out", awaitUntil { onMain { session.canEdit } })
        onMain { session.commitStroke(Stroke(points = listOf(StrokePoint(3.0, 4.0, 0)), id = "drawn-live")) }
        assertTrue("and an edit goes out at once", awaitUntil { commits.lastOrNull() == "drawn-live" })
        onMain { session.disconnect() }
    }

    /**
     * #673 review: an error code part-way through the backlog falls due for
     * its resend while the backlog is still going out. The send starts over
     * from the beginning on the same channel — it is caught up, not a
     * channel that never was — and the page goes live once it is out.
     */
    @Test
    fun aResendThatFallsDueWhileTheBacklogGoesOutStartsItOverOnTheSameChannel() {
        val store = LocalStore.inMemory(context())
        val owed = seedBacklog(store)
        val commits = CopyOnWriteArrayList<String>()
        enqueueRecordingPage(commits) { webSocket, index ->
            if (index == 0) {
                webSocket.send("""{"type":"error","code":"commit_failed","message":"could not persist strokes"}""")
            }
        }
        // No wait before a resend: it falls due a turn after the error,
        // with most of the backlog still to go.
        val session =
            PageInkSession(
                apiClient,
                "page_backlog",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, resendDelayMs = { 0L }),
            )
        onMain { session.connect() }

        assertTrue(
            "live once the backlog is out",
            awaitUntil(timeoutMs = 20_000) { commits.lastOrNull() == owed.last().id && onMain { session.canEdit } },
        )
        val restartedAt = commits.lastIndexOf(owed.first().id)
        assertTrue(
            "started over before the first pass was done",
            restartedAt in 1 until commits.indexOf(owed.last().id),
        )
        assertEquals("then sent whole, in order", owed.map { it.id }, commits.subList(restartedAt, commits.size).toList())
        assertEquals("on the same channel", 1, server.requestCount)
        onMain { session.disconnect() }
    }

    /**
     * #673 review: a channel that drops part-way through the backlog takes
     * the rest of the send with it — nothing more goes out on it — and the
     * next channel sends the whole backlog, in order, and goes live.
     */
    @Test
    fun aBacklogCutShortByADroppedChannelGoesOutWholeOnTheNextOne() {
        val store = LocalStore.inMemory(context())
        val owed = seedBacklog(store)
        val dropped = CopyOnWriteArrayList<String>()
        enqueueRecordingPage(dropped) { webSocket, index -> if (index == 0) webSocket.cancel() }
        val commits = CopyOnWriteArrayList<String>()
        enqueueRecordingPage(commits)
        val session = PageInkSession(apiClient, "page_backlog", CoroutineScope(Dispatchers.Main), sync = SessionSync(store))
        onMain { session.connect() }

        assertTrue("the channel dropped", awaitUntil { onMain { session.status?.kind == PageStatusKind.Disconnected } })
        val unsent =
            onMain {
                store.outbox.read
                    .forPage("page_backlog")
                    .count { it.state == OpState.Pending }
            }
        assertTrue("the send stopped with the channel: $unsent unsent", unsent > 0)

        assertTrue(
            "live on the next channel once the backlog is out",
            awaitUntil(timeoutMs = 20_000) { commits.size == BACKLOG_STROKES && onMain { session.canEdit } },
        )
        assertEquals("the whole backlog, in order", owed.map { it.id }, commits.toList())
        assertEquals("two channels", 2, server.requestCount)
        onMain { session.disconnect() }
    }

    // [BACKLOG_STROKES] strokes owed to `page_backlog`, as if drawn offline.
    private fun seedBacklog(store: LocalStore): List<Stroke> {
        val owed = (0 until BACKLOG_STROKES).map { offlineStroke(it).copy(id = "owed-$it") }
        store.transaction {
            owed.forEach { stroke ->
                store.outbox.enqueue("page_backlog", Edit.Batch("batch_${stroke.id}", listOf(stroke)))
            }
        }
        return owed
    }

    // A page channel that welcomes, has nothing to replay, and records the
    // stroke id of every commit, unanswered; [onCommit] is then told the
    // commit's index.
    private fun enqueueRecordingPage(
        commits: MutableList<String>,
        onCommit: (WebSocket, Int) -> Unit = { _, _ -> },
    ) {
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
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
                                    commits += message.getJSONArray("strokes").getJSONObject(0).getString("id")
                                    onCommit(webSocket, commits.size - 1)
                                }
                            }
                        }
                    },
                ).build(),
        )
    }

    /**
     * #673, item 2: a headless session tells the sync engine whether it
     * caught up, rather than leaving the engine to read the screen's
     * `canEdit` when told. Caught up with nothing owed is `true`; an error
     * code on the channel, or no token to connect with, is `false`.
     */
    @Test
    fun aHeadlessSessionSaysWhetherItCaughtUpWhenItIsDone() {
        val store = LocalStore.inMemory(context())
        val socket = AtomicReference<WebSocket>()
        openPage(socket) { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        val outcomes = CopyOnWriteArrayList<Boolean>()
        val session =
            PageInkSession(
                apiClient,
                "page_1",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, headless = true, onIdle = { outcomes += it }),
            )
        onMain { session.connect() }
        assertTrue("caught up: told so", awaitUntil { outcomes.toList() == listOf(true) })

        socket.get().send("""{"type":"error","code":"commit_failed","message":"Commit rejected"}""")
        assertTrue("failed: told so", awaitUntil { outcomes.toList() == listOf(true, false) })
        onMain { session.disconnect() }

        tokenStore.clear()
        val signedOut = CopyOnWriteArrayList<Boolean>()
        val noToken =
            PageInkSession(
                apiClient,
                "page_2",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, headless = true, onIdle = { signedOut += it }),
            )
        onMain { noToken.connect() }
        assertEquals("no token to connect with: not caught up", listOf(false), signedOut.toList())
        onMain { noToken.disconnect() }
    }

    /**
     * #673, item 3: a disconnect stops listening. Events the socket had
     * already delivered, waiting to be applied, are dropped with it — the
     * page that was left is not written to afterwards.
     */
    @Test
    fun eventsWaitingWhenThePageIsLeftAreNotApplied() {
        val store = LocalStore.inMemory(context())
        val socket = AtomicReference<WebSocket>()
        openPage(socket) { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = SessionSync(store))
        onMain { session.connect() }
        assertTrue("page channel caught up", awaitUntil { onMain { session.canEdit } })

        // Holding the main thread while a stroke arrives queues it for the
        // next turn: applied once the thread is let go.
        onMain {
            socket.get().send(remoteBatch(seq = 1, id = "first"))
            Thread.sleep(200)
        }
        assertTrue("an event that waited is applied", awaitUntil { onMain { session.strokes.map { it.id } == listOf("first") } })

        // The same, with the page left in the turn it was waiting for.
        onMain {
            socket.get().send(remoteBatch(seq = 2, id = "late"))
            Thread.sleep(200)
            session.disconnect()
        }
        Thread.sleep(300)

        assertEquals("not drawn", listOf("first"), onMain { session.strokes.map { it.id } })
        assertEquals(
            "not written to the store",
            listOf("first"),
            store.ink
                .load("page_1")
                .batches
                .flatMap { batch -> batch.strokes.map { it.id } },
        )
    }

    /**
     * #673, item 4: an event in a burst that retires the socket — a headless
     * session standing down on an error code — ends the burst for that
     * socket. What the socket sent after the error is not applied.
     */
    @Test
    fun aSocketRetiredPartWayThroughABurstIsNotListenedToForTheRest() {
        val store = LocalStore.inMemory(context())
        val socket = AtomicReference<WebSocket>()
        openPage(socket) { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        val outcomes = CopyOnWriteArrayList<Boolean>()
        val session =
            PageInkSession(
                apiClient,
                "page_1",
                CoroutineScope(Dispatchers.Main),
                sync = SessionSync(store, headless = true, onIdle = { outcomes += it }),
            )
        onMain { session.connect() }
        assertTrue("caught up", awaitUntil { outcomes.toList() == listOf(true) })

        // Both arrive while the main thread is held: one burst.
        onMain {
            socket.get().send("""{"type":"error","code":"commit_failed","message":"Commit rejected"}""")
            socket.get().send(remoteBatch(seq = 1, id = "after-the-error"))
            Thread.sleep(200)
        }
        // Told at the end of the burst, so the burst has been applied.
        assertTrue("stood down on the error", awaitUntil { outcomes.toList() == listOf(true, false) })

        assertEquals("what came after it is not stored", emptyList<Any>(), store.ink.load("page_1").batches)
        assertEquals("nor moves the replay cursor", 0L, store.ink.load("page_1").lastSeq)
        onMain { session.disconnect() }
    }

    // A pen stroke of a realistic length, distinct per [index].
    private fun offlineStroke(index: Int): Stroke =
        Stroke(
            points =
                (0 until OFFLINE_STROKE_POINTS).map { point ->
                    StrokePoint(index * 10.0 + point, 20.0 + point % 7, point * 8L, pressure = 0.5)
                },
        )

    /**
     * #651, acceptance 5: an install the bug left with `rejected` outbox
     * entries comes up, after the store's upgrade, with them pending — and
     * they replay by themselves, exactly once, with nothing lost.
     */
    @Test
    fun entriesAnOlderVersionParkedAsRejectedReplayAfterTheUpgrade() {
        val name = "sovereign-notes-rejected-v1.db"
        context().deleteDatabase(name)
        val stroke = Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)), id = "stuck-stroke")
        seedVersionOneOutbox(context(), name, "page_1", "batch_stuck", stroke)
        val commits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = commits)
        try {
            val upgraded = LocalStore(context(), name)
            val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = SessionSync(upgraded))
            onMain { session.connect() }

            assertEquals("drawn from the start", listOf("stuck-stroke"), onMain { session.strokes.map { it.id } })
            assertTrue(
                "replayed with no user action",
                awaitUntil(timeoutMs = 10_000) { onMain { session.canEdit && session.pendingBatchCount == 0 } },
            )
            assertEquals("sent once, under its own id", listOf("batch_stuck"), commits.map { it.getString("client_batch_id") })
            assertTrue("nothing owed", awaitUntil(timeoutMs = 10_000) { onMain { upgraded.outbox.read.unsyncedCount() == 0 } })
            assertEquals("the stroke is the page's confirmed ink", listOf("stuck-stroke"), onMain { session.strokes.map { it.id } })
            session.disconnect()
        } finally {
            context().deleteDatabase(name)
        }
    }

    /**
     * #159: the server never echoes an add whose every stroke is erased
     * (delete wins). A batch this device still owes whose stroke another
     * device erased meanwhile is settled by the replayed tombstone, not
     * re-sent forever.
     */
    @Test
    fun anOwedBatchWhoseStrokesWereErasedElsewhereIsSettledByTheTombstone() {
        val stroke = Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)), id = "erased-elsewhere")
        LocalStore.shared(context()).outbox.enqueue("page_1", Edit.Batch("batch_owed", listOf(stroke)))
        openPage { webSocket, type ->
            if (type == "subscribe") {
                webSocket.send(
                    """{"type":"page-replay","page_id":"page_1","last_seq":0,"batches":[],""" +
                        """"tombstones":[{"revision":3,"client_mutation_id":"other-device-erase","stroke_ids":["erased-elsewhere"]}]}""",
                )
            }
        }

        val session = openSession()

        assertTrue("settled", awaitUntil { onMain { session.canEdit && session.pendingBatchCount == 0 } })
        assertEquals("not drawn", emptyList<String>(), session.strokes.map { it.id })
        assertTrue(
            "nothing owed",
            awaitNothingOwed(),
        )
        session.disconnect()
    }

    /**
     * #390: strokes drawn while the socket is down are held, then sent in the
     * order they were drawn once the next socket has caught up — once each.
     */
    @Test
    fun strokesDrawnWhileDisconnectedAreSentInOrderOnceTheNextSocketCatchesUp() {
        val first = AtomicReference<WebSocket>()
        openPage(first) { webSocket, type ->
            if (type == "subscribe") webSocket.send("""{"type":"synced","last_seq":0}""")
        }
        val commits = CopyOnWriteArrayList<JSONObject>()
        enqueueEchoingPage(stored = null, commits = commits)

        val session = openSession()
        assertTrue("page channel caught up", awaitUntil { session.canEdit })
        first.get().close(1013, "lagged")
        assertTrue("disconnected", awaitUntil { !session.canEdit })

        val strokes =
            listOf(
                Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))),
                Stroke(points = listOf(StrokePoint(3.0, 4.0, 0))),
            )
        onMain { strokes.forEach(session::commitStroke) }
        assertEquals("held strokes are drawn", strokes.map { it.id }, onMain { session.strokes.map { it.id } })

        assertTrue("both sent on the new socket", awaitUntil(timeoutMs = 10_000) { commits.size == 2 })
        assertEquals(
            "in the order they were drawn",
            strokes.map { it.id },
            commits.map { it.getJSONArray("strokes").getJSONObject(0).getString("id") },
        )
        assertTrue("confirmed by the echoes", awaitUntil { onMain { session.pendingBatchCount == 0 } })
        Thread.sleep(300)
        assertEquals("each sent once", 2, commits.size)
        assertEquals(strokes.map { it.id }, onMain { session.strokes.map { it.id } })

        session.disconnect()
    }

    /**
     * Makes the *first* enqueued page drop its socket (1013) on the first
     * `commit-batch`, recording the commit — the in-flight batch a lagged or
     * failed connection leaves unacknowledged. MockWebServer serves responses
     * in order, so this wraps the page [openPage] just enqueued.
     */
    private fun dropOnCommit(commit: AtomicReference<JSONObject>) {
        droppingCommit = commit
    }

    // Read by [openPage]'s listener: when set, a `commit-batch` is recorded and
    // answered by closing the socket instead of by the test's handler.
    private var droppingCommit: AtomicReference<JSONObject>? = null

    /**
     * A page that replays [stored] (a commit the server kept) as seq 1 when
     * given, and echoes every commit it receives into
     * [commits] — the server the session reconnects to.
     */
    private fun enqueueEchoingPage(
        stored: AtomicReference<JSONObject>?,
        commits: MutableList<JSONObject>,
    ) {
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: okhttp3.Response,
                        ) {
                            val head = if (stored?.get() != null) 1 else 0
                            webSocket.send("""{"type":"welcome","session_id":"me-again","last_seq":$head}""")
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val message = JSONObject(text)
                            when (message.getString("type")) {
                                "subscribe" -> {
                                    val kept = stored?.get()
                                    val batches =
                                        if (kept == null) {
                                            ""
                                        } else {
                                            JSONObject()
                                                .put("seq", 1)
                                                .put("client_batch_id", kept.getString("client_batch_id"))
                                                .put("strokes", kept.getJSONArray("strokes"))
                                                .toString()
                                        }
                                    val head = if (kept == null) 0 else 1
                                    webSocket.send(
                                        """{"type":"page-replay","page_id":"page_1","last_seq":$head,""" +
                                            """"batches":[$batches],"tombstones":[]}""",
                                    )
                                }
                                "commit-batch" -> {
                                    commits += message
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "stroke-batch")
                                            .put("seq", 1)
                                            .put("client_batch_id", message.getString("client_batch_id"))
                                            .put("strokes", message.getJSONArray("strokes"))
                                            .toString(),
                                    )
                                }
                            }
                        }
                    },
                ).build(),
        )
    }

    private fun context() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun localSync(): SessionSync = SessionSync(LocalStore.shared(context()))

    private fun openSession(): PageInkSession {
        val session = PageInkSession(apiClient, "page_1", CoroutineScope(Dispatchers.Main), sync = localSync())
        session.connect()
        return session
    }

    /**
     * Enqueue a page channel that welcomes and delegates every client message
     * to [onMessage]. Nothing is answered on its own: a test that wants the
     * page live replies to `subscribe` itself.
     */
    private fun openPage(
        socket: AtomicReference<WebSocket>? = null,
        onMessage: (WebSocket, String) -> Unit,
    ) {
        server.enqueue(
            MockResponse
                .Builder()
                .webSocketUpgrade(
                    object : AnsweringCloses() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: okhttp3.Response,
                        ) {
                            socket?.set(webSocket)
                            webSocket.send("""{"type":"welcome","session_id":"me","last_seq":0}""")
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val type = JSONObject(text).getString("type")
                            val dropping = droppingCommit
                            if (type == "commit-batch" && dropping != null) {
                                dropping.set(JSONObject(text))
                                webSocket.close(1013, "lagged")
                                return
                            }
                            val echoing = echoingCommits
                            if (type == "commit-batch" && echoing != null) {
                                val commit = JSONObject(text)
                                webSocket.send(
                                    JSONObject()
                                        .put("type", "stroke-batch")
                                        .put("seq", 2)
                                        .put("client_batch_id", commit.getString("client_batch_id"))
                                        .put("strokes", commit.getJSONArray("strokes"))
                                        .toString(),
                                )
                                // Recorded once the echo is queued, so a test
                                // that waits on it sends its next frame after.
                                echoing += commit
                            }
                            onMessage(webSocket, type)
                        }
                    },
                ).build(),
        )
    }

    /**
     * Echo every `commit-batch` that reaches the page from now on as the
     * server would, at seq 2 — between the other device's batches at 1 and 3.
     */
    private fun echoCommits(commits: MutableList<JSONObject>) {
        echoingCommits = commits
    }

    // Read by [openPage]'s listener: when set, a `commit-batch` is recorded and
    // echoed at seq 2 before the test's own handler runs.
    private var echoingCommits: MutableList<JSONObject>? = null

    /** Another device's stroke as the server fans it out. */
    private fun remoteBatch(
        seq: Int,
        id: String,
    ): String =
        """{"type":"stroke-batch","seq":$seq,"client_batch_id":"remote-batch-$seq","strokes":[{"id":"$id",""" +
            """"style":{"tool_kind":"solid_round","style_version":2,"parameters":{"color":"#1565C0",""" +
            """"width":4.0,"cap_style":"round","join_style":"round"}},"points":[{"x":$seq.0,"y":9.0,"t":0}]}]}"""

    /** One stored batch as its own `stroke-batch` frame. */
    private fun replayBatch(index: Int): String = """{"type":"stroke-batch",${batchFields(index)}}"""

    /** The same batch as an element of a `page-replay` frame's `batches`. */
    private fun replayBatchBody(index: Int): String = """{${batchFields(index)}}"""

    private fun batchFields(index: Int): String =
        """
        "seq": ${index + 1},
        "client_batch_id": "replay-$index",
        "strokes": [{
          "id": "replay-stroke-$index",
          "style": {
            "tool_kind": "solid_round",
            "style_version": 2,
            "parameters": {
              "color": "#006400",
              "width": 4.0,
              "cap_style": "round",
              "join_style": "round"
            }
          },
          "points": [{"x": ${index * 10}.0, "y": 2.0, "t": 0}]
        }]
        """.trimIndent()

    /**
     * One coalesced `page-replay` frame carrying [batchCount] stored batches
     * and, when given, a tombstone batch erasing [tombstonedStrokeIds].
     *
     * The tombstoned strokes are still present in `batches` here, unlike a real
     * server frame, so the client's own delete-wins pass is what the assertion
     * rests on.
     */
    private fun replayFrame(
        batchCount: Int,
        tombstonedStrokeIds: List<String> = emptyList(),
    ): String {
        val tombstones =
            if (tombstonedStrokeIds.isEmpty()) {
                "[]"
            } else {
                """[{"revision":1,"client_mutation_id":"m1",""" +
                    """"stroke_ids":[${tombstonedStrokeIds.joinToString(",") { "\"$it\"" }}]}]"""
            }
        val batches = (0 until batchCount).joinToString(",") { replayBatchBody(it) }
        return """{"type":"page-replay","page_id":"page_1","last_seq":$batchCount,""" +
            """"batches":[$batches],"tombstones":$tombstones}"""
    }

    // Session state is written on the main thread; read and drive it there too.
    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<T>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result.set(block()) }
        return result.get()
    }

    private fun awaitUntil(
        timeoutMs: Long = 5_000,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) {
                return true
            }
            Thread.sleep(25)
        }
        return condition()
    }
}
