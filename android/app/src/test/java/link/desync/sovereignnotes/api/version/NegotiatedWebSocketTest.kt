package link.desync.sovereignnotes.api.version

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A realtime socket is dialled on the negotiated version's route (#404): the
 * handshake first when nothing is negotiated yet, and once more when the
 * upgrade is refused with the version-not-served error.
 */
class NegotiatedWebSocketTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val paths = CopyOnWriteArrayList<String>()
    private val events = LinkedBlockingQueue<String>()
    private val serverReceived = LinkedBlockingQueue<String>()

    // What the handshake lists, and how many upgrades are refused 426 first.
    @Volatile
    private var served = """{"versions":[{"version":"v10"}]}"""
    private val upgradesToRefuse = AtomicInteger(0)

    @Before
    fun start() {
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    paths += path
                    return when {
                        path == "/api/versions" -> MockResponse(code = 200, body = served)
                        upgradesToRefuse.getAndDecrement() > 0 ->
                            MockResponse(code = 426, body = """{"error":"version_not_served","version":"v10"}""")
                        else -> MockResponse.Builder().webSocketUpgrade(echoing()).build()
                    }
                }
            }
        server.start()
    }

    @After
    fun stop() {
        http.dispatcher.executorService.shutdown()
        server.close()
    }

    private fun echoing() =
        object : WebSocketListener() {
            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                serverReceived += text
                webSocket.send("echo:$text")
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(code, reason)
            }
        }

    private fun connection() = ApiConnection(http, server.url("/").toString().removeSuffix("/"), log = { events += "warn:$it" })

    private lateinit var handedToListener: WebSocket

    private fun listener() =
        object : WebSocketListener() {
            override fun onOpen(
                webSocket: WebSocket,
                response: Response,
            ) {
                handedToListener = webSocket
                events += "open"
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                events += text
            }

            override fun onClosed(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                events += "closed:$code"
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) {
                events += "failure:${response?.code}:${t.javaClass.simpleName}"
            }
        }

    private fun open(connection: ApiConnection): NegotiatedWebSocket =
        NegotiatedWebSocket(
            connection = connection,
            executor = http.dispatcher.executorService,
            request = { transport -> Request.Builder().url(transport.socketUrl(transport.routes.libraryChannel())).build() },
            open = http::newWebSocket,
            listener = listener(),
            unopened = Request.Builder().url(server.url("/")).build(),
        ).start()

    private fun await(event: String) {
        val got = events.poll(5, TimeUnit.SECONDS)
        assertEquals(event, got)
    }

    /** The socket is the session's first call: the handshake runs first, and what was sent meanwhile is not lost. */
    @Test
    fun aSocketOpenedBeforeAnythingIsNegotiatedHandshakesFirst() {
        val socket = open(connection())
        assertTrue("sending before it is open is accepted, as OkHttp accepts it", socket.send("subscribe"))

        await("open")
        await("echo:subscribe")
        assertEquals(listOf("/api/versions", "/api/v10/realtime"), paths)
        assertSame("the listener is handed the socket the caller holds", socket, handedToListener)

        assertTrue(socket.send("again"))
        await("echo:again")
        assertTrue(socket.close(1000, "done"))
        await("closed:1000")
    }

    @Test
    fun aSocketOpenedOnANegotiatedVersionDialsItAtOnce() {
        val connection = connection()
        connection.transport()
        paths.clear()

        open(connection)

        await("open")
        assertEquals("no second handshake", listOf("/api/v10/realtime"), paths)
    }

    /** §1.6 on an upgrade: refused as no longer served, the socket handshakes again and dials once more. */
    @Test
    fun anUpgradeRefusedAsNotServedRenegotiatesAndDialsAgainOnce() {
        val connection = connection()
        connection.transport()
        paths.clear()
        upgradesToRefuse.set(1)

        val socket = open(connection)
        socket.send("subscribe")

        // The change of version is logged, then the socket opens.
        val warning = events.poll(5, TimeUnit.SECONDS).orEmpty()
        assertTrue(warning, warning.startsWith("warn:the server stopped serving protocol v10"))
        await("open")
        await("echo:subscribe")
        assertEquals(listOf("/api/v10/realtime", "/api/versions", "/api/v10/realtime"), paths)
        assertEquals("sent once, on the socket that opened", "subscribe", serverReceived.poll(5, TimeUnit.SECONDS))
        assertEquals(null, serverReceived.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anUpgradeRefusedAgainAfterRenegotiatingFails() {
        val connection = connection()
        connection.transport()
        paths.clear()
        upgradesToRefuse.set(2)

        open(connection)

        val seen = generateSequence { events.poll(5, TimeUnit.SECONDS) }.first { it.startsWith("failure") }
        assertEquals("the incompatible-version error, not the 426 it arrived as", "failure:null:IncompatibleVersionException", seen)
        assertEquals("no third dial", listOf("/api/v10/realtime", "/api/versions", "/api/v10/realtime"), paths)
        assertEquals("the next call starts from a handshake", null, connection.negotiatedOrNull())
    }

    @Test
    fun aSocketWithNoVersionInCommonFailsWithTheIncompatibleVersionError() {
        served = """{"versions":[{"version":"v11"}]}"""

        open(connection())

        val seen = generateSequence { events.poll(5, TimeUnit.SECONDS) }.first { it.startsWith("failure") }
        assertEquals("failure:null:IncompatibleVersionException", seen)
        assertEquals("nothing was dialled", listOf("/api/versions"), paths)
    }

    /** Closed while its handshake was still running: nothing is dialled, and the close is reported. */
    @Test
    fun aSocketClosedBeforeItWasDialledIsReportedClosedAndNeverOpens() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val socket =
            NegotiatedWebSocket(
                connection = connection(),
                executor = { work ->
                    Thread {
                        gate.await()
                        work.run()
                    }.start()
                },
                request = { transport -> Request.Builder().url(transport.socketUrl(transport.routes.libraryChannel())).build() },
                open = http::newWebSocket,
                listener = listener(),
                unopened = Request.Builder().url(server.url("/")).build(),
            ).start()

        assertTrue(socket.close(1000, "page closed"))
        assertEquals("nothing more is accepted", false, socket.send("late"))
        gate.countDown()

        await("closed:1000")
        assertEquals("only the handshake reached the server", listOf("/api/versions"), paths)
    }
}
