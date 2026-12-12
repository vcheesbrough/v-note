package link.desync.sovereignnotes

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import link.desync.sovereignnotes.ink.PageTitle
import link.desync.sovereignnotes.model.PageSummary
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.time.Duration
import java.time.Instant

/**
 * #669: an open untitled page is named by its age, and the name keeps up
 * while the page stays open — it ages as the minutes pass, and an edit made
 * here makes it "just now". The clock is the test's, and the composition's
 * own clock drives the tick, so no test waits out real minutes.
 */
@RunWith(AndroidJUnit4::class)
class PageTitleTickInstrumentedTest {
    private val composeRule = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(composeRule)

    private var now: Instant = START

    @Test
    fun anOpenUntitledPagesNameAgesWhileItStaysOpen() {
        val page = untitled(updatedAt = START)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            PageTitle(page, editedHereAt = { null }, modifier = Modifier.testTag(TAG), clock = { now }, tickMillis = TICK_MILLIS)
        }
        title().assertTextEquals("just now")
        startTicking()

        now = START + Duration.ofMinutes(10)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        title().assertTextEquals("10 minutes ago")

        now = START + Duration.ofHours(3)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        title().assertTextEquals("3 hours ago")
    }

    @Test
    fun anEditMadeHereMakesTheNameJustNow() {
        val page = untitled(updatedAt = START - Duration.ofDays(3))
        val editedAt = mutableStateOf<Instant?>(null)
        composeRule.setContent {
            PageTitle(page, editedHereAt = { editedAt.value }, modifier = Modifier.testTag(TAG), clock = { now }, tickMillis = TICK_MILLIS)
        }
        title().assertTextEquals("3 days ago")

        composeRule.runOnIdle { editedAt.value = START }
        title().assertTextEquals("just now")
    }

    @Test
    fun aTitledPageKeepsItsTitle() {
        val page = untitled(updatedAt = START).copy(title = "Groceries")
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            PageTitle(page, editedHereAt = { START }, modifier = Modifier.testTag(TAG), clock = { now }, tickMillis = TICK_MILLIS)
        }
        title().assertTextEquals("Groceries")
        startTicking()

        now = START + Duration.ofDays(40)
        composeRule.mainClock.advanceTimeBy(TICK_MILLIS)
        title().assertTextEquals("Groceries")
    }

    private fun title() = composeRule.onNodeWithTag(TAG)

    // With the clock paused, the title's tick loop is launched by the first
    // frame, not by `setContent`: until a frame runs, no tick is counting, and
    // advancing exactly one tick from here would stop one frame short of it.
    private fun startTicking() = composeRule.mainClock.advanceTimeByFrame()

    private fun untitled(updatedAt: Instant) =
        PageSummary(id = "page_title", title = "", createdAt = updatedAt.toString(), updatedAt = updatedAt.toString())

    private companion object {
        const val TAG = "page-title"
        const val TICK_MILLIS = 1_000L
        val START: Instant = Instant.parse("2026-07-06T21:45:00Z")
    }
}
