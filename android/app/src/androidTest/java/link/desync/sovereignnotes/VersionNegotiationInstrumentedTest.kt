package link.desync.sovereignnotes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.ConnectionFailure
import link.desync.sovereignnotes.api.LibraryEventListener
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.api.PageEventListener
import link.desync.sovereignnotes.api.version.ApiVersion
import link.desync.sovereignnotes.api.version.IncompatibleVersionException
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.PageEvent
import link.desync.sovereignnotes.sync.ErrorClass
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * #404: the app's real API client against a server that speaks the version
 * handshake. The handshake reaches the server here ([TestNetwork.answersHandshake]
 * is off), which records every request it is sent.
 *
 * - every operation the client has travels on the routes of the version the
 *   handshake selected, for each version this build speaks, and the handshake
 *   is asked once;
 * - a version the server stops serving mid-session is negotiated again, once,
 *   and the refused call repeated on the new answer;
 * - a server that keeps refusing the version it lists fails the call rather
 *   than looping;
 * - with no version in common nothing is sent to the API at all.
 *
 * The negotiation itself is unit-tested on the JVM (`api/version`).
 */
@RunWith(AndroidJUnit4::class)
class VersionNegotiationInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var apiClient: ApiClient

    // "METHOD path" of every request, in the order the server received them.
    private val received = Collections.synchronizedList(mutableListOf<String>())

    // The versions the handshake lists, most preferred first.
    @Volatile
    private var listed = listOf("v10")

    // The versions whose routes answer; any other gets the version-not-served error.
    @Volatile
    private var served = setOf("v10")

    @Before
    fun setUp() {
        TestNetwork.answersHandshake = false
        server = MockWebServer()
        server.dispatcher = dispatcher()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        tokenStore = TokenStore(context)
        tokenStore.clear()
        tokenStore.saveTokens(
            accessToken = "access-token",
            refreshToken = "refresh-token",
            accessTokenExpiryEpochSeconds = System.currentTimeMillis() / 1000 + 3600,
        )
        apiClient = newClient()
    }

    @After
    fun tearDown() {
        apiClient.shutdown()
        tokenStore.clear()
        server.close()
        TestNetwork.answersHandshake = true
    }

    private fun newClient(): ApiClient {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val authRepository =
            object : AuthRepository(context, AuthConfig.fromBuildConfig(), tokenStore) {
                override suspend fun refreshAccessTokenIfNeeded(force: Boolean): Boolean = true
            }
        return OkHttpApiClient(server.url("/").toString().removeSuffix("/"), tokenStore, authRepository)
    }

    @Test
    fun everyOperationTravelsOnTheNegotiatedVersionsRoutes() {
        for (version in ApiVersion.entries) {
            val name = version.wireName
            // A server that prefers a version this build has never heard of.
            listed = listOf("v9000", name)
            served = setOf("v9000", name)
            received.clear()
            apiClient.shutdown()
            apiClient = newClient()

            runBlocking {
                apiClient.fetchMe().getOrThrow()
                apiClient.listPages().getOrThrow()
                apiClient.createPage().getOrThrow()
                apiClient.deletePage("page_1").getOrThrow()
                apiClient.listBin().getOrThrow()
                apiClient.restorePage("page_1").getOrThrow()
                apiClient.deletePagePermanently("page_1").getOrThrow()
                apiClient.emptyBin(listOf("page_1")).getOrThrow()
                // A URL kept from before versions: fetched on this version's route all the same.
                apiClient.fetchThumbnail("/api/pages/page_1/thumbnails/7").getOrThrow()
            }
            openAndCloseLibrarySocket()
            openAndClosePageSocket()

            val root = "/api/$name"
            assertEquals(
                "every request of a session negotiated on $name",
                listOf(
                    "POST /api/versions",
                    "GET $root/me",
                    "GET $root/pages",
                    "POST $root/pages",
                    "DELETE $root/pages/page_1",
                    "GET $root/bin",
                    "POST $root/pages/page_1/restore",
                    "DELETE $root/bin/page_1",
                    "DELETE $root/bin",
                    "GET $root/pages/page_1/thumbnails/7",
                    "GET $root/realtime",
                    "GET $root/pages/page_1/realtime",
                ),
                received.toList(),
            )
        }
    }

    /** The first thing a client does is open its sockets: they negotiate too, before anything else did. */
    @Test
    fun aSocketOpenedFirstNegotiatesBeforeItDials() {
        openAndCloseLibrarySocket()

        assertEquals(listOf("POST /api/versions", "GET /api/v10/realtime"), received.toList())
    }

    @Test
    fun aServerThatKeepsRefusingTheVersionItListsFailsTheCallWithoutLooping() {
        runBlocking { apiClient.listPages().getOrThrow() }
        // The server is redeployed without v10 for a moment, then with it.
        served = emptySet()
        val refused = runBlocking { apiClient.listPages() }
        assertTrue("refused twice is a failed call", refused.exceptionOrNull() is IncompatibleVersionException)
        assertEquals(
            listOf(
                "POST /api/versions",
                "GET /api/v10/pages",
                // Refused: one handshake, one more attempt, and no third.
                "GET /api/v10/pages",
                "POST /api/versions",
                "GET /api/v10/pages",
            ),
            received.toList(),
        )

        // Nothing of the refused session is kept: the next call asks again.
        served = setOf("v10")
        received.clear()
        runBlocking { apiClient.listPages().getOrThrow() }
        assertEquals(listOf("POST /api/versions", "GET /api/v10/pages"), received.toList())
    }

    @Test
    fun aRefusedCallIsRepeatedOnTheNewAnswer() {
        runBlocking { apiClient.fetchMe().getOrThrow() }
        // One refusal, as when the request raced a deploy.
        synchronized(this) { refuseOnce = "/api/v10/pages" }
        received.clear()

        val pages = runBlocking { apiClient.listPages().getOrThrow() }

        assertEquals("First", pages.single().title)
        assertEquals(listOf("GET /api/v10/pages", "POST /api/versions", "GET /api/v10/pages"), received.toList())
    }

    @Test
    fun aSocketRefusedOnUpgradeNegotiatesAgainAndDialsOnce() {
        runBlocking { apiClient.fetchMe().getOrThrow() }
        synchronized(this) { refuseOnce = "/api/v10/realtime" }
        received.clear()

        openAndCloseLibrarySocket()

        assertEquals(listOf("GET /api/v10/realtime", "POST /api/versions", "GET /api/v10/realtime"), received.toList())
    }

    /** Refused, renegotiated and refused again: the socket says what a REST call says, not "HTTP 426". */
    @Test
    fun aSocketRefusedAgainFailsAsIncompatibleWithoutAThirdDial() {
        runBlocking { apiClient.fetchMe().getOrThrow() }
        served = emptySet()
        received.clear()

        assertEquals(ErrorClass.INCOMPATIBLE_VERSION, librarySocketFailure()?.errorClass)
        assertEquals(listOf("GET /api/v10/realtime", "POST /api/versions", "GET /api/v10/realtime"), received.toList())
    }

    @Test
    fun withNoVersionInCommonNothingReachesTheApi() {
        listed = listOf("v9000")
        served = setOf("v9000")

        val failure = runBlocking { apiClient.listPages() }.exceptionOrNull()

        assertTrue("an incompatible-version failure, got $failure", failure is IncompatibleVersionException)
        failure as IncompatibleVersionException
        assertEquals(ApiVersion.wireNames, failure.client)
        assertEquals(listOf("v9000"), failure.server)

        // The sockets say the same, as a connection failure the diagnostics can name.
        assertEquals(ErrorClass.INCOMPATIBLE_VERSION, librarySocketFailure()?.errorClass)

        assertEquals(listOf("POST /api/versions", "POST /api/versions"), received.toList())
    }

    // A path refused with the version-not-served error the next time it is asked, once.
    private var refuseOnce: String? = null

    @Synchronized
    private fun refusesOnce(path: String): Boolean = (refuseOnce == path).also { refused -> if (refused) refuseOnce = null }

    // Opens the library channel and returns the failure it reports.
    private fun librarySocketFailure(): ConnectionFailure? {
        val socketFailure = AtomicReference<ConnectionFailure?>()
        val failed = CountDownLatch(1)
        apiClient.openLibrarySocket(
            object : LibraryEventListener {
                override fun onEvent(event: LibraryEvent) = Unit

                override fun onError(message: String) = Unit

                override fun onConnectionFailure(failure: ConnectionFailure) {
                    socketFailure.set(failure)
                    failed.countDown()
                }

                override fun onClosed() = Unit
            },
        )
        assertTrue("the socket fails", failed.await(5, TimeUnit.SECONDS))
        return socketFailure.get()
    }

    private fun openAndCloseLibrarySocket() {
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val socket =
            apiClient.openLibrarySocket(
                object : LibraryEventListener {
                    override fun onOpen() = opened.countDown()

                    override fun onEvent(event: LibraryEvent) = Unit

                    override fun onError(message: String) = Unit

                    override fun onClosed() = closed.countDown()
                },
            )
        assertTrue("the library channel opens", opened.await(5, TimeUnit.SECONDS))
        socket?.close(1000, "test complete")
        assertTrue("the library channel closes", closed.await(5, TimeUnit.SECONDS))
    }

    private fun openAndClosePageSocket() {
        val welcomed = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val socket =
            apiClient.openPageSocket(
                "page_1",
                object : PageEventListener {
                    override fun onEvent(event: PageEvent) = welcomed.countDown()

                    override fun onError(message: String) = Unit

                    override fun onClosed() = closed.countDown()
                },
            )
        assertTrue("the page channel opens", welcomed.await(5, TimeUnit.SECONDS))
        socket?.close()
        assertTrue("the page channel closes", closed.await(5, TimeUnit.SECONDS))
    }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                received += "${request.method} $path"
                if (path == "/api/versions") {
                    return json("""{"versions":[${listed.joinToString(",") { """{"version":"$it"}""" }}]}""")
                }
                val version = path.removePrefix("/api/").substringBefore('/')
                if (version !in served || refusesOnce(path)) {
                    return json("""{"error":"version_not_served","version":"$version"}""", code = 426)
                }
                return operation(request.method, path.removePrefix("/api/$version"))
            }
        }

    // The server's operations, wherever a version mounts them.
    private fun operation(
        method: String,
        path: String,
    ): MockResponse =
        when ("$method $path") {
            "GET /me" -> json("""{"sub":"negotiation-user","email":"test@example.com"}""")
            "GET /pages", "GET /bin" -> json("""{"pages":[$PAGE]}""")
            "POST /pages" -> json("""{"page":$PAGE}""", code = 201)
            "POST /pages/page_1/restore" -> json("""{"page":$PAGE}""")
            "DELETE /pages/page_1", "DELETE /bin/page_1" -> MockResponse(code = 204)
            "DELETE /bin" -> json("""{"page_ids":["page_1"]}""")
            "GET /pages/page_1/thumbnails/7" ->
                MockResponse
                    .Builder()
                    .code(200)
                    .body("png")
                    .build()
            "GET /realtime" -> MockResponse.Builder().webSocketUpgrade(answeringCloses()).build()
            "GET /pages/page_1/realtime" -> MockResponse.Builder().webSocketUpgrade(welcoming()).build()
            else -> MockResponse(code = 404)
        }

    // A socket the app closes must be answered, or MockWebServer's close waits
    // on the half-closed connection and fails the test in teardown.
    private fun answeringCloses() =
        object : WebSocketListener() {
            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(code, reason)
            }
        }

    private fun welcoming() =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: okhttp3.Response,
            ) {
                webSocket.send("""{"type":"welcome","session_id":"negotiation","last_seq":0}""")
            }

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

    private companion object {
        const val PAGE =
            """{"id":"page_1","title":"First","created_at":"2026-06-10T22:00:00Z","updated_at":"2026-06-10T22:00:00Z"}"""
    }
}
