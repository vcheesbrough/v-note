package link.desync.vnote

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class PageLibraryOrderingInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient
    private val edited = AtomicBoolean(false)
    private val pageListRequests = AtomicInteger(0)
    private val librarySocket = AtomicReference<WebSocket>()
    private val realtimeUpgrades = AtomicInteger(0)
    private val editorCaughtUp = CountDownLatch(1)

    // Every path the fake server was asked for, in arrival order.
    private val requestPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val environmentRule =
        object : ExternalResource() {
            override fun before() {
                server = MockWebServer()
                server.dispatcher = testDispatcher()
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val baseUrl = server.url("/").toString().removeSuffix("/")

                tokenStore =
                    TokenStore(InstrumentationRegistry.getInstrumentation().targetContext)
                DrawingToolPreferences.clear(InstrumentationRegistry.getInstrumentation().targetContext)
                tokenStore.clear()
                tokenStore.saveTokens(
                    accessToken = "access-token",
                    refreshToken = "refresh-token",
                    accessTokenExpiryEpochSeconds = System.currentTimeMillis() / 1000 + 3600,
                )
                MainActivity.apiClientFactory = { store, authRepository ->
                    OkHttpApiClient(
                        baseUrl,
                        store,
                        authRepository,
                    ).also { apiClient = it }
                }
            }

            override fun after() {
                MainActivity.apiClientFactory = null
                if (::apiClient.isInitialized) {
                    apiClient.shutdown()
                }
                if (::tokenStore.isInitialized) {
                    tokenStore.clear()
                }
                DrawingToolPreferences.clear(InstrumentationRegistry.getInstrumentation().targetContext)
                if (::server.isInitialized) {
                    server.close()
                }
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environmentRule).around(composeRule)

    /**
     * A close the *server* starts — a restart or a deploy — must surface as a
     * disconnect and a reconnect, not a silently dead channel.
     *
     * This exercises the client's own close-handshake reply: the mock never
     * answers here, because a server that initiates a close is not the peer
     * that echoes it. Without `ApiClient.openLibrarySocket`'s `onClosing`,
     * OkHttp never reports `onClosed`, so the banner below never appears and
     * the library keeps a dead socket — no page, thumbnail or re-sort events,
     * and no further `/api/v9/realtime` upgrade to assert on.
     */
    @Test
    fun serverInitiatedLibraryCloseSurfacesAndReconnects() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            pageListRequests.get() >= 1 && pageIsBefore("page_new", "page_old")
        }
        composeRule.waitUntil(timeoutMillis = 5_000) { librarySocket.get() != null }
        val upgradesBeforeClose = realtimeUpgrades.get()
        val fetchesBeforeClose = pageListRequests.get()

        assertTrue(
            "server closed the library channel",
            librarySocket.get()?.close(1000, "server going away") == true,
        )

        // #159: the drop is the top bar's sync status icon, not a banner.
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("sync-status-offline").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitUntil(timeoutMillis = 10_000) {
            realtimeUpgrades.get() > upgradesBeforeClose && pageListRequests.get() > fetchesBeforeClose
        }
        assertTrue("library channel reconnected", realtimeUpgrades.get() > upgradesBeforeClose)

        // The reconnected channel is live: an event on it still re-sorts.
        composeRule.waitUntil(timeoutMillis = 5_000) { librarySocket.get() != null }
        assertTrue(
            "page-updated event sent on the new socket",
            librarySocket.get()?.send(
                """{"type":"page-updated","page_id":"page_old","updated_at":"2026-07-15T10:00:00Z"}""",
            ) == true,
        )
        composeRule.waitUntil(timeoutMillis = 5_000) { pageIsBefore("page_old", "page_new") }
        assertTrue("edited page is first", pageIsBefore("page_old", "page_new"))
    }

    @Test
    fun editedPageMovesToTopWhenReturningToLibrary() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            pageListRequests.get() >= 1 && pageIsBefore("page_new", "page_old")
        }

        composeRule.onNodeWithTag("page-tile-page_old", useUnmergedTree = true).performClick()
        composeRule.onNodeWithContentDescription("Back to library").assertIsDisplayed()

        composeRule.waitUntil(timeoutMillis = 5_000) { librarySocket.get() != null }
        edited.set(true)
        assertTrue(
            "edit event sent",
            librarySocket.get()?.send(
                """{"type":"page-thumbnail-updated","page_id":"page_old","thumbnail":{"status":"generating","source_seq":1}}""",
            ) == true,
        )

        composeRule.onNodeWithContentDescription("Back to library").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) {
            pageListRequests.get() >= 2 && pageIsBefore("page_old", "page_new")
        }
        assertTrue("edited page is first", pageIsBefore("page_old", "page_new"))
    }

    @Test
    fun editedPageMovesToTopLiveViaPageUpdatedEvent() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            pageListRequests.get() >= 1 && pageIsBefore("page_new", "page_old")
        }
        // The live re-sort must not depend on a library refetch.
        val fetchesBeforeEdit = pageListRequests.get()

        composeRule.waitUntil(timeoutMillis = 5_000) { librarySocket.get() != null }
        assertTrue(
            "page-updated event sent",
            librarySocket.get()?.send(
                """{"type":"page-updated","page_id":"page_old","updated_at":"2026-07-15T10:00:00Z"}""",
            ) == true,
        )

        composeRule.waitUntil(timeoutMillis = 5_000) { pageIsBefore("page_old", "page_new") }
        assertTrue("edited page is first", pageIsBefore("page_old", "page_new"))
        assertEquals("no library refetch was needed", fetchesBeforeEdit, pageListRequests.get())
    }

    @Test
    fun pageEditorExposesDrawingEraserAndInteractivePalette() {
        openPage("page_old")

        composeRule.onNodeWithTag("drawing-tool").assertIsDisplayed().assertIsSelected()
        composeRule.onNodeWithTag("eraser-tool").assertIsDisplayed().assertIsNotSelected()
        assertTrue("editor caught up", composeRule.awaitLatch(editorCaughtUp, 5_000))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool-palette").assertDoesNotExist()
        assertEquals(48.dp, composeRule.onNodeWithTag("drawing-tool").getUnclippedBoundsInRoot().width())
        assertEquals(48.dp, composeRule.onNodeWithTag("eraser-tool").getUnclippedBoundsInRoot().width())
        val canvasBeforePalette = composeRule.onNodeWithTag("ink-canvas").getUnclippedBoundsInRoot()

        composeRule.onNodeWithTag("drawing-tool").performClick()
        composeRule.onNodeWithTag("tool-palette").assertIsDisplayed()
        assertEquals(canvasBeforePalette, composeRule.onNodeWithTag("ink-canvas").getUnclippedBoundsInRoot())
        composeRule.onNodeWithTag("tool-width-slider").assertIsDisplayed()
        composeRule.onNodeWithTag("tool-width-value").assertTextEquals("4.0")
        listOf(
            "#000000",
            "#4B5563",
            "#006400",
            "#00796B",
            "#1565C0",
            "#6A1B9A",
            "#C62828",
            "#EF6C00",
        ).forEach { color -> composeRule.onNodeWithTag("swatch-$color").assertIsDisplayed() }
        assertEquals(48.dp, composeRule.onNodeWithTag("swatch-#006400").getUnclippedBoundsInRoot().width())

        composeRule.onNodeWithTag("swatch-#C62828").performClick()
        // Picking a colour closes the palette (#390); reopen it for the width.
        composeRule.onNodeWithTag("tool-palette").assertDoesNotExist()
        composeRule.onNodeWithTag("drawing-tool").performClick()
        composeRule.onNodeWithTag("swatch-#C62828").assertIsSelected()
        composeRule
            .onNodeWithTag("tool-width-slider")
            .performSemanticsAction(SemanticsActions.SetProgress) { setProgress ->
                setProgress(8.5f)
            }
        composeRule.onNodeWithTag("tool-width-value").assertTextEquals("8.5")

        composeRule.onNodeWithTag("eraser-tool").performClick().assertIsSelected()
        composeRule.onNodeWithTag("drawing-tool").assertIsNotSelected()
        composeRule.onNodeWithTag("tool-palette").assertDoesNotExist()

        // Returning from eraser selects drawing; it takes a second tap to reopen the palette.
        composeRule.onNodeWithTag("drawing-tool").performClick().assertIsSelected()
        composeRule.onNodeWithTag("tool-palette").assertDoesNotExist()
        composeRule.onNodeWithTag("drawing-tool").performClick()
        composeRule.onNodeWithTag("tool-palette").assertIsDisplayed()
    }

    @Test
    fun drawingSettingsPersistAcrossPagesAndActivityRecreation() {
        openPage("page_old")
        composeRule.onNodeWithTag("drawing-tool").performClick()
        composeRule.onNodeWithTag("swatch-#C62828").performClick()
        // Picking a colour closes the palette (#390); reopen it for the width.
        composeRule.onNodeWithTag("drawing-tool").performClick()
        composeRule
            .onNodeWithTag("tool-width-slider")
            .performSemanticsAction(SemanticsActions.SetProgress) { setProgress ->
                setProgress(8.5f)
            }
        assertSelectedStyle("#C62828", "8.5")

        closePaletteAndReturnToLibrary()
        openPage("page_old")
        openPaletteAndAssertSelectedStyle("#C62828", "8.5")

        closePaletteAndReturnToLibrary()
        openPage("page_new")
        openPaletteAndAssertSelectedStyle("#C62828", "8.5")

        closePaletteAndReturnToLibrary()
        val requestsBeforeRecreate = requestPaths.size
        composeRule.activityRule.scenario.recreate()
        awaitLibraryReloadAfterRecreation(requestsBeforeRecreate)
        composeRule.onNodeWithTag("page-tile-page_old", useUnmergedTree = true).performClick()
        openPaletteAndAssertSelectedStyle("#C62828", "8.5")
    }

    /**
     * Waits for the recreated activity to show the library again, one request
     * at a time, and says which step stalled if it does not (#364).
     *
     * Nothing of the library survives recreation: `MainActivity` keeps its
     * session and `LibraryStateHolder` in plain fields, not a ViewModel, so
     * the new instance starts over. It signs in from the device (#159) and
     * opens its own library channel — the `/api/v9/realtime` upgrade — and,
     * once that has opened, sends `GET /api/v9/pages`, then the grid. No
     * channel event is involved, and the one fetch that can overlap it — the
     * old instance's library refetch from the Back tap just before — is
     * written into the destroyed holder, never the new one. So the tile
     * cannot be lost across recreation, only delayed.
     *
     * That is why the old single 10 s wait was split rather than just raised.
     * The first phase covers the session check and the library request going
     * out; the second covers the library reply and the grid drawing. Each gets
     * [REQUEST_BUDGET_MS], chosen to match OkHttp's default connect and
     * per-read timeouts (`OkHttpApiClient` sets none). That is headroom sized
     * to the client's own timeouts, not a limit the app enforces: OkHttp has
     * no overall call timeout, so one request can legitimately take longer.
     * The old wait gave two sequential requests a single such budget between
     * them. Healthy runs need 0.3–0.8 s for the whole chain on API 29, and
     * 1.7 s with the emulator throttled to 1.5 CPUs, so this is headroom for
     * a stall, not the expected time.
     *
     * The server-side request log is the check for the first phase, not a
     * counter snapshot: the old instance's refetch can reach the server
     * after `recreate()` begins, so "one more `/api/v9/pages`" would be satisfied
     * by the wrong activity. Only the new instance upgrades `/api/v9/realtime`,
     * and its `/api/v9/pages` follows that upgrade. `/api/v9/me` is no marker for
     * it (#676): since #159 it is a background check sent alongside the
     * channel, so it reaches the server before or after the new instance's
     * `/api/v9/pages`, and waiting for it to come first timed out whenever it
     * came second.
     */
    private fun awaitLibraryReloadAfterRecreation(requestsBeforeRecreate: Int) {
        fun requestsSinceRecreate() = requestPaths.drop(requestsBeforeRecreate)

        fun reloadedLibraryRequested(): Boolean {
            val since = requestsSinceRecreate()
            val channel = since.indexOf("/api/v9/realtime")
            return channel >= 0 && since.subList(channel + 1, since.size).contains("/api/v9/pages")
        }
        waitUntilOrFail(
            step = "the recreated activity to open its library channel and refetch the library",
            observed = { "requests since recreate: ${requestsSinceRecreate()}" },
        ) { reloadedLibraryRequested() }

        val lastCheck = AtomicReference("none")
        waitUntilOrFail(
            step = "page-tile-page_old to be displayed after the refetch",
            observed = { "last check: ${lastCheck.get()}" },
        ) {
            runCatching {
                composeRule
                    .onNodeWithTag("page-tile-page_old", useUnmergedTree = true)
                    .assertIsDisplayed()
                true
            }.getOrElse { error ->
                lastCheck.set(error.message?.lineSequence()?.firstOrNull() ?: error.javaClass.simpleName)
                false
            }
        }
    }

    // `waitUntil`, but a timeout names the step and what was observed, so a CI
    // failure carries its own diagnosis rather than "condition not satisfied".
    private fun waitUntilOrFail(
        step: String,
        observed: () -> String,
        condition: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = REQUEST_BUDGET_MS, condition = condition)
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Timed out after $REQUEST_BUDGET_MS ms waiting for $step; ${observed()}", timeout)
        }
    }

    private fun openPage(pageId: String) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                composeRule
                    .onNodeWithTag("page-tile-$pageId", useUnmergedTree = true)
                    .assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
        composeRule.onNodeWithTag("page-tile-$pageId", useUnmergedTree = true).performClick()
    }

    private fun openPaletteAndAssertSelectedStyle(
        color: String,
        width: String,
    ) {
        composeRule.onNodeWithTag("drawing-tool").performClick()
        assertSelectedStyle(color, width)
    }

    private fun assertSelectedStyle(
        color: String,
        width: String,
    ) {
        composeRule.onNodeWithTag("tool-palette").assertIsDisplayed()
        composeRule.onNodeWithTag("swatch-$color").assertIsSelected()
        composeRule.onNodeWithTag("tool-width-value").assertTextEquals(width)
    }

    private fun closePaletteAndReturnToLibrary() {
        composeRule.onNodeWithTag("drawing-tool").performClick()
        composeRule.onNodeWithTag("tool-palette").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Back to library").performClick()
    }

    private fun pageIsBefore(
        firstId: String,
        secondId: String,
    ): Boolean =
        runCatching {
            val first = composeRule.onNodeWithTag("page-tile-$firstId").getUnclippedBoundsInRoot()
            val second = composeRule.onNodeWithTag("page-tile-$secondId").getUnclippedBoundsInRoot()
            first.precedes(second)
        }.getOrDefault(false)

    private fun testDispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestPaths.add(request.url.encodedPath)
                return when (request.url.encodedPath) {
                    "/api/v9/me" -> jsonResponse("""{"sub":"test-user","email":"test@example.com"}""")
                    "/api/v9/pages" -> {
                        pageListRequests.incrementAndGet()
                        jsonResponse(pageListJson())
                    }
                    "/api/v9/realtime" ->
                        MockResponse
                            .Builder()
                            .webSocketUpgrade(
                                object : WebSocketListener() {
                                    override fun onOpen(
                                        webSocket: WebSocket,
                                        response: okhttp3.Response,
                                    ) {
                                        // Reference first: a test that waits on
                                        // the counter then reads the reference
                                        // must not see the previous socket.
                                        librarySocket.set(webSocket)
                                        realtimeUpgrades.incrementAndGet()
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
                    "/api/v9/pages/page_old/realtime",
                    "/api/v9/pages/page_new/realtime",
                    -> pageSocketResponse()
                    else -> MockResponse(code = 404)
                }
            }
        }

    private fun pageSocketResponse(): MockResponse =
        MockResponse
            .Builder()
            .webSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: okhttp3.Response,
                    ) {
                        webSocket.send("""{"type":"welcome","session_id":"editor","last_seq":0}""")
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        when {
                            text.contains("\"type\":\"subscribe\"") -> {
                                webSocket.send("""{"type":"synced","last_seq":0}""")
                                editorCaughtUp.countDown()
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

    private fun pageListJson(): String {
        val newer = pageJson("page_new", "Newer", "2026-07-15T09:00:00Z")
        val olderTimestamp = if (edited.get()) "2026-07-15T10:00:00Z" else "2026-07-15T08:00:00Z"
        val older = pageJson("page_old", "Older", olderTimestamp)
        val pages = if (edited.get()) "$older,$newer" else "$newer,$older"
        return """{"pages":[$pages]}"""
    }

    private fun pageJson(
        id: String,
        title: String,
        updatedAt: String,
    ): String = """{"id":"$id","title":"$title","created_at":"2026-07-15T07:00:00Z","updated_at":"$updatedAt"}"""
}

// OkHttp's default connect and read timeout, which `OkHttpApiClient` keeps:
// how long the app itself waits on one request before calling it failed.
private const val REQUEST_BUDGET_MS = 10_000L

private fun DpRect.precedes(other: DpRect): Boolean = top < other.top || (top == other.top && left < other.left)

private fun DpRect.width() = right - left

private fun jsonResponse(body: String): MockResponse =
    MockResponse
        .Builder()
        .code(200)
        .body(body)
        .addHeader("Content-Type", "application/json")
        .build()
