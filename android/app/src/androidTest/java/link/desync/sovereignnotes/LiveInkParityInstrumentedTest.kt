package link.desync.sovereignnotes

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import link.desync.sovereignnotes.ink.InkGeometry
import link.desync.sovereignnotes.ink.LIVE_RIBBON_CHUNK_SEGMENTS
import link.desync.sovereignnotes.ink.LiveInkGeometry
import link.desync.sovereignnotes.ink.buildInkGeometry
import link.desync.sovereignnotes.ink.drawInkGeometry
import link.desync.sovereignnotes.model.SOLID_ROUND_PRESSURE_STYLE_VERSION
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val SIDE_PX = 360
private const val LIVE = "live-ink"
private const val COMMITTED = "committed-ink"

// Larger than any antialiasing rounding between two rasterizations of the
// same area, far smaller than a seam: two fills meeting at an antialiased
// edge leave its pixels about a quarter lighter.
private const val CHANNEL_TOLERANCE = 0.06f

/**
 * #318 acceptance 3: no pop at pen-up. The live stroke is built chunk by chunk
 * as it grows, and it must rasterize as the committed single-contour ribbon
 * does, or the stroke visibly changes when the pen lifts.
 *
 * Both are drawn through the real Compose/HWUI pipeline side by side, the
 * live one advanced frame by frame exactly as the live layer advances it, and
 * the captures are compared pixel for pixel.
 */
@RunWith(AndroidJUnit4::class)
class LiveInkParityInstrumentedTest {
    private val composeRule = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(composeRule)

    @Test
    fun aShortStrokeLooksTheSameLiveAndCommitted() {
        val points = List(6) { i -> StrokePoint(60.0 + i * 40.0, 180.0 + i * 6.0, i * 8L, 0.2 + i * 0.15) }

        val tail = drawBoth(points)

        assertEquals("a short stroke is all tail", points.size, tail)
        assertSamePixels()
    }

    @Test
    fun aLongStrokeLooksTheSameLiveAndCommitted() {
        // A spiral with tight inner turns, so the ribbon folds over itself and
        // pressure varies all the way along it.
        val points =
            List(420) { i ->
                val angle = i / 9.0
                val radius = 18.0 + i * 0.36
                StrokePoint(
                    x = SIDE_PX / 2.0 + cos(angle) * radius,
                    y = SIDE_PX / 2.0 + sin(angle) * radius,
                    t = i * 4L,
                    pressure = 0.5 + 0.5 * sin(i / 13.0),
                )
            }

        val tail = drawBoth(points)

        assertTrue("the long stroke was chunked: tail=$tail", tail <= LIVE_RIBBON_CHUNK_SEGMENTS + 1)
        assertSamePixels()
    }

    private fun style() =
        StrokeStyle(
            styleVersion = SOLID_ROUND_PRESSURE_STYLE_VERSION,
            parameters = SolidRoundParameters(color = "#000000", width = 14.0),
        )

    /**
     * Shows the committed stroke beside the live one, advances the live one to
     * the whole stroke, and returns how many vertices its last frame rebuilt.
     */
    private fun drawBoth(points: List<StrokePoint>): Int {
        val style = style()
        val committed = checkNotNull(buildInkGeometry(points, style))
        assertTrue("the stroke is a ribbon, not a dot", committed is InkGeometry.Ribbon)
        val live = LiveInkGeometry()
        val shown = mutableIntStateOf(1)
        var lastTail = 0
        composeRule.setContent {
            val side = with(LocalDensity.current) { SIDE_PX.toDp() }
            Column {
                Canvas(Modifier.size(side).testTag(COMMITTED)) {
                    drawRect(Color.White)
                    drawInkGeometry(committed, Color.Black)
                }
                Canvas(Modifier.size(side).testTag(LIVE)) {
                    drawRect(Color.White)
                    // The live layer's own call: the whole list so far, every frame.
                    live.geometry(points.subList(0, shown.intValue), style)?.let { drawInkGeometry(it, Color.Black) }
                    lastTail = live.lastTailVertices
                }
            }
        }
        // A few points per frame, as coalesced stylus samples arrive.
        while (shown.intValue < points.size) {
            composeRule.runOnIdle { shown.intValue = minOf(points.size, shown.intValue + 3) }
            composeRule.waitForIdle()
        }
        composeRule.waitForIdle()
        return lastTail
    }

    private fun assertSamePixels() {
        val committed = capture(COMMITTED)
        val live = capture(LIVE)
        assertEquals(committed.width, live.width)
        assertEquals(committed.height, live.height)

        var ink = 0
        var differing = 0
        var worst = 0f
        for (y in 0 until committed.height) {
            for (x in 0 until committed.width) {
                val expected = committed[x, y]
                val actual = live[x, y]
                if (expected.red < 0.5f) ink += 1
                val diff =
                    maxOf(
                        abs(expected.red - actual.red),
                        abs(expected.green - actual.green),
                        abs(expected.blue - actual.blue),
                    )
                if (diff > 0f) differing += 1
                worst = maxOf(worst, diff)
            }
        }
        assertTrue("the committed stroke drew ink: $ink pixels", ink > 500)
        assertTrue(
            "live differs from committed by up to $worst in $differing of $ink ink pixels",
            worst <= CHANNEL_TOLERANCE,
        )
    }

    // `captureToImage` goes through PixelCopy, which can time out on a cold
    // emulator (#356); retry rather than read a failure as a pixel result.
    private fun capture(tag: String): PixelMap {
        var captured: PixelMap? = null
        composeRule.waitUntil(5_000) {
            captured = runCatching { composeRule.onNodeWithTag(tag).captureToImage().toPixelMap() }.getOrNull()
            captured != null
        }
        return checkNotNull(captured)
    }
}
