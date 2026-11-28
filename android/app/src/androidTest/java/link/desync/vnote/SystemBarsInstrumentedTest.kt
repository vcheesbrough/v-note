package link.desync.vnote

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * The app targets SDK 36, so from Android 15 its window runs edge to edge:
 * the status bar lies over the top of the content and the navigation bar (a
 * tablet's taskbar) over the bottom. What the user must see has to sit inside
 * what those bars leave clear (#210) — the top bar's controls (#390) and the
 * version watermark in the bottom corner, which lay half under the taskbar.
 *
 * Below Android 15 the window already stops short of the bars, so this holds
 * trivially on the API 29 lane; the API 36 lane is the one that bites.
 */
@RunWith(AndroidJUnit4::class)
class SystemBarsInstrumentedTest {
    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(composeRule)

    @Test
    fun theVersionWatermarkSitsClearOfTheNavigationBar() {
        val safe = safeArea()
        val watermark = composeRule.onNodeWithTag("version-watermark").fetchSemanticsNode().boundsInWindow

        assertInside("version watermark", watermark, safe)
    }

    @Test
    fun theTopBarControlsSitClearOfTheStatusBar() {
        val safe = safeArea()
        val menu = composeRule.onNodeWithContentDescription("Open main menu").fetchSemanticsNode().boundsInWindow
        val syncSlot = composeRule.onNodeWithTag("sync-status-slot").fetchSemanticsNode().boundsInWindow

        assertInside("main menu button", menu, safe)
        assertInside("sync status slot", syncSlot, safe)
    }

    /**
     * The part of the window no system bar or display cutout covers, in the
     * same window coordinates Compose reports bounds in. Insets are measured
     * from the window's own frame, which the decor view fills.
     */
    private fun safeArea(): Rect {
        composeRule.waitForIdle()
        var area = Rect.Zero
        composeRule.runOnUiThread {
            val decor = composeRule.activity.window.decorView
            val insets =
                checkNotNull(ViewCompat.getRootWindowInsets(decor)) { "the window has no insets yet" }
                    .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            area =
                Rect(
                    left = insets.left.toFloat(),
                    top = insets.top.toFloat(),
                    right = (decor.width - insets.right).toFloat(),
                    bottom = (decor.height - insets.bottom).toFloat(),
                )
        }
        return area
    }

    private fun assertInside(
        what: String,
        bounds: Rect,
        safe: Rect,
    ) {
        // Bounds are floats from a dp layout; half a pixel is rounding, not overlap.
        val slack = 0.5f
        assertTrue(
            "$what $bounds must lie inside the area the system bars leave clear, $safe",
            bounds.left >= safe.left - slack &&
                bounds.top >= safe.top - slack &&
                bounds.right <= safe.right + slack &&
                bounds.bottom <= safe.bottom + slack,
        )
    }
}
