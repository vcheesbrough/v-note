package link.desync.sovereignnotes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/**
 * #404 on screen: what the user sees when the app and the server have no
 * protocol version in common.
 *
 * - At startup the app says so, and what to do about it, instead of an error
 *   it cannot explain; the session is kept, and Retry signs straight in once
 *   the server serves a version this build speaks.
 * - When the server retires the app's version mid-session, the sync status
 *   icon shows, and its details name the cause and the fix. Nothing is sent
 *   on routes the server no longer lists.
 *
 * The handshake reaches the server under test here
 * ([TestNetwork.answersHandshake] is off).
 */
@RunWith(AndroidJUnit4::class)
class IncompatibleVersionInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient

    // The one version the server lists and serves.
    @Volatile
    private var serving = "v9000"

    // "METHOD path" of every API request the server received.
    private val received = Collections.synchronizedList(mutableListOf<String>())

    // The server's end of the open library channel.
    private val libraryChannel = AtomicReference<WebSocket?>()

    private val environmentRule =
        object : ExternalResource() {
            override fun before() {
                TestNetwork.answersHandshake = false
                val context = InstrumentationRegistry.getInstrumentation().targetContext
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
                MainActivity.apiClientFactory = { store, _ ->
                    val refreshing =
                        object : AuthRepository(context, AuthConfig.fromBuildConfig(), store) {
                            override suspend fun refreshAccessTokenIfNeeded(force: Boolean): Boolean = !force
                        }
                    OkHttpApiClient(baseUrl, store, refreshing).also { apiClient = it }
                }
            }

            override fun after() {
                MainActivity.apiClientFactory = null
                if (::apiClient.isInitialized) apiClient.shutdown()
                if (::tokenStore.isInitialized) tokenStore.clear()
                if (::server.isInitialized) server.close()
                TestNetwork.answersHandshake = true
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environmentRule).around(composeRule)

    @Test
    fun anAppTooOldForTheServerSaysSoAndRecoversWhenTheServerServesItsVersion() {
        // Startup, against a server that serves only a version this build
        // has never heard of.
        awaitText("update the app", substring = true)
        assertNotNull("the session is kept", tokenStore.accessToken())
        assertEquals("only the handshake was asked", setOf("POST /api/versions"), received.toSet())

        serving = "v10"
        composeRule.onNodeWithText("Retry").performClick()
        awaitTag("create-page-button")

        // Mid-session, the server is redeployed without v10: the channel
        // drops, and its reconnect is refused.
        serving = "v9000"
        received.clear()
        composeRule.waitUntil(timeoutMillis = 10_000) { libraryChannel.get() != null }
        libraryChannel.get()?.close(1012, "service restart")

        awaitTag("sync-status-offline", timeoutMillis = 30_000)
        composeRule.onNodeWithTag("sync-status-offline").performClick()
        composeRule.onNodeWithTag("sync-status-details").assertIsDisplayed()
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithTag("sync-status-update-app").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("sync-status-error-class").assertTextEquals("Error: app out of date")
        composeRule.onNodeWithTag("sync-status-update-app").assertIsDisplayed()
        assertNotNull("still signed in", tokenStore.accessToken())
    }

    private fun awaitText(
        text: String,
        substring: Boolean = false,
    ) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitTag(
        tag: String,
        timeoutMillis: Long = 10_000,
    ) {
        composeRule.waitUntil(timeoutMillis = timeoutMillis) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                // `/health` is outside the versioned API.
                if (!path.startsWith("/api/")) return MockResponse(code = 200)
                received += "${request.method} $path"
                if (path == "/api/versions") return json("""{"versions":[{"version":"$serving"}]}""")
                val version = path.removePrefix("/api/").substringBefore('/')
                if (version != serving) return json("""{"error":"version_not_served","version":"$version"}""", code = 426)
                return when (path.removePrefix("/api/$version")) {
                    "/me" -> json("""{"sub":"version-user","email":"test@example.com"}""")
                    "/pages" -> json("""{"pages":[]}""")
                    "/realtime" -> MockResponse.Builder().webSocketUpgrade(libraryListener()).build()
                    else -> MockResponse(code = 404)
                }
            }
        }

    private fun libraryListener() =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: okhttp3.Response,
            ) {
                libraryChannel.set(webSocket)
            }

            // A socket the app closes must be answered, or MockWebServer's
            // close waits on the half-closed connection and fails the test in
            // teardown.
            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(code, reason)
            }
        }

    private fun json(
        body: String,
        code: Int = 200,
    ): MockResponse =
        MockResponse
            .Builder()
            .code(code)
            .body(body)
            .addHeader("Content-Type", "application/json")
            .build()
}
