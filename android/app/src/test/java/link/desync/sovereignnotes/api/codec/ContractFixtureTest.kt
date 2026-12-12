package link.desync.sovereignnotes.api.codec

import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.DrawingSettingsUpdate
import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.MeProfile
import link.desync.sovereignnotes.model.PEN_TOOL_ID
import link.desync.sovereignnotes.model.PageEvent
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.SOLID_ROUND_PRESSURE_STYLE_VERSION
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.model.ThumbnailMetadata
import link.desync.sovereignnotes.model.ToolPreset
import link.desync.sovereignnotes.telemetry.ConfigFetch
import link.desync.sovereignnotes.telemetry.parseConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every contract fixture, held against the Android codecs on the JVM (#337).
 *
 * Server payloads are decoded and compared with the model the app builds from
 * them; client payloads are encoded by the app and compared structurally with
 * the fixture. [everyContractFixtureIsAccountedFor] fails when a fixture is
 * added without an Android assertion, the way `crates/protocol/tests/schemas.rs`
 * fails when one is added without a schema.
 */
class ContractFixtureTest {
    @Test
    fun everyContractFixtureIsAccountedFor() {
        val onDisk =
            fixturesDir()
                .listFiles { file -> file.extension == "json" }
                .orEmpty()
                .map { it.name }
                .toSortedSet()
        assertEquals(ASSERTED_HERE + ASSERTED_ELSEWHERE, onDisk)
    }

    // ---- REST ----------------------------------------------------------------

    // #439: Android reads only the endpoint; it holds its own token.
    @Test
    fun telemetryConfigDecodesToItsEndpoint() {
        assertEquals(
            ConfigFetch.Configured("https://sovereign-notes-dev.desync.link"),
            parseConfig(fixture("telemetry-config.json").toString()),
        )
    }

    @Test
    fun meDecodes() {
        assertEquals(
            MeProfile(sub = "sovereign-notes-test-service-account", email = "test@example.com"),
            decodeMe(fixture("me.json")),
        )
    }

    @Test
    fun pageDecodes() {
        assertEquals(page(Paper.RuledMarginNarrow), decodePage(fixture("page.json")))
    }

    @Test
    fun pageListDecodes() {
        assertEquals(listOf(page(Paper.SquaredLarge)), decodePageList(fixture("pages.json")))
    }

    @Test
    fun createPageEncodesToTheFixture() {
        assertJsonEquals(fixture("create-page.json"), encodeCreatePage("Meeting notes", Paper.RuledWide))
    }

    /** An offline create carries the page id minted on the device (#159). */
    @Test
    fun createPageWithADeviceMintedIdMatchesTheContract() {
        assertJsonEquals(
            fixture("create-page-with-id.json"),
            encodeCreatePage("", Paper.None, id = "page_0123456789abcdef0123456789abcdef"),
        )
    }

    @Test
    fun createPageWithoutATitleOmitsTheKey() {
        assertJsonEquals(JSONObject("""{"paper":"none"}"""), encodeCreatePage(null, Paper.None))
    }

    /** The app authenticates its sockets with a bearer token and never asks for a ticket; the shape is still pinned. */
    @Test
    fun realtimeTicketKeepsItsShape() {
        val json = fixture("realtime-ticket.json")
        assertTrue(json.getString("ticket").startsWith("ticket_"))
        assertTrue(json.getString("expires_at").isNotEmpty())
    }

    // ---- Library channel -----------------------------------------------------

    @Test
    fun libraryEventsDecode() {
        assertEquals(
            LibraryEvent.PageCreated(page(Paper.None)),
            decodeLibraryEvent(fixture("library-event-page-created.json")),
        )
        assertEquals(
            LibraryEvent.PageDeleted(PAGE_ID),
            decodeLibraryEvent(fixture("library-event-page-deleted.json")),
        )
        assertEquals(
            LibraryEvent.PageThumbnailUpdated(
                PAGE_ID,
                ThumbnailMetadata.Available(4, "/api/pages/$PAGE_ID/thumbnails/4"),
            ),
            decodeLibraryEvent(fixture("library-event-page-thumbnail-updated.json")),
        )
        assertEquals(
            LibraryEvent.PageUpdated(PAGE_ID, "2026-07-22T23:59:00Z"),
            decodeLibraryEvent(fixture("library-event-page-updated.json")),
        )
    }

    // #631: the bin's listing and its two library events carry `binnedAt`
    // exactly when the page is in the bin.
    @Test
    fun binListAndBinEventsDecode() {
        val binned =
            PageSummary(
                id = PAGE_ID,
                title = "Meeting notes",
                createdAt = CREATED_AT,
                updatedAt = "2026-06-10T22:05:00Z",
                thumbnail = ThumbnailMetadata.Available(3, "/api/pages/$PAGE_ID/thumbnails/3"),
                paper = Paper.RuledNarrow,
                binnedAt = "2026-11-27T21:00:00Z",
            )
        assertEquals(
            listOf(binned.copy(paper = Paper.None)),
            decodePageList(fixture("bin.json")),
        )
        assertEquals(
            LibraryEvent.PageBinned(binned),
            decodeLibraryEvent(fixture("library-event-page-binned.json")),
        )
        assertEquals(
            LibraryEvent.PageRestored(binned.copy(binnedAt = null)),
            decodeLibraryEvent(fixture("library-event-page-restored.json")),
        )
        assertNull(decodePage(fixture("page.json")).binnedAt)
    }

    // ---- The user's drawing settings (#260) ---------------------------------

    @Test
    fun drawingSettingsDecode() {
        val settings = decodeDrawingSettings(fixture("drawing-settings.json"))
        assertEquals(fixtureSettings(), settings)
        assertEquals("the pen is found by its id", BLUE_PEN, settings.pen)
        // The device keeps them in the same form.
        assertJsonEquals(fixture("drawing-settings.json"), encodeDrawingSettings(settings).toString())
    }

    @Test
    fun aDrawingSettingsUpdateEncodesToTheFixture() {
        val update =
            DrawingSettingsUpdate(
                clientId = "3f2b8c1e-6a4d-4e0b-9c57-1d2e3f4a5b6c",
                clientSeq = 12,
                tools = listOf(ToolPreset(PEN_TOOL_ID, BLUE_PEN)),
                newPagePaper = Paper.RuledWide,
            )
        val encoded = encodeDrawingSettingsUpdate(update)
        assertJsonEquals(fixture("drawing-settings-update.json"), encoded.toString())
        assertEquals("and reads back, for the copy kept until it is answered", update, decodeDrawingSettingsUpdate(encoded))
    }

    /** What an update does not change is left out, never sent as `null`. */
    @Test
    fun aDrawingSettingsUpdateNamesOnlyWhatItChanges() {
        val paperOnly = DrawingSettingsUpdate(clientId = "client-0001", clientSeq = 1, newPagePaper = Paper.SquaredSmall)
        assertJsonEquals(
            JSONObject("""{"client_id":"client-0001","client_seq":1,"new_page_paper":"squared-small"}"""),
            encodeDrawingSettingsUpdate(paperOnly).toString(),
        )
        assertEquals(paperOnly, decodeDrawingSettingsUpdate(encodeDrawingSettingsUpdate(paperOnly)))
    }

    @Test
    fun theDrawingSettingsEventDecodes() {
        assertEquals(
            LibraryEvent.DrawingSettingsChanged(fixtureSettings()),
            decodeLibraryEvent(fixture("library-event-drawing-settings-changed.json")),
        )
    }

    private fun fixtureSettings() =
        DrawingSettings(revision = 7, tools = listOf(ToolPreset(PEN_TOOL_ID, BLUE_PEN)), newPagePaper = Paper.RuledWide)

    // #631: empty bin names the pages it confirmed, and is answered with the
    // ones it deleted — the same shape both ways.
    @Test
    fun pageIdsEncodeAndDecodeToTheFixture() {
        val ids = listOf("page_01j00000000000000000000000", "page_01j00000000000000000000001")
        assertJsonEquals(fixture("page-ids.json"), encodeEmptyBin(ids))
        assertEquals(ids, decodePageIds(fixture("page-ids.json")))
    }

    // #631: the page channel's bin notices, and the definitive class for a
    // permanently deleted page.
    @Test
    fun binPageMessagesDecode() {
        assertEquals(
            PageEvent.PageBinned("2026-11-27T21:00:00Z"),
            decodePageEvent(fixture("page-server-page-binned.json")),
        )
        assertEquals(PageEvent.PageRestored, decodePageEvent(fixture("page-server-page-restored.json")))
        assertEquals(
            PageEvent.Failure(
                code = "page_deleted",
                message = "this page was permanently deleted",
                clientMutationId = "batch_01j00000000000000000000000",
            ),
            decodePageEvent(fixture("page-server-error-page-deleted.json")),
        )
    }

    @Test
    fun everyThumbnailStatusDecodes() {
        assertEquals(ThumbnailMetadata.Empty, decodeThumbnail(JSONObject("""{"status":"empty"}""")))
        assertEquals(
            ThumbnailMetadata.Generating(2),
            decodeThumbnail(JSONObject("""{"status":"generating","source_seq":2}""")),
        )
        assertEquals(
            ThumbnailMetadata.Failed(2),
            decodeThumbnail(JSONObject("""{"status":"failed","source_seq":2}""")),
        )
    }

    // ---- Page channel: server → client ----------------------------------------

    @Test
    fun welcomeDecodes() {
        assertEquals(
            PageEvent.Welcome(
                sessionId = "session_abcdef0123456789",
                lastSeq = 2,
                paper = Paper.SquaredSmall,
            ),
            decodePageEvent(fixture("page-server-welcome.json")),
        )
    }

    // Protocol v8 retired the edit lease (#630): its messages are no longer
    // part of the contract, so the codec has no event for them.
    @Test
    fun retiredLeaseMessagesDecodeToNothing() {
        for (retired in listOf(
            """{"type":"lease-granted"}""",
            """{"type":"lease-denied","holder":"session_b"}""",
            """{"type":"lease-changed","holder":"session_b"}""",
        )) {
            assertNull(retired, decodePageEvent(JSONObject(retired)))
        }
    }

    @Test
    fun paperChangedDecodes() {
        assertEquals(
            PageEvent.PaperChanged(Paper.RuledMarginNarrow, 3),
            decodePageEvent(fixture("page-server-paper-changed.json")),
        )
    }

    @Test
    fun strokeBatchMessageDecodes() {
        assertEquals(
            PageEvent.StrokeBatch(
                seq = 1,
                clientBatchId = BATCH_A,
                strokes = listOf(v1Stroke("stroke_server_1", point(10, 20, 0), point(30, 25, 16))),
            ),
            decodePageEvent(fixture("page-server-stroke-batch.json")),
        )
    }

    // The coalesced replay frame (#323): one message carrying every surviving
    // batch, every tombstone batch, and the head `seq`.
    @Test
    fun pageReplayMessageDecodes() {
        assertEquals(
            PageEvent.PageReplay(
                pageId = "page_01j00000000000000000000000",
                lastSeq = 2,
                batches =
                    listOf(
                        PageEvent.StrokeBatch(
                            seq = 1,
                            clientBatchId = BATCH_A,
                            strokes = listOf(v1Stroke("stroke_server_1", point(10, 20, 0), point(30, 25, 16))),
                        ),
                        PageEvent.StrokeBatch(
                            seq = 2,
                            clientBatchId = BATCH_B,
                            strokes = listOf(v1Stroke("stroke_server_2", point(5, 60, 0), point(80, 90, 16))),
                        ),
                    ),
                tombstones =
                    listOf(
                        PageEvent.TombstoneBatch(
                            revision = 1,
                            clientMutationId = "erase_cccccccccccccccccccccccc",
                            strokeIds = listOf("stroke_server_erased"),
                        ),
                    ),
            ),
            decodePageEvent(fixture("page-server-page-replay.json")),
        )
    }

    // A replay written before tombstones joined the snapshot still decodes,
    // with no tombstones rather than a parse failure.
    @Test
    fun pageReplayWithoutTombstonesDecodesToNone() {
        val decoded =
            decodePageEvent(
                JSONObject("""{"type":"page-replay","page_id":"page_1","last_seq":0,"batches":[]}"""),
            )
        assertEquals(PageEvent.PageReplay("page_1", 0, emptyList(), emptyList()), decoded)
    }

    @Test
    fun unknownServerMessagesAreIgnored() {
        assertNull(decodePageEvent(JSONObject("""{"type":"from-the-future"}""")))
    }

    // ---- Ink -------------------------------------------------------------------

    @Test
    fun strokeBatchDecodes() {
        assertEquals(
            PageEvent.StrokeBatch(
                seq = 1,
                clientBatchId = BATCH_A,
                strokes = listOf(v1Stroke("stroke_batch_1", point(10, 20, 0), point(30, 25, 16))),
            ),
            decodeStrokeBatch(fixture("stroke-batch.json")),
        )
    }

    @Test
    fun pageReplayBatchesDecode() {
        val replay = fixture("page-replay.json")
        val batchesJson = replay.getJSONArray("batches")
        val batches = (0 until batchesJson.length()).map { decodeStrokeBatch(batchesJson.getJSONObject(it)) }
        assertEquals(listOf(1L, 2L), batches.map { it.seq })
        assertEquals(
            listOf(listOf("stroke_replay_1"), listOf("stroke_replay_2", "stroke_replay_3")),
            batches.map { batch -> batch.strokes.map { it.id } },
        )
        assertEquals(replay.getLong("last_seq"), batches.last().seq)

        // Delete-wins is applied server-side, so nothing the tombstones name
        // may appear in the batches the client is handed.
        val tombstonesJson = replay.getJSONArray("tombstones")
        val erased =
            (0 until tombstonesJson.length())
                .flatMap { index ->
                    val ids = tombstonesJson.getJSONObject(index).getJSONArray("stroke_ids")
                    (0 until ids.length()).map { ids.getString(it) }
                }.toSet()
        assertEquals(setOf("stroke_replay_erased"), erased)
        assertTrue(batches.none { batch -> batch.strokes.any { it.id in erased } })
    }

    @Test
    fun v1StrokeDecodesAndEncodesBackToTheFixture() {
        val json = fixture("stroke.json")
        val stroke = decodeStroke(json)
        assertEquals(
            v1Stroke("stroke_fixture_1", point(10, 20, 0), point(30, 25, 16), point(50, 40, 32)),
            stroke,
        )
        assertJsonEquals(json, encodeStroke(stroke).toString())
    }

    @Test
    fun pressureStrokeDecodesAndEncodesBackToTheFixture() {
        val json = fixture("stroke-pressure.json")
        val stroke = decodeStroke(json)
        assertEquals(
            Stroke(
                points =
                    listOf(
                        point(10, 20, 0, pressure = 0.0),
                        point(30, 25, 16, pressure = 0.5),
                        point(50, 40, 32, pressure = 1.0),
                        point(70, 55, 48),
                    ),
                id = "stroke_pressure_fixture_1",
                style =
                    StrokeStyle(
                        styleVersion = SOLID_ROUND_PRESSURE_STYLE_VERSION,
                        parameters = SolidRoundParameters(width = 8.0),
                    ),
            ),
            stroke,
        )
        // The trailing point's pressure stays absent on the wire, never `null`.
        assertJsonEquals(json, encodeStroke(stroke).toString())
    }

    // ---- Page channel: client → server ----------------------------------------

    @Test
    fun subscribeEncodesToTheFixture() {
        assertJsonEquals(fixture("page-client-subscribe.json"), encodeSubscribe(0))
    }

    @Test
    fun setPaperEncodesToTheFixture() {
        assertJsonEquals(
            fixture("page-client-set-paper.json"),
            encodeSetPaper("paper_fixture_1", Paper.RuledMarginNarrow),
        )
    }

    @Test
    fun commitBatchEncodesToTheFixture() {
        assertJsonEquals(
            fixture("page-client-commit-batch.json"),
            encodeCommitBatch(
                "batch_cccccccccccccccccccccccc",
                listOf(v1Stroke("stroke_commit_1", point(1, 2, 0), point(3, 4, 10))),
            ),
        )
    }

    /** No fixture exists for this; its wire type is pinned by the Rust schema gate. */
    @Test
    fun tombstoneMessageEncodes() {
        assertJsonEquals(
            JSONObject("""{"type":"commit-tombstones","client_mutation_id":"erase_1","stroke_ids":["s1","s2"]}"""),
            encodeCommitTombstones("erase_1", listOf("s1", "s2")),
        )
    }

    // ---- Helpers ---------------------------------------------------------------

    private fun page(paper: Paper): PageSummary =
        PageSummary(
            id = PAGE_ID,
            title = "Meeting notes",
            createdAt = CREATED_AT,
            updatedAt = CREATED_AT,
            thumbnail = ThumbnailMetadata.Empty,
            paper = paper,
        )

    private fun point(
        x: Int,
        y: Int,
        t: Long,
        pressure: Double? = null,
    ): StrokePoint = StrokePoint(x.toDouble(), y.toDouble(), t, pressure)

    private fun v1Stroke(
        id: String,
        vararg points: StrokePoint,
    ): Stroke = Stroke(points = points.toList(), id = id, style = StrokeStyle())

    /** Key order and integer-vs-double spelling are not part of the contract; structure and values are. */
    private fun assertJsonEquals(
        expected: JSONObject,
        actual: String,
    ) {
        assertEquals(plain(expected), plain(JSONObject(actual)))
    }

    private fun plain(value: Any?): Any? =
        when (value) {
            is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
            is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
            is Number -> value.toDouble()
            JSONObject.NULL -> null
            else -> value
        }

    private fun fixture(name: String): JSONObject {
        val file = File(fixturesDir(), name)
        assertTrue("fixture exists: ${file.absolutePath}", file.exists())
        return JSONObject(file.readText())
    }

    private fun fixturesDir(): File = File(File(System.getProperty("user.dir")).parentFile.parentFile, "contracts/fixtures")

    private companion object {
        val BLUE_PEN = StrokeStyle(parameters = SolidRoundParameters(color = "#1E3A8A", width = 6.5))

        const val PAGE_ID = "page_01j00000000000000000000000"
        const val CREATED_AT = "2026-06-10T22:00:00Z"
        const val BATCH_A = "batch_aaaaaaaaaaaaaaaaaaaaaaaa"
        const val BATCH_B = "batch_bbbbbbbbbbbbbbbbbbbbbbbb"

        val ASSERTED_HERE =
            setOf(
                "bin.json",
                "create-page.json",
                "create-page-with-id.json",
                "drawing-settings-update.json",
                "drawing-settings.json",
                "library-event-drawing-settings-changed.json",
                "library-event-page-binned.json",
                "library-event-page-created.json",
                "library-event-page-deleted.json",
                "library-event-page-restored.json",
                "library-event-page-thumbnail-updated.json",
                "library-event-page-updated.json",
                "me.json",
                "page-client-commit-batch.json",
                "page-client-set-paper.json",
                "page-client-subscribe.json",
                "page-replay.json",
                "page-server-error-page-deleted.json",
                "page-server-page-binned.json",
                "page-server-page-replay.json",
                "page-server-page-restored.json",
                "page-server-paper-changed.json",
                "page-server-stroke-batch.json",
                "page-server-welcome.json",
                "page-ids.json",
                "page.json",
                "pages.json",
                "realtime-ticket.json",
                "stroke-batch.json",
                "stroke-pressure.json",
                "stroke.json",
                "telemetry-config.json",
            )

        // health and meta: FixtureTest. paper-geometry: ink/PaperGeometryTest.
        // The handshake fixtures (#404) are held against the app in
        // `api/version/VersionSelectionTest` and `ApiConnectionTest`.
        val ASSERTED_ELSEWHERE =
            setOf(
                "health.json",
                "meta.json",
                "paper-geometry.json",
                "version-not-served.json",
                "versions-request.json",
                "versions.json",
            )
    }
}
