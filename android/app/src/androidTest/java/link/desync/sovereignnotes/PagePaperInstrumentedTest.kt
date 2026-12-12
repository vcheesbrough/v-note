package link.desync.sovereignnotes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.store.LocalStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Paper on the real Compose surface: the palette, the wire message it sends,
 * the pixels it paints behind seeded ink, the catch-up gate, and the sticky
 * new-page default.
 */
@RunWith(AndroidJUnit4::class)
class PagePaperInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient
    private val seedDelivered = CountDownLatch(1)
    private val mutations = LinkedBlockingQueue<JSONObject>()
    private val createRequestBodies = ConcurrentLinkedQueue<String>()
    private val requestPaths = ConcurrentLinkedQueue<String>()
    private val pageMessages = ConcurrentLinkedQueue<String>()

    // The user's drawing settings (#260), when a test lets them reach this
    // server: the updates the app sent, the library channels it opened (the
    // server's end of each), and the query each was asked for with.
    private val settingsUpdates = LinkedBlockingQueue<JSONObject>()
    private val librarySockets = LinkedBlockingQueue<WebSocket>()
    private val libraryQueries = ConcurrentLinkedQueue<String>()

    /** When true the page socket never answers `subscribe`: the page never catches up. */
    private val holdReplay = AtomicBoolean(false)

    /** When true `set-paper` is answered with a `paper_failed` error. */
    private val failPaper = AtomicBoolean(false)

    private val environmentRule =
        object : ExternalResource() {
            override fun before() {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                server = MockWebServer()
                server.dispatcher = testDispatcher()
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
                if (::server.isInitialized) server.close()
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environmentRule).around(composeRule)

    @Test
    fun paletteOpensSendsSetPaperAndLeavesTheDrawingToolSelected() {
        openEditor()

        composeRule.onNodeWithTag("paper-tool").performClick()
        composeRule.onNodeWithTag("paper-palette").assertIsDisplayed()
        // All seven choices are offered.
        Paper.ALL.forEach { paper ->
            composeRule.onNodeWithTag("paper-option-${paper.wireValue}").assertIsDisplayed()
        }

        composeRule.onNodeWithTag("paper-option-ruled-margin-narrow").performClick()

        val message = awaitMutation("set-paper")
        assertNotNull("set-paper sent; messages=$pageMessages", message)
        assertEquals("ruled-margin-narrow", message!!.getString("paper"))
        assertTrue(message.getString("client_mutation_id").isNotEmpty())

        // Picking paper must not disturb the active drawing tool.
        composeRule.onNodeWithTag("drawing-tool").assertIsSelected()
    }

    /** Paper reaches the pixels, behind the ink — the seeded stroke stays ink-coloured. */
    @Test
    fun paperRendersBehindSeededInk() {
        openEditor()
        composeRule.onNodeWithTag("paper-tool").performClick()
        composeRule.onNodeWithTag("paper-option-squared-small").performClick()

        // One frame carries both halves of the claim: paper painted, and the
        // seeded stroke still green-dominant ink where it was drawn — the paper
        // colours are provably outside that classifier, and paper is drawn
        // underneath in any case. Both halves are in the wait, so the frame
        // handed back is one that already satisfies them.
        val pixels =
            composeRule.awaitInkPixels {
                val seed = it[SEED_ASSERTION_X, SEED_STROKE_Y.toInt()]
                countPaperPixels(it) > 0 && seed.green > seed.red && seed.green > seed.blue
            }
        assertTrue("paper pixels painted", countPaperPixels(pixels) > 0)

        val ink = pixels[SEED_ASSERTION_X, SEED_STROKE_Y.toInt()]
        assertTrue(
            "seeded ink stays ink-coloured, got $ink",
            ink.green > ink.red && ink.green > ink.blue,
        )
    }

    /** `Welcome` is authoritative, so paper set elsewhere renders as soon as the page opens. */
    @Test
    fun welcomeCarriedPaperRendersOnOpen() {
        welcomePaper = "ruled-wide"
        openEditor()
        val pixels = composeRule.awaitInkPixels { countPaperPixels(it) > 0 }
        assertTrue("Welcome-carried paper is rendered", countPaperPixels(pixels) > 0)
    }

    /**
     * #159: paper is editable before the page has caught up — or with no
     * connection at all. The change is drawn at once and kept for the
     * server.
     */
    @Test
    fun thePaperControlWorksBeforeThePageCatchesUp() {
        holdReplay.set(true)
        openPageTile()
        composeRule.onNodeWithTag("paper-tool").assertIsEnabled()
    }

    /** The paper picked becomes the user's new-page default (#260). */
    @Test
    fun aPickedPaperBecomesTheNewPageDefault() {
        openEditor()
        composeRule.onNodeWithTag("paper-tool").performClick()
        composeRule.onNodeWithTag("paper-option-squared-large").performClick()

        assertNotNull("set-paper sent", awaitMutation("set-paper"))
        assertEquals(Paper.SquaredLarge, newPagePaper())
        // Kept on the device, so it is there offline and after a restart.
        assertEquals(Paper.SquaredLarge, storedPaper())
    }

    /**
     * The new-page default is the user's choice, not this page's state
     * (#260): it is set when the paper is picked and does not wait for the
     * page's own change to land. `paper_failed` is the server failing to
     * store the page's paper (#159): that change stays drawn and is sent
     * again, and the default is the picked paper throughout.
     */
    @Test
    fun aFailedChangeIsKeptAndRetriedAndTheDefaultDoesNotWaitForIt() {
        failPaper.set(true)
        openEditor()
        composeRule.onNodeWithTag("paper-tool").performClick()
        composeRule.onNodeWithTag("paper-option-squared-large").performClick()

        assertNotNull("set-paper sent", awaitMutation("set-paper"))
        val pixels = composeRule.awaitInkPixels { countPaperPixels(it) > 0 }
        assertTrue("the change stays drawn", countPaperPixels(pixels) > 0)
        assertEquals("the default at once", Paper.SquaredLarge, newPagePaper())

        failPaper.set(false)
        assertNotNull("sent again", awaitMutation("set-paper", timeoutMillis = 10_000))
        assertEquals(Paper.SquaredLarge, newPagePaper())
    }

    /**
     * The paper picked is sent to the server as the user's setting (#260),
     * named on its own — the pen is not this change's to send — under this
     * install's id and counter.
     */
    @Test
    fun aPickedPaperIsSentToTheServerAsTheUsersSetting() {
        TestNetwork.answersDrawingSettings = false
        openEditor()
        composeRule.onNodeWithTag("paper-tool").performClick()
        composeRule.onNodeWithTag("paper-option-squared-large").performClick()

        val update = composeRule.awaitQueued(settingsUpdates, 5_000) { true }
        assertNotNull("the settings update reached the server; requests=$requestPaths", update)
        assertEquals("squared-large", update!!.getString("new_page_paper"))
        assertEquals(1L, update.getLong("client_seq"))
        assertTrue(update.getString("client_id"), Regex("[A-Za-z0-9_-]{8,64}").matches(update.getString("client_id")))
        assertTrue("only what changed is sent", !update.has("tools"))
        assertTrue("PATCH /api/v10/settings/drawing" in requestPaths)
    }

    /**
     * A paper picked on another of the user's devices arrives on the library
     * channel — which the app opens asking for settings events — and is this
     * device's new-page paper from then on, with nothing done here (#260).
     */
    @Test
    fun aPaperPickedOnAnotherDeviceIsThisDevicesNewPageDefault() {
        val channel = librarySockets.poll(10, TimeUnit.SECONDS)
        assertNotNull("the library channel opened; requests=$requestPaths", channel)
        assertEquals("drawing_settings=true", libraryQueries.first())

        channel!!.send(
            """{"type":"drawing-settings-changed","settings":{"revision":3,"tools":[{"id":"pen","style":""" +
                """{"tool_kind":"solid_round","style_version":2,"parameters":{"color":"#1E3A8A","width":6.5,""" +
                """"cap_style":"round","join_style":"round"}}}],"new_page_paper":"ruled-wide"}}""",
        )

        composeRule.waitUntil(timeoutMillis = 10_000) { newPagePaper() == Paper.RuledWide }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                composeRule.onNodeWithTag("page-tile-page_paper").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeRule.onNodeWithTag("create-page-button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) { createRequestBodies.isNotEmpty() }
        assertEquals("ruled-wide", JSONObject(createRequestBodies.first()).getString("paper"))
    }

    /** A new page is born with the user's new-page paper. */
    @Test
    fun newPagesStartWithTheUsersNewPagePaper() {
        composeRule.runOnUiThread { composeRule.activity.drawingSettings.setNewPagePaper(Paper.SquaredLarge) }

        composeRule.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                composeRule.onNodeWithTag("page-tile-page_paper").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        // The library's create control is the top bar's `+` button (#317).
        composeRule.onNodeWithTag("create-page-button").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000) { createRequestBodies.isNotEmpty() }
        val body = JSONObject(createRequestBodies.first())
        assertEquals("squared-large", body.getString("paper"))
    }

    // ---- harness --------------------------------------------------------

    private fun newPagePaper(): Paper = composeRule.runOnUiThread<Paper> { composeRule.activity.drawingSettings.current.newPagePaper }

    private fun storedPaper(): Paper {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return LocalStore
            .shared(context)
            .drawingSettings
            .current()
            .newPagePaper
    }

    /**
     * Paper pixels blend toward white preserving their channel ordering, which
     * is disjoint from the green-dominant ink classifier.
     *
     * The ordering alone is not enough here. Unlike the SPA's counterpart in
     * `e2e/tests/paper.spec.ts`, which reads the canvas back through
     * `getImageData` and so sees only what the canvas drew, this is a screen
     * capture: whatever is painted *over* the canvas is in it too, and the
     * version watermark sits in the bottom-right corner of every screen. A
     * near-neutral grey like that one lands on an ordering by rounding alone,
     * so a mark must also carry a real channel separation — a rule (`#B0C4DE`)
     * carries 46/255 and the margin (`#E06C6C`) 116/255 at full opacity,
     * against under 4/255 for the watermark.
     */
    private fun countPaperPixels(pixels: PixelMap): Int {
        var count = 0
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (pixel == Color.White) continue
                val red = pixel.red
                val green = pixel.green
                val blue = pixel.blue
                val isRule = blue > green && green > red && blue - red >= MIN_MARK_SEPARATION
                val isMargin =
                    red > green && red > blue && red - maxOf(green, blue) >= MIN_MARK_SEPARATION
                if (isRule || isMargin) count++
            }
        }
        return count
    }

    private fun openEditor() {
        openPageTile()
        assertTrue(
            "seed stroke delivered; requests=$requestPaths messages=$pageMessages",
            composeRule.awaitLatch(seedDelivered, 5_000),
        )
        composeRule.awaitInkPixels { it[SEED_ASSERTION_X, SEED_STROKE_Y.toInt()] != Color.White }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runCatching {
                composeRule.onNodeWithTag("paper-tool").assertIsEnabled()
                true
            }.getOrDefault(false)
        }
    }

    private fun openPageTile() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                composeRule.onNodeWithTag("page-tile-page_paper").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeRule.onNodeWithTag("page-tile-page_paper").performClick()
        // Touch the editor through Compose before blocking on a latch: a bare
        // `await` is not a synchronization point, so a composition failure here
        // would otherwise surface only as an unexplained timeout.
        composeRule.onNodeWithTag("drawing-tool").assertIsSelected()
    }

    private fun awaitMutation(
        type: String,
        timeoutMillis: Long = 5_000,
    ): JSONObject? = composeRule.awaitQueued(mutations, timeoutMillis) { it.getString("type") == type }

    private var welcomePaper: String = "none"

    private fun testDispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                requestPaths.add("${request.method} $path")
                return when {
                    path == "/api/v10/me" ->
                        jsonResponse("""{"sub":"$TEST_USER_ID","email":"test@example.com"}""")
                    path == "/api/v10/pages" && request.method == "POST" -> {
                        createRequestBodies.add(request.body?.utf8().orEmpty())
                        jsonResponse(
                            """{"page":{"id":"page_new","title":"Untitled page","created_at":"2026-07-25T00:00:00Z","updated_at":"2026-07-25T00:00:00Z","paper":"squared-large"}}""",
                        )
                    }
                    path == "/api/v10/pages" ->
                        jsonResponse(
                            """{"pages":[{"id":"page_paper","title":"Paper test","created_at":"2026-07-25T00:00:00Z","updated_at":"2026-07-25T00:00:00Z","paper":"none"}]}""",
                        )
                    path == "/api/v10/realtime" -> {
                        libraryQueries.add(request.url.query.orEmpty())
                        librarySocketResponse()
                    }
                    // Reached only by a test that lifts `TestNetwork.answersDrawingSettings`.
                    path == "/api/v10/settings/drawing" && request.method == "PATCH" -> {
                        val update = JSONObject(request.body?.utf8().orEmpty())
                        settingsUpdates.add(update)
                        jsonResponse(settingsJson(revision = 1, paper = update.optString("new_page_paper", "none")))
                    }
                    path == "/api/v10/settings/drawing" -> jsonResponse(settingsJson(revision = 0, paper = "none"))
                    path == "/api/v10/pages/page_paper/realtime" -> pageSocketResponse()
                    path == "/api/v10/pages/page_new/realtime" -> pageSocketResponse()
                    else -> MockResponse(code = 404)
                }
            }
        }

    private fun settingsJson(
        revision: Int,
        paper: String,
    ): String =
        """{"revision":$revision,"tools":[{"id":"pen","style":{"tool_kind":"solid_round","style_version":2,""" +
            """"parameters":{"color":"#006400","width":4.0,"cap_style":"round","join_style":"round"}}}],"new_page_paper":"$paper"}"""

    private fun librarySocketResponse(): MockResponse =
        MockResponse
            .Builder()
            .webSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: okhttp3.Response,
                    ) {
                        librarySockets.add(webSocket)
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

    private fun pageSocketResponse(): MockResponse =
        MockResponse
            .Builder()
            .webSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: okhttp3.Response,
                    ) {
                        webSocket.send(
                            """{"type":"welcome","session_id":"paper-editor","last_seq":1,"paper":"$welcomePaper"}""",
                        )
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        pageMessages.add(text)
                        val message = JSONObject(text)
                        when (message.getString("type")) {
                            "subscribe" ->
                                if (!holdReplay.get()) {
                                    webSocket.send(seedStrokeBatch)
                                    webSocket.send("""{"type":"synced","last_seq":1}""")
                                    seedDelivered.countDown()
                                }
                            "set-paper" -> {
                                mutations.offer(message)
                                if (failPaper.get()) {
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "error")
                                            .put("code", "paper_failed")
                                            .put("message", "could not persist the page paper")
                                            .put(
                                                "client_mutation_id",
                                                message.getString("client_mutation_id"),
                                            ).toString(),
                                    )
                                } else {
                                    webSocket.send(
                                        JSONObject()
                                            .put("type", "paper-changed")
                                            .put("paper", message.getString("paper"))
                                            .put("revision", 2)
                                            .toString(),
                                    )
                                }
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
            ).build()

    private val seedStrokeBatch =
        """{"type":"stroke-batch","seq":1,"client_batch_id":"seed","strokes":[""" +
            """{"id":"seed-paper","style":{"tool_kind":"solid_round","style_version":2,""" +
            """"parameters":{"color":"#006400","width":4.0,"cap_style":"round","join_style":"round"}},""" +
            """"points":[{"x":50.0,"y":$SEED_STROKE_Y,"t":0},{"x":1000.0,"y":$SEED_STROKE_Y,"t":10}]}]}"""

    companion object {
        private const val TEST_USER_ID = "paper-test-user"
        private const val SEED_STROKE_Y = 200f
        private const val SEED_ASSERTION_X = 300

        /**
         * Minimum channel separation, in Compose's 0..1 colour units, for a
         * pixel to be a paper mark rather than a near-neutral grey drawn over
         * the canvas. See [countPaperPixels].
         */
        private const val MIN_MARK_SEPARATION = 12f / 255f
    }
}

private fun jsonResponse(body: String): MockResponse =
    MockResponse
        .Builder()
        .code(200)
        .body(body)
        .addHeader("Content-Type", "application/json")
        .build()
