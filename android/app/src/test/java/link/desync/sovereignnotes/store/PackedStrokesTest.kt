package link.desync.sovereignnotes.store

import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

// The device's packed stroke format (#666): what is stored is what is read.
class PackedStrokesTest {
    @Test
    fun strokesComeBackExactlyAsTheyWereStored() {
        val strokes =
            listOf(
                Stroke(
                    points =
                        listOf(
                            StrokePoint(512.3456787109375, -17.000000000000004, 0, pressure = 0.4627451002597809),
                            StrokePoint(1.0e-9, 4.0e12, 9_007_199_254_740_993, pressure = 0.0),
                            StrokePoint(3.0, 4.0, 16),
                        ),
                    id = "stroke_é✓",
                    style = StrokeStyle("solid_round", 2, SolidRoundParameters("#1565C0", 2.5, "butt", "bevel")),
                ),
                // Ink migrated up from the retired v1 style carries no pressure at all.
                Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)), id = "tap"),
                Stroke(points = emptyList(), id = "empty"),
            )

        assertEquals(strokes, unpackStrokes(packStrokes(strokes)))
    }

    @Test
    fun aBatchOfNoStrokesIsStillABatch() {
        assertEquals(emptyList<Stroke>(), unpackStrokes(packStrokes(emptyList())))
    }

    @Test
    fun aLayoutThisVersionDoesNotKnowIsRefusedNotMisread() {
        val packed = packStrokes(listOf(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0)), id = "s1")))
        packed[0] = 2

        assertThrows(IllegalStateException::class.java) { unpackStrokes(packed) }
    }
}
