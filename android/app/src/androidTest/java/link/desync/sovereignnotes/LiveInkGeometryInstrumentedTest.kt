package link.desync.sovereignnotes

import androidx.compose.ui.geometry.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import link.desync.sovereignnotes.ink.InkGeometry
import link.desync.sovereignnotes.ink.LIVE_RIBBON_CHUNK_SEGMENTS
import link.desync.sovereignnotes.ink.LiveInkGeometry
import link.desync.sovereignnotes.ink.buildInkGeometry
import link.desync.sovereignnotes.model.SOLID_ROUND_PRESSURE_STYLE_VERSION
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.cos
import kotlin.math.sin

/**
 * #318: the live stroke keeps one stroke's settled chunks in a retained path,
 * so recognising a new gesture is what stops them being drawn under the next
 * stroke. Each way a gesture can start over must leave exactly the geometry
 * [buildInkGeometry] gives the new stroke alone — a leftover chunk would show
 * as a larger outline.
 */
@RunWith(AndroidJUnit4::class)
class LiveInkGeometryInstrumentedTest {
    private val style = style(width = 10.0)
    private val first = spiral(count = 90, centreX = 100.0)

    // Longer than [first], so only the new first point can tell it apart.
    private val second = spiral(count = 300, centreX = 900.0)

    @Test
    fun aNewFirstPointWithNoEmptyFrameBetweenStartsOver() {
        val live = drawnLive(first)

        // Two strokes inside one frame: the list never showed empty.
        assertSameOutline(second, style, live.geometry(second, style))
    }

    @Test
    fun anEmptyFrameStartsOver() {
        val live = drawnLive(first)
        live.geometry(emptyList(), style)

        assertSameOutline(second, style, live.geometry(second, style))
    }

    @Test
    fun aShorterListStartsOver() {
        val live = drawnLive(first)
        // Same first point, fewer points: the settled chunks past it must go.
        val shorter = first.subList(0, 20)

        assertSameOutline(shorter, style, live.geometry(shorter, style))
        assertEquals(shorter.size, live.lastTailVertices)
    }

    @Test
    fun aNewStyleStartsOver() {
        val live = drawnLive(first)
        val wider = style(width = 24.0)

        assertSameOutline(first, wider, live.geometry(first, wider))
    }

    // The live geometry after drawing [points] a few at a time, chunked.
    private fun drawnLive(points: List<StrokePoint>): LiveInkGeometry {
        val live = LiveInkGeometry()
        var shown = 1
        while (shown < points.size) {
            shown = minOf(points.size, shown + 3)
            live.geometry(points.subList(0, shown), style)
        }
        assertTrue("the first stroke was chunked", live.lastTailVertices <= LIVE_RIBBON_CHUNK_SEGMENTS + 1)
        return live
    }

    private fun assertSameOutline(
        points: List<StrokePoint>,
        style: StrokeStyle,
        actual: InkGeometry?,
    ) {
        val expected = checkNotNull(buildInkGeometry(points, style))
        assertEquals("the same outline as the stroke alone", bounds(expected), bounds(checkNotNull(actual)))
    }

    private fun bounds(geometry: InkGeometry): Rect =
        when (geometry) {
            is InkGeometry.Ribbon -> geometry.path.getBounds()
            is InkGeometry.Dot -> error("expected a ribbon, got $geometry")
        }

    private fun style(width: Double) =
        StrokeStyle(
            styleVersion = SOLID_ROUND_PRESSURE_STYLE_VERSION,
            parameters = SolidRoundParameters(color = "#000000", width = width),
        )

    // A spiral growing outward, so a leftover chunk of a longer stroke always
    // reaches past the outline of a shorter one.
    private fun spiral(
        count: Int,
        centreX: Double,
    ): List<StrokePoint> =
        List(count) { i ->
            val angle = i / 9.0
            val radius = 12.0 + i * 0.4
            StrokePoint(centreX + cos(angle) * radius, 200.0 + sin(angle) * radius, i * 4L, 0.5 + 0.4 * sin(i / 7.0))
        }
}
