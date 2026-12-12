package link.desync.sovereignnotes

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import link.desync.sovereignnotes.library.PageThumbnails
import link.desync.sovereignnotes.library.PageTile
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.ThumbnailMetadata
import link.desync.sovereignnotes.store.ThumbnailCache
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * A page tile's thumbnail is written on the main thread although its fetch
 * runs on IO (#465).
 *
 * The composition runs on an [UnconfinedTestDispatcher] on purpose: that is
 * the old test harness's dispatcher, which resumes a coroutine on whatever
 * thread woke it. Without the tile's main-thread pin the bitmap state was
 * written, and its snapshot change applied, on the IO worker the fetch
 * finished on — the path that crashed the suite with "Detected multithreaded
 * access to SnapshotStateObserver". [SnapshotThreadGuard] fails the test if
 * that happens; the v2 rule's own dispatcher would hide it.
 */
@RunWith(AndroidJUnit4::class)
class PageTileThreadInstrumentedTest {
    private val composeRule = createComposeRule(UnconfinedTestDispatcher())

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(composeRule)

    private val fetches = AtomicInteger(0)

    @Test
    fun aThumbnailFetchedOnIoIsAppliedOnTheMainThread() {
        val page =
            PageSummary(
                id = PAGE_ID,
                title = "Thumbnail",
                createdAt = "2026-10-19T00:00:00Z",
                updatedAt = "2026-10-19T00:00:00Z",
                thumbnail = ThumbnailMetadata.Available(sourceSeq = 1, url = "/thumbnails/$PAGE_ID.png"),
            )

        composeRule.setContent {
            PageTile(
                thumbnails = ioThumbnails(),
                page = page,
                editPending = false,
                thumbnailUnavailable = false,
                now = Instant::now,
                onOpen = {},
                onDelete = {},
            )
        }

        // The tile turns red only once the fetched bitmap has been written
        // and drawn, so the write the guard checks has happened by then.
        composeRule.waitUntil(timeoutMillis = 10_000) {
            runCatching {
                val pixels = composeRule.onNodeWithTag("page-tile-$PAGE_ID").captureToImage().toPixelMap()
                pixels[pixels.width / 2, pixels.height / 2] == Color.Red
            }.getOrDefault(false)
        }
        composeRule.waitForIdle()
        check(fetches.get() == 1) { "expected one thumbnail fetch, saw ${fetches.get()}" }
    }

    // Serves a solid red PNG from an IO thread, as OkHttpApiClient does, into
    // a cache of this test's own that starts empty.
    private fun ioThumbnails(): PageThumbnails {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = ThumbnailCache(File(context.cacheDir, "page-tile-thread-test"))
        cache.clear()
        return PageThumbnails(
            fetch = {
                withContext(Dispatchers.IO) {
                    fetches.incrementAndGet()
                    Result.success(solidPng(android.graphics.Color.RED))
                }
            },
            cache = cache,
        )
    }

    private companion object {
        const val PAGE_ID = "page_thumb"
    }
}

/** A solid [color] PNG the size of the server's thumbnails. */
internal fun solidPng(color: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(THUMBNAIL_WIDTH, THUMBNAIL_HEIGHT, Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(color)
    return ByteArrayOutputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }
}

private const val THUMBNAIL_WIDTH = 240
private const val THUMBNAIL_HEIGHT = 160
