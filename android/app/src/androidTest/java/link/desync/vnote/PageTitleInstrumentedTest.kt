package link.desync.vnote

import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.vnote.api.ApiClient
import link.desync.vnote.api.OkHttpApiClient
import link.desync.vnote.auth.TokenStore
import link.desync.vnote.ink.DrawingToolPreferences
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.net.InetAddress
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * #669 on the real app: an untitled page is named by its age, and while it is
 * open the name follows the page. Every edit made here makes it "just now" —
 * a stroke, an erase, a paper change — and so does another device's edit,
 * which reaches this one as the library channel's `page-updated`. How the name ages with no edit at all is
 * [PageTitleTickInstrumentedTest]'s, on the test's own clock.
 */
@RunWith(AndroidJUnit4::class)
class PageTitleInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient
    private val librarySocket = AtomicReference<WebSocket>()
    private val caughtUp = CountDownLatch(1)
    private val commits = AtomicInteger()
    private val tombstones = AtomicInteger()
    private val paperChanges = AtomicInteger()

    private val environmentRule =
        object : ExternalResource() {
            override fun before() {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                DrawingToolPreferences.clear(context)
                server = MockWebServer()
                server.dispatcher = dispatcher()
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val baseUrl = server.url("/").toString().removeSuffix("/")
                tokenStore = TokenStore(context)
                tokenStore.clear()
                tokenStore.saveTokens(
                    accessToken = "access-token",
                    refreshToken = "refresh-token",
                    accessTokenExpiryEpochSeconds = System.currentTimeMillis() / 1000 + 3600,
                )
                MainActivity.apiClientFactory = { store, authRepository ->
                    OkHttpApiClient(baseUrl, store, authRepository).also { apiClient = it }
                }
            }

            override fun after() {
                MainActivity.apiClientFactory = null
                if (::apiClient.isInitialized) apiClient.shutdown()
                if (::tokenStore.isInitialized) tokenStore.clear()
                DrawingToolPreferences.clear(InstrumentationRegistry.getInstrumentation().targetContext)
                if (::server.isInitialized) server.close()
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environmentRule).around(composeRule)

    @Test
    fun drawingOnAnUntitledPageMakesItsNameJustNow() {
        openPage()

        drawStroke()

        composeRule.waitUntil(timeoutMillis = 10_000) { title() == "just now" }
        composeRule.waitUntil(timeoutMillis = 10_000) { commits.get() == 1 }
    }

    @Test
    fun erasingOnAnUntitledPageMakesItsNameJustNow() {
        openPage()
        // The page's one stroke, from the replay: not an edit made here.
        composeRule.awaitInkPixels { pixels ->
            pixels[SEED_CHECK_X, STROKE_Y.toInt()].let { it.green > it.red + 0.15f && it.green > it.blue + 0.15f }
        }
        composeRule.onNodeWithTag("eraser-tool").performClick()

        drawStroke()

        composeRule.waitUntil(timeoutMillis = 10_000) { tombstones.get() == 1 }
        composeRule.waitUntil(timeoutMillis = 10_000) { title() == "just now" }
    }

    @Test
    fun changingThePaperOfAnUntitledPageMakesItsNameJustNow() {
        openPage()

        composeRule.onNodeWithTag("paper-tool").performClick()
        composeRule.onNodeWithTag("paper-option-ruled-margin-narrow").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000) { paperChanges.get() == 1 }
        composeRule.waitUntil(timeoutMillis = 10_000) { title() == "just now" }
    }

    @Test
    fun anEditOnAnotherDeviceMakesTheOpenPagesNameJustNow() {
        openPage()
        composeRule.waitUntil(timeoutMillis = 10_000) { librarySocket.get() != null }

        librarySocket.get().send(
            JSONObject()
                .put("type", "page-updated")
                .put("page_id", PAGE_ID)
                .put("updated_at", Instant.now().toString())
                .toString(),
        )

        composeRule.waitUntil(timeoutMillis = 10_000) { title() == "just now" }
    }

    // Opens the page and checks it is named by its old age, so "just now"
    // afterwards can only be the edit.
    private fun openPage() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag("page-tile-$PAGE_ID").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("page-tile-$PAGE_ID").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag("ink-canvas").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue("caught up", composeRule.awaitLatch(caughtUp, 10_000))
        val before = title()
        assertTrue("named by its age: '$before'", before.endsWith(" ago"))
        assertNotEquals("just now", before)
    }

    private fun title(): String =
        composeRule
            .onAllNodesWithTag("page-title")
            .fetchSemanticsNodes()
            .firstOrNull()
            ?.config
            ?.getOrNull(SemanticsProperties.Text)
            ?.joinToString("") { it.text }
            .orEmpty()

    private fun drawStroke() {
        val downTime = android.os.SystemClock.uptimeMillis()
        sendStylus(MotionEvent.ACTION_DOWN, STROKE_START_X, downTime)
        for (x in (STROKE_START_X.toInt() + 20)..STROKE_END_X.toInt() step 20) {
            sendStylus(MotionEvent.ACTION_MOVE, x.toFloat(), downTime)
        }
        sendStylus(MotionEvent.ACTION_UP, STROKE_END_X, downTime)
        composeRule.waitForIdle()
    }

    private fun sendStylus(
        action: Int,
        localX: Float,
        downTime: Long,
    ) {
        val canvas = composeRule.onNodeWithTag("ink-canvas").getUnclippedBoundsInRoot()
        val density = composeRule.activity.resources.displayMetrics.density
        val contentLocation = IntArray(2)
        composeRule.activity
            .findViewById<View>(android.R.id.content)
            .getLocationOnScreen(contentLocation)
        val properties = arrayOf(MotionEvent.PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_STYLUS })
        val coordinates =
            arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = contentLocation[0] + canvas.left.value * density + localX
                    y = contentLocation[1] + canvas.top.value * density + STROKE_Y
                    pressure = 1f
                    size = 0.1f
                },
            )
        val event =
            MotionEvent.obtain(
                downTime,
                android.os.SystemClock.uptimeMillis(),
                action,
                1,
                properties,
                coordinates,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_STYLUS,
                0,
            )
        val decor = composeRule.activity.window.decorView
        val decorLocation = IntArray(2)
        decor.getLocationOnScreen(decorLocation)
        event.offsetLocation(-decorLocation[0].toFloat(), -decorLocation[1].toFloat())
        composeRule.runOnUiThread { decor.dispatchTouchEvent(event) }
        event.recycle()
    }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/api/v9/me" -> json("""{"sub":"$TEST_USER_ID","email":"test@example.com"}""")
                    "/api/v9/pages" ->
                        json(
                            """{"pages":[{"id":"$PAGE_ID","title":"","created_at":"$LONG_AGO","updated_at":"$LONG_AGO","paper":"none"}]}""",
                        )
                    "/api/v9/realtime" -> MockResponse.Builder().webSocketUpgrade(libraryChannel()).build()
                    "/api/v9/pages/$PAGE_ID/realtime" -> MockResponse.Builder().webSocketUpgrade(pageChannel()).build()
                    else -> MockResponse(code = 404)
                }
        }

    private fun libraryChannel() =
        object : AnswersCloses() {
            override fun onOpen(
                webSocket: WebSocket,
                response: okhttp3.Response,
            ) {
                librarySocket.set(webSocket)
            }
        }

    // A page holding one stroke ([seedStroke]) that echoes each commit as
    // stored, and records the erasures and paper changes it is sent.
    private fun pageChannel() =
        object : AnswersCloses() {
            override fun onOpen(
                webSocket: WebSocket,
                response: okhttp3.Response,
            ) {
                webSocket.send("""{"type":"welcome","session_id":"title","last_seq":1,"paper":"none"}""")
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                val message = JSONObject(text)
                when (message.getString("type")) {
                    "subscribe" -> {
                        webSocket.send(seedStroke)
                        webSocket.send("""{"type":"synced","last_seq":1}""")
                        caughtUp.countDown()
                    }
                    "commit-tombstones" -> tombstones.incrementAndGet()
                    "set-paper" -> paperChanges.incrementAndGet()
                    "commit-batch" ->
                        webSocket.send(
                            JSONObject()
                                .put("type", "stroke-batch")
                                .put("seq", commits.incrementAndGet() + 1)
                                .put("client_batch_id", message.getString("client_batch_id"))
                                .put("strokes", message.getJSONArray("strokes"))
                                .toString(),
                        )
                }
            }
        }

    // Across the canvas at the height [drawStroke] sweeps, so the eraser hits it.
    private val seedStroke =
        """{"type":"stroke-batch","seq":1,"client_batch_id":"seed","strokes":[""" +
            """{"id":"seed-title","style":{"tool_kind":"solid_round","style_version":2,""" +
            """"parameters":{"color":"#006400","width":4.0,"cap_style":"round","join_style":"round"}},""" +
            """"points":[{"x":50.0,"y":$STROKE_Y,"t":0},{"x":400.0,"y":$STROKE_Y,"t":5},{"x":1000.0,"y":$STROKE_Y,"t":10}]}]}"""

    private abstract class AnswersCloses : WebSocketListener() {
        override fun onClosing(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) {
            webSocket.close(code, reason)
        }
    }

    private fun json(body: String): MockResponse =
        MockResponse
            .Builder()
            .code(200)
            .body(body)
            .addHeader("Content-Type", "application/json")
            .build()

    private companion object {
        const val TEST_USER_ID = "title-test-user"
        const val PAGE_ID = "page_title"

        // Long enough ago that no device clock can make it "just now".
        const val LONG_AGO = "2020-01-01T00:00:00Z"
        const val STROKE_Y = 300f
        const val STROKE_START_X = 200f
        const val STROKE_END_X = 600f
        const val SEED_CHECK_X = 400
    }
}
