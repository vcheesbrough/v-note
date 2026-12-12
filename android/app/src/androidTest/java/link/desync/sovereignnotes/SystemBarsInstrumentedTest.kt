package link.desync.sovereignnotes

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * The app runs edge to edge on every Android version (#395; from Android 15
 * the system imposes it anyway, as the app targets SDK 36): the status bar
 * lies over the top of the window and the navigation bar (a tablet's taskbar)
 * over the bottom, or a side in landscape. What the user must see has to sit
 * inside what those bars leave clear (#210, #390, #395) — the top bar's
 * controls, the version watermark, and every screen below the top bar, which
 * lay half under the navigation bar. Edge to edge on both lanes, so neither
 * holds trivially.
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

    @Test
    fun theScreensStopShortOfTheNavigationBar() {
        val safe = safeArea()
        val content = composeRule.onNodeWithTag("app-content").fetchSemanticsNode().boundsInWindow

        // The top is the top bar's to inset (above): its ground runs up
        // behind the status bar on purpose.
        assertInside("screen area", content.copy(top = safe.top), safe)
    }

    @Test
    fun theWindowRunsEdgeToEdgeWithBarIconsThatShowOnTheLightApp() {
        val safe = safeArea()
        val topBar = composeRule.onNodeWithTag("top-bar").fetchSemanticsNode().boundsInWindow

        // The status bar has height and the top bar's ground fills it: the
        // window is drawn behind the bars, so the tests above have bite.
        assertTrue("the status bar must take room at the top, $safe", safe.top > 0f)
        assertTrue("the top bar's ground must run up behind the status bar, $topBar", topBar.top <= 0.5f)

        var lightStatusBar = false
        var lightNavigationBar = false
        composeRule.runOnUiThread {
            val window = composeRule.activity.window
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            lightStatusBar = controller.isAppearanceLightStatusBars
            lightNavigationBar = controller.isAppearanceLightNavigationBars
        }
        // "Light" appearance is dark icons: white ones vanished over the top bar.
        assertTrue("the status bar's icons must be dark", lightStatusBar)
        assertTrue("the navigation bar's buttons must be dark", lightNavigationBar)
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
