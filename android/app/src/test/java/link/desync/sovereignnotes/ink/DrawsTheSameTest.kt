package link.desync.sovereignnotes.ink

import link.desync.sovereignnotes.model.SOLID_ROUND_PRESSURE_STYLE_VERSION
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that stops the server's echo of this device's own stroke from
 * re-recording the whole committed layer (#318): a new list of the same ink is
 * not a change, anything the layer would draw differently is.
 */
class DrawsTheSameTest {
    @Test
    fun anEchoedCopyOfTheSameInkIsNotAChange() {
        val drawn = listOf(stroke("a"), stroke("b", points = twoPoints()))
        // The echo is decoded from the wire: equal strokes, new instances.
        val echoed = drawn.map { it.copy(points = it.points.map(StrokePoint::copy)) }

        assertTrue(drawsTheSame(drawn, echoed))
        assertTrue(drawsTheSame(drawn, drawn.toList()))
        assertTrue(drawsTheSame(emptyList(), emptyList()))
    }

    @Test
    fun aStrokeAddedOrRemovedIsAChange() {
        val drawn = listOf(stroke("a"), stroke("b"))

        assertFalse(drawsTheSame(drawn, drawn + stroke("c")))
        assertFalse(drawsTheSame(drawn, drawn.take(1)))
        assertFalse(drawsTheSame(drawn, listOf(stroke("a"), stroke("c"))))
    }

    @Test
    fun reorderedInkIsAChange() {
        assertFalse(drawsTheSame(listOf(stroke("a"), stroke("b")), listOf(stroke("b"), stroke("a"))))
    }

    @Test
    fun aRestyledOrRegrownStrokeIsAChange() {
        val drawn = listOf(stroke("a"))

        assertFalse(drawsTheSame(drawn, listOf(stroke("a", style = pressureStyle()))))
        assertFalse(drawsTheSame(drawn, listOf(stroke("a", points = twoPoints()))))
    }

    private fun stroke(
        id: String,
        style: StrokeStyle = StrokeStyle(),
        points: List<StrokePoint> = listOf(StrokePoint(x = 1.0, y = 0.0, t = 0)),
    ) = Stroke(id = id, style = style, points = points)

    private fun twoPoints() = listOf(StrokePoint(x = 1.0, y = 0.0, t = 0), StrokePoint(x = 9.0, y = 4.0, t = 16))

    private fun pressureStyle() =
        StrokeStyle(
            styleVersion = SOLID_ROUND_PRESSURE_STYLE_VERSION,
            parameters = SolidRoundParameters(width = 8.0),
        )
}
