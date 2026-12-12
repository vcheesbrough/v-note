package link.desync.sovereignnotes

import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.PageInkSession
import link.desync.sovereignnotes.ink.SessionSync
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.store.Edit
import link.desync.sovereignnotes.store.LocalStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sin
import kotlin.random.Random

/**
 * Measurement fixture for card #673, item 1 — **not** part of the test suite.
 *
 * How long the main thread is held as a page comes online owing a backlog
 * drawn offline: `resendPending` reads every owed entry back from the outbox,
 * and re-encodes and queues it for the socket, in the turn that applies the
 * server's `synced`. Each run seeds a private store with `owed` strokes of
 * `points` points, opens the page against a loopback server that welcomes it,
 * answers `subscribe` with `synced` and takes every commit without echoing it,
 * and times every main-thread message from the open until the last commit has
 * reached the server.
 *
 * ```
 * adb shell am instrument -r -w \
 *   -e class link.desync.sovereignnotes.OwedBacklogMeasurement \
 *   -e owed 0,100,300,1000 -e points 40 \
 *   link.desync.sovereignnotes.dev.test/link.desync.sovereignnotes.SovereignNotesTestRunner
 * ```
 *
 * `open` is opening the page (which reads the backlog too), `longest` the
 * longest main-thread message after it — the burst that sends the backlog —
 * and `sent` the time from the open until the server has every entry, each
 * the median of [RUNS] runs after one warm-up, in milliseconds, reported
 * as instrumentation status and to logcat under `OwedBacklog`.
 */
@MeasurementFixture
@RunWith(AndroidJUnit4::class)
class OwedBacklogMeasurement {
    private val commits = AtomicInteger()

    @Test
    fun comingOnline() {
        val arguments = InstrumentationRegistry.getArguments()
        val backlogs = arguments.getString("owed")?.split(",")?.mapNotNull { it.trim().toIntOrNull() }
        assumeTrue("measurement fixture — pass `-e owed <n>[,<n>…]` to run it", !backlogs.isNullOrEmpty())
        val points = arguments.getString("points")?.toIntOrNull() ?: DEFAULT_POINTS
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = MockWebServer()
        server.dispatcher = pageChannel()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val tokenStore = TokenStore(context)
        tokenStore.saveTokens("access-token", "refresh-token", System.currentTimeMillis() / 1000 + 3600)
        val provider =
            object : AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore) {
                override suspend fun refreshAccessTokenIfNeeded(force: Boolean): Boolean = true
            }
        val apiClient = OkHttpApiClient(server.url("/").toString().removeSuffix("/"), tokenStore, provider)
        val status = Bundle()
        try {
            for (owed in backlogs!!) {
                context.deleteDatabase(DB_NAME)
                val store = LocalStore(context, DB_NAME)
                try {
                    seed(store, owed, points)
                    comingOnline(apiClient, store, owed)
                    val runs = List(RUNS) { comingOnline(apiClient, store, owed) }
                    val open = runs.map { it.open }.sorted()[RUNS / 2]
                    val longest = runs.map { it.longest }.sorted()[RUNS / 2]
                    val sent = runs.map { it.sent }.sorted()[RUNS / 2]
                    val figures = "open=${open}ms longest=${longest}ms sent=${sent}ms"
                    Log.i(TAG, "owed=$owed points=$points $figures")
                    status.putString("owed_$owed", figures)
                } finally {
                    store.db.close()
                    context.deleteDatabase(DB_NAME)
                }
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
        } finally {
            apiClient.shutdown()
            tokenStore.clear()
            server.close()
        }
    }

    private data class Run(
        val open: Long,
        val longest: Long,
        val sent: Long,
    )

    // Opens the page and waits until all [owed] entries reached the server.
    private fun comingOnline(
        apiClient: OkHttpApiClient,
        store: LocalStore,
        owed: Int,
    ): Run {
        commits.set(0)
        val longest = AtomicInteger()
        var startedAt = 0L
        lateinit var session: PageInkSession
        var open = 0L
        var openedAt = 0L
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            openedAt = SystemClock.elapsedRealtimeNanos()
            session = PageInkSession(apiClient, PAGE_ID, CoroutineScope(Dispatchers.Main), sync = SessionSync(store))
            session.connect()
            open = (SystemClock.elapsedRealtimeNanos() - openedAt) / NANOS_PER_MS
            // Every message from the next on: the one running now has no start.
            Looper.getMainLooper().setMessageLogging { line ->
                when {
                    line.startsWith(">>>>>") -> startedAt = SystemClock.elapsedRealtimeNanos()
                    line.startsWith("<<<<<") && startedAt != 0L -> {
                        val ms = ((SystemClock.elapsedRealtimeNanos() - startedAt) / NANOS_PER_MS).toInt()
                        longest.accumulateAndGet(ms, ::maxOf)
                    }
                }
            }
        }
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (commits.get() < owed && SystemClock.elapsedRealtime() < deadline) Thread.sleep(POLL_MS)
        val sent = (SystemClock.elapsedRealtimeNanos() - openedAt) / NANOS_PER_MS
        // The page's own reply to `synced` with nothing owed, too.
        Thread.sleep(SETTLE_MS)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            Looper.getMainLooper().setMessageLogging(null)
            session.disconnect()
        }
        check(commits.get() >= owed) { "only ${commits.get()} of $owed entries reached the server" }
        return Run(open, longest.get().toLong(), sent)
    }

    // One stroke per entry, as the app records them offline.
    private fun seed(
        store: LocalStore,
        owed: Int,
        points: Int,
    ) {
        val random = Random(SEED)
        store.transaction {
            repeat(owed) { index ->
                store.outbox.enqueue(PAGE_ID, Edit.Batch("batch_$index", listOf(scribble(index, points, random))))
            }
        }
    }

    // Coordinates and pressure with a stylus's precision, so the stored text,
    // and so its parse, is as long as real ink's.
    private fun scribble(
        index: Int,
        points: Int,
        random: Random,
    ): Stroke {
        val originX = (index % COLUMNS) * CELL + random.nextDouble(-6.0, 6.0)
        val originY = (index / COLUMNS) * CELL + random.nextDouble(-6.0, 6.0)
        return Stroke(
            points =
                (0 until points).map { step ->
                    val t = step.toDouble() / (points - 1)
                    StrokePoint(
                        x = originX + t * CELL * 0.9,
                        y = originY + sin(t * 9.0) * CELL * 0.3 + random.nextDouble(-1.0, 1.0),
                        t = (step * 6).toLong(),
                        pressure = 0.25 + 0.7 * random.nextDouble(),
                    )
                },
        )
    }

    // Welcomes, has nothing to replay, and takes every commit without an
    // echo, so the backlog stays owed for the next run.
    private fun pageChannel(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse
                    .Builder()
                    .webSocketUpgrade(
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
                                when (JSONObject(text).getString("type")) {
                                    "subscribe" -> webSocket.send("""{"type":"synced","last_seq":0}""")
                                    "commit-batch" -> commits.incrementAndGet()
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
                    ).build()
        }

    private companion object {
        const val TAG = "OwedBacklog"
        const val DB_NAME = "owed-backlog-measurement.db"
        const val PAGE_ID = "page_measured"
        const val DEFAULT_POINTS = 40
        const val RUNS = 5
        const val NANOS_PER_MS = 1_000_000L
        const val TIMEOUT_MS = 60_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 300L
        const val COLUMNS = 24
        const val CELL = 90.0
        const val SEED = 673L
    }
}
