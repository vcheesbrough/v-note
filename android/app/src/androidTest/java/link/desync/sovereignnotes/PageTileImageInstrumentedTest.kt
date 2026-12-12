package link.desync.sovereignnotes

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.api.ServerUnreachableException
import link.desync.sovereignnotes.library.PageThumbnails
import link.desync.sovereignnotes.library.PageTile
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.ThumbnailMetadata
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.store.ThumbnailCache
import link.desync.sovereignnotes.sync.ErrorClass
import link.desync.sovereignnotes.sync.SyncStatus
import link.desync.sovereignnotes.ui.LocalSyncUi
import link.desync.sovereignnotes.ui.SyncActions
import link.desync.sovereignnotes.ui.SyncUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * #659: which image a tile draws. A library error no longer blanks a tile
 * that has an image, only colours one that has none; and a tile showing an
 * older image because the server was out of reach asks again, by itself,
 * once the server is back.
 *
 * Images are solid colours, so the tile's centre says which one is drawn.
 */
@RunWith(AndroidJUnit4::class)
class PageTileImageInstrumentedTest {
    private val composeRule = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(composeRule)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cache = ThumbnailCache(File(context.cacheDir, "page-tile-image-test"))
    private val fetches = AtomicInteger(0)

    @Volatile
    private var serverReachable = true

    // The server's image for every revision is red.
    private val thumbnails =
        PageThumbnails(
            fetch = {
                fetches.incrementAndGet()
                if (serverReachable) {
                    Result.success(solidPng(android.graphics.Color.RED))
                } else {
                    Result.failure(ServerUnreachableException(IOException("offline")))
                }
            },
            cache = cache,
        )

    @Before
    fun emptyCache() {
        cache.clear()
    }

    @Test
    fun aLibraryErrorDoesNotBlankATileThatHasAnImage() {
        cache.write(PAGE_ID, 1, solidPng(android.graphics.Color.BLUE))
        serverReachable = false

        composeRule.setContent { Tile(available(1), thumbnailUnavailable = true) }

        awaitCentre { it == Color.Blue }
        assertEquals("the device's copy needed no server", 0, fetches.get())
    }

    @Test
    fun aLibraryErrorColoursATileThatHasNoImage() {
        serverReachable = false
        var errorColor = Color.Unspecified

        composeRule.setContent {
            errorColor = MaterialTheme.colorScheme.errorContainer
            Tile(available(1), thumbnailUnavailable = true)
        }

        // Ruled lines cross the card, so look down its centre for the fill.
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            fetches.get() > 0 && centreColumn().any { it == errorColor.toArgb() }
        }
        assertTrue("not drawn as a blank white card", centreColumn().none { it == Color.White.toArgb() })
    }

    @Test
    fun withoutALibraryErrorATileWithNoImageIsABlankCard() {
        serverReachable = false

        composeRule.setContent { Tile(available(1), thumbnailUnavailable = false) }

        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            fetches.get() > 0 && centreColumn().any { it == Color.White.toArgb() }
        }
    }

    @Test
    fun aTileShowingAnOlderImageOfflineLoadsTheCurrentOneOnceTheServerIsBack() {
        cache.write(PAGE_ID, 1, solidPng(android.graphics.Color.BLUE))
        serverReachable = false
        val status = SyncStatus(LocalStore.inMemory(context))
        composeRule.runOnUiThread { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }

        composeRule.setContent {
            CompositionLocalProvider(LocalSyncUi provides SyncUi(status, SyncActions())) {
                Tile(available(2), thumbnailUnavailable = false)
            }
        }
        // Revision 2 cannot be fetched: revision 1 stands in.
        awaitCentre { it == Color.Blue }

        // Back online. The thumbnail's state is what it was; nothing reloads
        // the tile but the server being within reach again.
        serverReachable = true
        composeRule.runOnUiThread { status.reportReachable() }

        awaitCentre { it == Color.Red }
    }

    /**
     * Losing the server must not touch a tile's image. The cache is best
     * effort, so a tile can hold an image with no file behind it; a reload on
     * going offline would then find nothing and blank the tile.
     */
    @Test
    fun aTileKeepsTheImageItHoldsWhenTheServerDropsOut() {
        val status = SyncStatus(LocalStore.inMemory(context))
        composeRule.setContent {
            CompositionLocalProvider(LocalSyncUi provides SyncUi(status, SyncActions())) {
                Tile(available(1), thumbnailUnavailable = false)
            }
        }
        awaitCentre { it == Color.Red }
        // The image is on screen only: nothing on the device, nothing to fetch.
        cache.clear()
        serverReachable = false

        composeRule.runOnUiThread { status.reportFailure("127.0.0.1", ErrorClass.OFFLINE, null) }
        composeRule.waitForIdle()

        assertEquals("going offline does not reload the tile", 1, fetches.get())
        awaitCentre { it == Color.Red }
    }

    @androidx.compose.runtime.Composable
    private fun Tile(
        thumbnail: ThumbnailMetadata,
        thumbnailUnavailable: Boolean,
    ) {
        PageTile(
            thumbnails = thumbnails,
            page =
                PageSummary(
                    id = PAGE_ID,
                    title = "",
                    createdAt = "2026-11-29T00:00:00Z",
                    updatedAt = "2026-11-29T00:00:00Z",
                    thumbnail = thumbnail,
                ),
            editPending = false,
            thumbnailUnavailable = thumbnailUnavailable,
            now = Instant::now,
            onOpen = {},
            onDelete = {},
        )
    }

    private fun available(sourceSeq: Long) = ThumbnailMetadata.Available(sourceSeq, "/api/v10/pages/$PAGE_ID/thumbnails/$sourceSeq")

    private fun pixels(): PixelMap = composeRule.onNodeWithTag("page-tile-$PAGE_ID").captureToImage().toPixelMap()

    private fun centreColumn(): List<Int> =
        runCatching {
            val map = pixels()
            (0 until map.height).map { y -> map[map.width / 2, y].toArgb() }
        }.getOrDefault(emptyList())

    private fun awaitCentre(matches: (Color) -> Boolean) {
        composeRule.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            runCatching {
                val map = pixels()
                matches(map[map.width / 2, map.height / 2])
            }.getOrDefault(false)
        }
    }

    private companion object {
        const val PAGE_ID = "page_image"
        const val TIMEOUT_MILLIS = 10_000L
    }
}
