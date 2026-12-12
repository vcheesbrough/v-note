package link.desync.sovereignnotes.api.version

import link.desync.sovereignnotes.api.HttpStatusException
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * The handshake against a server (#404): the first call negotiates, the
 * result is kept, and a failure is not. These are the client tests the
 * `api-versioning` skill says protect the contract — do not weaken them.
 */
class ApiConnectionTest {
    private val server = MockWebServer()
    private val warnings = mutableListOf<String>()

    @Before
    fun start() = server.start()

    @After
    fun stop() = server.close()

    private fun connection() =
        ApiConnection(
            http = OkHttpClient(),
            baseUrl = server.url("/").toString().removeSuffix("/"),
            decorate = { builder, route -> builder.header("X-Route", route.template) },
            log = { warnings += it },
        )

    private fun serves(vararg versions: String) =
        server.enqueue(MockResponse(code = 200, body = """{"versions":[${versions.joinToString(",") { """{"version":"$it"}""" }}]}"""))

    private fun fixture(name: String): String {
        val repo = File(System.getProperty("user.dir")).parentFile.parentFile
        return File(repo, "contracts/fixtures/$name").readText()
    }

    @Test
    fun theFirstCallHandshakesAndTheResultIsKept() {
        serves("v10")
        val connection = connection()
        assertNull("nothing is negotiated before the first call", connection.negotiatedOrNull())

        val transport = connection.transport()

        assertEquals(ApiVersion.V10, transport.version)
        val handshake = server.takeRequest()
        assertEquals("POST", handshake.method)
        assertEquals("/api/versions", handshake.url.encodedPath)
        assertEquals(
            "the request lists what this build speaks",
            JSONObject(fixture("versions-request.json")).toString(),
            JSONObject(handshake.body?.utf8().orEmpty()).toString(),
        )
        assertEquals("decorated like the app's own requests", "/api/versions", handshake.headers["X-Route"])

        assertSame("the next call reuses it", transport, connection.transport())
        assertSame(transport, connection.negotiatedOrNull())
        assertEquals("one handshake", 1, server.requestCount)
        assertEquals(emptyList<String>(), warnings)
    }

    /** A server a version ahead that still serves v10, about to retire it: the app connects, and says so. */
    @Test
    fun aServerNewerThanThisBuildConnectsAndADeprecatedVersionWarns() {
        server.enqueue(MockResponse(code = 200, body = fixture("versions.json")))

        val transport = connection().transport()

        assertEquals(ApiVersion.V10, transport.version)
        val warning = warnings.single()
        assertTrue(warning, warning.contains("v10 is deprecated"))
        assertTrue("the warning carries the date", warning.contains("2027-06-01T00:00:00Z"))
    }

    @Test
    fun noVersionInCommonAbortsWithBothListsAndIsAskedAgainNextTime() {
        serves("v12", "v11")
        serves("v10")
        val connection = connection()

        try {
            connection.transport()
            fail("nothing is in common")
        } catch (incompatible: IncompatibleVersionException) {
            assertEquals(listOf("v10"), incompatible.client)
            assertEquals(listOf("v12", "v11"), incompatible.server)
        }
        assertNull("a failed handshake is not kept", connection.negotiatedOrNull())
        assertEquals("the failure is said where it will be seen", 1, warnings.size)

        // The server has since been given v10 back (or the app was updated).
        assertEquals(ApiVersion.V10, connection.transport().version)
        assertEquals(2, server.requestCount)
    }

    /**
     * A server from before versions has no handshake: it serves exactly the
     * unversioned protocol, which this build does not speak. Such a server
     * answers the handshake's POST with 405 — the path falls to its static
     * SPA fallback, which answers only GET — or with 404 when it runs without
     * one.
     */
    @Test
    fun aServerWithNoHandshakeIsIncompatible() {
        for (status in listOf(405, 404)) {
            server.enqueue(MockResponse(code = status))

            try {
                connection().transport()
                fail("an unversioned server (HTTP $status) is not one this build speaks to")
            } catch (incompatible: IncompatibleVersionException) {
                assertEquals(emptyList<String>(), incompatible.server)
                assertEquals(ApiVersion.wireNames, incompatible.client)
            }
        }
    }

    @Test
    fun aHandshakeTheServerFailsIsAnHttpFailureAndNotKept() {
        server.enqueue(
            MockResponse
                .Builder()
                .code(503)
                .addHeader("X-Request-Id", "req-1")
                .build(),
        )
        serves("v10")
        val connection = connection()

        try {
            connection.transport()
            fail("a 503 is not a version list")
        } catch (failure: HttpStatusException) {
            assertEquals(503, failure.code)
            assertEquals("req-1", failure.requestId)
        }
        assertEquals(ApiVersion.V10, connection.transport().version)
    }

    /** A captive portal's page, answered 200: not a version list, and not an exception on the caller's coroutine. */
    @Test
    fun aHandshakeAnswerThatIsNotAVersionListFailsLikeAnUnreachableServer() {
        for (body in listOf("<html>Sign in to the wifi</html>", """{"hello":"world"}""", """{"versions":[{"name":"v10"}]}""")) {
            server.enqueue(MockResponse(code = 200, body = body))
            try {
                connection().transport()
                fail("'$body' is not a version list")
            } catch (unusable: IOException) {
                assertTrue(unusable.message.orEmpty().contains("not a version list"))
            }
        }
    }

    @Test
    fun anUnreachableServerIsAnIoFailure() {
        val connection = connection()
        server.close()

        try {
            connection.transport()
            fail("nothing is listening")
        } catch (_: IOException) {
            assertNull(connection.negotiatedOrNull())
        }
    }

    /** §1.6: told the version is no longer served, the app handshakes once more, and says the version changed. */
    @Test
    fun renegotiatingHandshakesAgainAndLogsTheChange() {
        serves("v10")
        serves("v10")
        val connection = connection()
        val refused = connection.transport()

        val fresh = connection.renegotiate(refused)

        assertNotSame("a re-handshake obtains a new transport; it never rebinds one", refused, fresh)
        assertSame(fresh, connection.negotiatedOrNull())
        assertEquals("two handshakes", 2, server.requestCount)
        assertTrue(warnings.single(), warnings.single().contains("stopped serving protocol v10; now using v10"))
    }

    /** Two calls refused at once renegotiate once between them. */
    @Test
    fun aCallRefusedAfterAnotherAlreadyRenegotiatedUsesWhatThatOneGot() {
        serves("v10")
        serves("v10")
        val connection = connection()
        val refused = connection.transport()
        val fresh = connection.renegotiate(refused)

        assertSame(fresh, connection.renegotiate(refused))
        assertEquals("no third handshake", 2, server.requestCount)
    }

    @Test
    fun aRenegotiationThatFindsNothingInCommonAborts() {
        serves("v10")
        serves("v11")
        val connection = connection()
        val refused = connection.transport()

        try {
            connection.renegotiate(refused)
            fail("the server moved on")
        } catch (incompatible: IncompatibleVersionException) {
            assertEquals(listOf("v11"), incompatible.server)
        }
        assertNull("the refused transport is not kept either", connection.negotiatedOrNull())
    }

    /** The retry was refused too: what the server lists it does not serve, and the app stops there. */
    @Test
    fun aVersionRefusedAgainAfterRenegotiatingIsDropped() {
        serves("v10")
        serves("v10")
        val connection = connection()
        val fresh = connection.renegotiate(connection.transport())

        val abort = connection.refusedAgain(fresh)

        assertEquals(listOf("v10"), abort.client)
        // Not "the server serves none": it listed the version.
        assertTrue(abort.message, abort.message.orEmpty().endsWith("The app speaks v10; the server lists v10 but does not serve it."))
        assertNull("the next call starts from a handshake", connection.negotiatedOrNull())
        assertTrue(warnings.last(), warnings.last().contains("lists protocol v10 but does not serve it"))
    }
}
