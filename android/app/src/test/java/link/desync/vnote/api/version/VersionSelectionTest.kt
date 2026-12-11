package link.desync.vnote.api.version

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * The rules of protocol version negotiation (#404, agent-shared
 * `api-versioning`), with no server: what the app declares, how it selects
 * from a server's list, and where each version's operations live.
 */
class VersionSelectionTest {
    private fun served(vararg versions: Pair<String, String?>) = versions.map { (name, deprecatedAt) -> ServedVersion(name, deprecatedAt) }

    private fun fixture(name: String): String {
        val repo = File(System.getProperty("user.dir")).parentFile.parentFile
        return File(repo, "contracts/fixtures/$name").readText()
    }

    // Each dialer's routes, for the test that holds them to their version.
    private fun Dialer.everyRoute(): List<ApiRoute> =
        listOf(
            me(),
            pages(),
            page("page_1"),
            restorePage("page_1"),
            bin(),
            binnedPage("page_1"),
            thumbnail("page_1", "3"),
            telemetryConfig(),
            libraryChannel(),
            pageChannel("page_1"),
        )

    /**
     * For **every** declared version, each operation's path and template are
     * routes of that version. Iterates the enumeration, so a new version is
     * held to it without this test changing. What the server *received* is
     * asserted by `VersionNegotiationInstrumentedTest`.
     */
    @Test
    fun everyOperationOfEveryVersionIsOnThatVersionsRoutes() {
        for (version in ApiVersion.entries) {
            val transport = VersionedTransport.bind(version, "https://notes.example")
            assertEquals(version, transport.version)
            assertEquals("a dialer is its own version's", version, transport.routes.version)
            val root = "/api/${version.wireName}/"
            for (route in transport.routes.everyRoute()) {
                assertTrue("${route.path} is under $root", route.path.startsWith(root))
                assertTrue("${route.template} is under $root", route.template.startsWith(root))
                assertFalse("${route.path} is filled in", route.path.contains('{'))
            }
        }
    }

    @Test
    fun versionNamesAreDistinctAndWellFormed() {
        val names = ApiVersion.wireNames
        assertEquals("no version is declared twice", names.size, names.toSet().size)
        for (version in ApiVersion.entries) {
            assertTrue(version.wireName, Regex("v[1-9][0-9]{0,8}").matches(version.wireName))
            assertEquals(version, ApiVersion.named(version.wireName))
        }
        assertNull(ApiVersion.named("v8"))
    }

    @Test
    fun aTransportAddressesTheServerItWasBoundTo() {
        val transport = VersionedTransport.bind(ApiVersion.V9, "https://notes.example/")

        assertEquals("https://notes.example/api/v9/pages", transport.url(transport.routes.pages()))
        assertEquals("wss://notes.example/api/v9/realtime", transport.socketUrl(transport.routes.libraryChannel()))
        val local = VersionedTransport.bind(ApiVersion.V9, "http://127.0.0.1:8080")
        assertEquals("ws://127.0.0.1:8080/api/v9/pages/p1/realtime", local.socketUrl(local.routes.pageChannel("p1")))
    }

    /**
     * A thumbnail URL is kept on the device with the library, so it may have
     * been written for routes this session did not negotiate. Only the page
     * and revision are read from it; the request goes to the negotiated
     * version's own route.
     */
    @Test
    fun aThumbnailUrlWrittenForAnyRoutesIsFetchedOnTheNegotiatedOnes() {
        for (url in listOf("/api/pages/page_1/thumbnails/3", "/api/v9/pages/page_1/thumbnails/3", "/api/v12/pages/page_1/thumbnails/3")) {
            val (pageId, sourceSeq) = thumbnailParts(url) ?: return fail("$url is a thumbnail URL")
            val route = V9Dialer.thumbnail(pageId, sourceSeq)
            assertEquals("/api/v9/pages/page_1/thumbnails/3", route.path)
            assertEquals("/api/v9/pages/{page_id}/thumbnails/{source_seq}", route.template)
        }
        for (notAThumbnail in listOf("/api/v9/pages/page_1", "/api/v9/pages/page_1/thumbnails/", "/api/v9/pages/page_1/thumbnails/x", "")) {
            assertNull(notAThumbnail, thumbnailParts(notAThumbnail))
        }
    }

    @Test
    fun theHandshakeRequestListsWhatThisBuildSpeaksAsTheFixtureDoes() {
        assertEquals(JSONObject(fixture("versions-request.json")).toString(), JSONObject(encodeVersionsRequest()).toString())
    }

    /** The shared fixture: a server a version ahead that still serves v9, with a retirement date on it. */
    @Test
    fun aServerNewerThanThisBuildStillConnects() {
        val selected = selectVersion(decodeVersionsResponse(fixture("versions.json")))

        assertEquals(ApiVersion.V9, selected.version)
        // Selecting a deprecated version is a warning to raise, never a failure.
        assertEquals("2027-06-01T00:00:00Z", selected.deprecatedAt)
    }

    @Test
    fun aVersionWithNoRetirementDateIsSelectedWithoutAWarning() {
        assertEquals(Negotiated(ApiVersion.V9, null), selectVersion(served("v9" to null)))
        assertEquals(listOf(ServedVersion("v9", null)), decodeVersionsResponse("""{"versions":[{"version":"v9"}]}"""))
        assertEquals(
            "an explicit null is no date",
            listOf(ServedVersion("v9", null)),
            decodeVersionsResponse("""{"versions":[{"version":"v9","deprecated_at":null}]}"""),
        )
    }

    @Test
    fun theServersOrderDecidesAndUnknownVersionsArePassedOver() {
        assertEquals(ApiVersion.V9, selectVersion(served("v11" to null, "v10" to null, "v9" to null)).version)
    }

    @Test
    fun noVersionInCommonIsTheIncompatibleVersionErrorNamingBothLists() {
        try {
            selectVersion(served("v11" to null, "v10" to null))
            fail("nothing is in common")
        } catch (incompatible: IncompatibleVersionException) {
            assertEquals(listOf("v9"), incompatible.client)
            assertEquals(listOf("v11", "v10"), incompatible.server)
            assertEquals(
                "This app and the server have no protocol version in common — update the app. " +
                    "The app speaks v9; the server serves v11, v10.",
                incompatible.message,
            )
        }
    }

    @Test
    fun aServerWithNoHandshakeServesNothingThisBuildSpeaks() {
        val incompatible = noHandshake()
        assertEquals(listOf("v9"), incompatible.client)
        assertEquals(emptyList<String>(), incompatible.server)
        assertTrue(incompatible.message.orEmpty().endsWith("the server serves none."))
    }

    @Test
    fun versionNotServedIsRecognisedByStatusAndBodyTogether() {
        val body = fixture("version-not-served.json")
        assertTrue(isVersionNotServed(426, body))
        assertFalse("another status carrying the body", isVersionNotServed(404, body))
        assertFalse("the status without the body", isVersionNotServed(426, "Upgrade Required"))
        assertFalse(isVersionNotServed(426, """{"error":"other","version":"v8"}"""))
        // A refused upgrade's body cannot be read: there the status stands.
        assertTrue(isVersionNotServed(426, null))
        assertFalse(isVersionNotServed(403, null))
    }
}
