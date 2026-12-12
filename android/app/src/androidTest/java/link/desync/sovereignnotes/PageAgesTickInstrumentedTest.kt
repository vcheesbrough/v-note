package link.desync.sovereignnotes

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.library.PageThumbnails
import link.desync.sovereignnotes.library.ServerHealthProbe
import link.desync.sovereignnotes.model.MeProfile
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.store.ThumbnailCache
import link.desync.sovereignnotes.ui.rememberTickingNow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant

/**
 * #672: the library and the bin show page ages — a tile's age, an untitled
 * page's name, when a page went to the bin — and those ages move on while the
 * screen stays open. Each screen keeps one ticking clock, not one per page.
 * The clock is the test's, and the composition's own clock drives the tick, so
 * no test waits out real minutes.
 */
@RunWith(AndroidJUnit4::class)
class PageAgesTickInstrumentedTest {
    private val composeRule = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(composeRule)

    private var now: Instant = START
    private var clockReads = 0

    private val clock: () -> Instant = {
        clockReads += 1
        now
    }

    @Test
    fun libraryTileAgesMoveOnWhileTheLibraryStaysOpen() {
        val pages = listOf(untitled("page_a"), untitled("page_b"), untitled("page_c"))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { Library(pages) }
        pages.forEach { age(it).assertTextEquals("just now") }
        startTicking()

        val readsBeforeTick = clockReads
        now = START + Duration.ofMinutes(10)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        pages.forEach { age(it).assertTextEquals("10 minutes ago") }
        // One clock for the screen: a tick reads it once, however many tiles.
        assertEquals(1, clockReads - readsBeforeTick)

        now = START + Duration.ofHours(3)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        pages.forEach { age(it).assertTextEquals("3 hours ago") }
    }

    @Test
    fun theMoveToBinDialogNamesAnUntitledPageByItsCurrentAge() {
        val page = untitled("page_a")
        composeRule.setContent { Library(listOf(page)) }
        composeRule.onNodeWithContentDescription("Delete page").performClick()
        composeRule.onNodeWithText("just now moves to the bin. You can restore it from there.").assertExists()

        now = START + Duration.ofHours(3)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        composeRule.onNodeWithText("3 hours ago moves to the bin. You can restore it from there.").assertExists()
    }

    @Test
    fun binAgesMoveOnWhileTheBinStaysOpen() {
        val pages = listOf(binned("page_a"), binned("page_b"))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { Bin(pages) }
        pages.forEach {
            binTitle(it).assertTextEquals("2 hours ago")
            binnedAt(it).assertTextEquals("Moved to the bin just now")
        }
        startTicking()

        val readsBeforeTick = clockReads
        now = START + Duration.ofMinutes(10)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        pages.forEach {
            binTitle(it).assertTextEquals("2 hours ago")
            binnedAt(it).assertTextEquals("Moved to the bin 10 minutes ago")
        }
        assertEquals(1, clockReads - readsBeforeTick)

        now = START + Duration.ofHours(2)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        pages.forEach {
            binTitle(it).assertTextEquals("4 hours ago")
            binnedAt(it).assertTextEquals("Moved to the bin 2 hours ago")
        }
    }

    @Test
    fun theDeletePermanentlyDialogNamesAnUntitledPageByItsCurrentAge() {
        val page = binned("page_a")
        composeRule.setContent { Bin(listOf(page)) }
        composeRule.onNodeWithTag("bin-delete-${page.id}", useUnmergedTree = true).performClick()
        composeRule.onNodeWithText("2 hours ago and all its ink will be deleted. This can't be undone.").assertExists()

        now = START + Duration.ofHours(2)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        composeRule.onNodeWithText("4 hours ago and all its ink will be deleted. This can't be undone.").assertExists()
    }

    // A clock that starts ticking (an open page whose title was just cleared)
    // reads the time at once, not a tick later: until then it would show the
    // time it was first composed at.
    @Test
    fun aClockThatStartsTickingReadsTheTimeAtOnce() {
        val ticks = mutableStateOf(false)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            val shown by rememberTickingNow(clock, TICK_MILLIS, ticks.value)
            Text(shown.toString(), modifier = Modifier.testTag(CLOCK_TAG))
        }
        startTicking()
        shownTime().assertTextEquals(START.toString())

        now = START + Duration.ofMinutes(10)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS * 3)
        shownTime().assertTextEquals(START.toString())

        composeRule.runOnUiThread { ticks.value = true }
        // Two frames: one restarts the clock, the next shows what it read.
        // Both are far short of a tick, so no tick can have read it.
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.mainClock.advanceTimeByFrame()
        shownTime().assertTextEquals(now.toString())
    }

    private fun shownTime() = composeRule.onNodeWithTag(CLOCK_TAG)

    @androidx.compose.runtime.Composable
    private fun Library(pages: List<PageSummary>) {
        AppScreen(
            thumbnails = thumbnails(),
            healthProbe = ServerHealthProbe(baseUrl = "http://localhost", check = { Result.success(Unit) }),
            sessionState = SessionState.SignedIn(MeProfile(sub = "owner", email = null)),
            onSignIn = {},
            onSignOut = {},
            onReload = {},
            pages = pages,
            libraryError = null,
            onCreatePage = {},
            onOpenPage = {},
            onDeletePage = {},
            clock = clock,
            ageTickMillis = TICK_MILLIS,
        )
    }

    @androidx.compose.runtime.Composable
    private fun Bin(pages: List<PageSummary>) {
        BinScreen(
            thumbnails = thumbnails(),
            pages = pages,
            error = null,
            onBack = {},
            onRestore = {},
            onDeletePermanently = {},
            onEmptyBin = {},
            clock = clock,
            ageTickMillis = TICK_MILLIS,
        )
    }

    private fun age(page: PageSummary) = composeRule.onNodeWithTag("page-updated-${page.id}", useUnmergedTree = true)

    private fun binTitle(page: PageSummary) = composeRule.onNodeWithTag("bin-title-${page.id}", useUnmergedTree = true)

    private fun binnedAt(page: PageSummary) = composeRule.onNodeWithTag("bin-binned-at-${page.id}", useUnmergedTree = true)

    // With the clock paused, a screen's tick loop is launched by the first
    // frame, not by `setContent`: until a frame runs, no tick is counting, and
    // advancing exactly one tick from here would stop one frame short of it.
    private fun startTicking() = composeRule.mainClock.advanceTimeByFrame()

    // Empty thumbnails never reach the server; the cache is this test's own.
    private fun thumbnails(): PageThumbnails {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return PageThumbnails(
            fetch = { Result.failure(IOException("no server in this test")) },
            cache = ThumbnailCache(File(context.cacheDir, "page-ages-tick-test")),
        )
    }

    private fun untitled(id: String) = PageSummary(id = id, title = "", createdAt = START.toString(), updatedAt = START.toString())

    // Last edited two hours before it went to the bin, and binned at START.
    private fun binned(id: String): PageSummary {
        val edited = (START - Duration.ofHours(2)).toString()
        return PageSummary(id = id, title = "", createdAt = edited, updatedAt = edited, binnedAt = START.toString())
    }

    private companion object {
        const val TICK_MILLIS = 1_000L
        const val CLOCK_TAG = "ticking-now"
        val START: Instant = Instant.parse("2026-07-06T21:45:00Z")
    }
}
