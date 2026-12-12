package link.desync.sovereignnotes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.store.Edit
import link.desync.sovereignnotes.store.LocalStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * #659 on device: a tile's image is kept on disk, so it is drawn after a
 * restart with the server out of reach, and a page edited offline says its
 * image is behind until the edit syncs.
 *
 * The server is a MockWebServer on loopback, and "offline" is that server
 * shut down: every request then fails at the transport, as it does in
 * airplane mode. The image is a solid red PNG, so a red tile is a tile
 * showing the image and nothing else is.
 */
@RunWith(AndroidJUnit4::class)
class ThumbnailOfflineInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient
    private var serverClosed = false

    private val libraryChannel = AtomicReference<WebSocket?>(null)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = LocalStore.shared(context)

    private val environmentRule =
        object : ExternalResource() {
            override fun before() {
                server = MockWebServer()
                server.dispatcher = dispatcher()
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val serverUrl = server.url("/").toString().removeSuffix("/")
                tokenStore = TokenStore(context)
                tokenStore.clear()
                tokenStore.saveTokens(
                    accessToken = "access-token",
                    refreshToken = "refresh-token",
                    accessTokenExpiryEpochSeconds = System.currentTimeMillis() / 1000 + 3600,
                )
                MainActivity.apiClientFactory = { tokens, authRepository ->
                    // The identity provider is out of reach as well: refreshing fails.
                    object : ApiClient by OkHttpApiClient(serverUrl, tokens, authRepository) {
                        override suspend fun refreshSession(): Boolean = false
                    }.also { apiClient = it }
                }
            }

            override fun after() {
                MainActivity.apiClientFactory = null
                if (::apiClient.isInitialized) apiClient.shutdown()
                if (::tokenStore.isInitialized) tokenStore.clear()
                if (::server.isInitialized && !serverClosed) server.close()
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environmentRule).around(composeRule)

    @Test
    fun aTileKeepsItsImageAfterARestartWithTheServerOutOfReach() {
        awaitImage()

        goOffline()
        // Relaunch with nothing listening on the server's address: whatever
        // the tile shows now can only have come from the device.
        composeRule.activityRule.scenario.recreate()

        awaitTag("sync-status-offline")
        awaitImage()
        assertEquals("a page with nothing owed is not marked", 0, pendingMarkers())
    }

    @Test
    fun aPageEditedOfflineKeepsItsOldImageAndSaysTheEditIsPending() {
        awaitImage()
        assertEquals("nothing is pending while nothing is owed", 0, pendingMarkers())
        goOffline()

        // An edit made on this device that cannot reach the server.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            store.outbox.enqueue(PAGE_ID, Edit.SetPaper("paper_offline", Paper.RuledWide))
        }

        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) { pendingMarkers() == 1 }
        awaitImage()

        // Still marked, and still drawn, after a restart offline.
        composeRule.activityRule.scenario.recreate()
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) { pendingMarkers() == 1 }
        awaitImage()
    }

    @Test
    fun aPermanentlyDeletedPagesImageLeavesTheDevice() {
        awaitImage()
        assertNotNull("the image is on the device", store.thumbnails.readAny(PAGE_ID))

        val channel = checkNotNull(libraryChannel.get()) { "the library channel never opened" }
        channel.send("""{"type":"page-deleted","page_id":"$PAGE_ID"}""")

        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            composeRule.onAllNodesWithTag("page-tile-$PAGE_ID").fetchSemanticsNodes().isEmpty()
        }
        // Deleted off the main thread, so a moment after the tile goes.
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) { store.thumbnails.readAny(PAGE_ID) == null }
    }

    // The tile shows the server's image: its centre is the PNG's red.
    private fun awaitImage() {
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            runCatching {
                val pixels = composeRule.onNodeWithTag("page-tile-$PAGE_ID").captureToImage().toPixelMap()
                pixels[pixels.width / 2, pixels.height / 2] == Color.Red
            }.getOrDefault(false)
        }
    }

    private fun pendingMarkers(): Int =
        composeRule
            .onAllNodesWithTag("page-pending-$PAGE_ID", useUnmergedTree = true)
            .fetchSemanticsNodes()
            .size

    private fun awaitTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun goOffline() {
        server.close()
        serverClosed = true
    }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                when (request.url.encodedPath) {
                    "/api/v10/me" -> json("""{"sub":"thumbnail-user","email":"test@example.com"}""")
                    "/api/v10/pages" ->
                        json(
                            """{"pages":[{"id":"$PAGE_ID","title":"",""" +
                                """"created_at":"2026-11-25T00:00:00Z","updated_at":"2026-11-25T00:00:00Z",""" +
                                """"thumbnail":{"status":"available","source_seq":3,"url":"$THUMBNAIL_URL"}}]}""",
                        )
                    THUMBNAIL_URL ->
                        MockResponse
                            .Builder()
                            .code(200)
                            .addHeader("Content-Type", "image/png")
                            .body(Buffer().write(solidPng(android.graphics.Color.RED)))
                            .build()
                    "/api/v10/realtime" -> MockResponse.Builder().webSocketUpgrade(libraryListener()).build()
                    else -> MockResponse(code = 404)
                }
        }

    private fun libraryListener() =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: Response,
            ) {
                libraryChannel.set(webSocket)
            }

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
        const val PAGE_ID = "page_thumbnail"
        const val THUMBNAIL_URL = "/api/v10/pages/$PAGE_ID/thumbnails/3"
        const val TIMEOUT_MILLIS = 15_000L
    }
}
