package link.desync.sovereignnotes.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * The live ribbon (#318) is what keeps a frame's cost flat as the stroke grows,
 * and what keeps pen-up from changing the stroke. Both claims are about its
 * outline, which is plain arithmetic, so they are tested here on the JVM; the
 * rasterized result is `LiveInkParityInstrumentedTest`'s.
 */
class LiveRibbonTest {
    @Test
    fun aFrameRebuildsOnlyTheTailHoweverLongTheStrokeIs() {
        for (length in listOf(100, 1_000, 10_000)) {
            val ribbon = LiveRibbon()
            val settled = RecordingSink()
            var worstFrame = 0
            wavyStroke(length).forEach { (x, y, r) ->
                ribbon.add(x, y, r)
                if (ribbon.size >= 2) {
                    ribbon.settle(settled)
                    ribbon.emitTail(RecordingSink())
                    worstFrame = maxOf(worstFrame, ribbon.lastTailVertices)
                }
            }
            assertTrue(
                "a $length-point stroke rebuilt $worstFrame vertices in one frame",
                worstFrame <= LIVE_RIBBON_CHUNK_SEGMENTS + 1,
            )
            // Each vertex is settled once; only the chunk boundaries are
            // shared, so the settled work is linear in the stroke, not quadratic.
            assertTrue(
                "settled ${settled.vertexCount} outline vertices for $length points",
                settled.vertexCount <= 2 * (length + length / LIVE_RIBBON_CHUNK_SEGMENTS + 1),
            )
        }
    }

    @Test
    fun theLiveOutlineIsTheCommittedOutlineCutIntoChunks() {
        for (length in listOf(2, 3, LIVE_RIBBON_CHUNK_SEGMENTS + 1, LIVE_RIBBON_CHUNK_SEGMENTS + 2, 500)) {
            val points = wavyStroke(length)
            val live = liveOutline(points, framesEvery = 1)
            val committed = committedOutline(points)

            var from = 0
            for (contour in live) {
                val to = from + contour.size / 2 - 1
                assertEquals("left edge of $from..$to", committed.left.subList(from, to + 1), contour.subList(0, to - from + 1))
                assertEquals(
                    "right edge of $from..$to",
                    (to downTo from).map { committed.right[it] },
                    contour.subList(to - from + 1, contour.size),
                )
                from = to
            }
            assertEquals("the chunks reach the last point of $length", length - 1, from)
        }
    }

    @Test
    fun theChunksFillExactlyTheCommittedArea() {
        // A tight spiral, so the inside of each turn folds over itself and
        // NonZero winding — not just coverage — is what is compared.
        val points = spiral(400)
        val live = liveOutline(points, framesEvery = 3)
        val committed = committedOutline(points).contour()
        assertTrue("the stroke was chunked", live.size > 2)

        var sampled = 0
        for (gx in -60..60) {
            for (gy in -60..60) {
                val x = gx * 1.7f + 0.31f
                val y = gy * 1.7f + 0.17f
                val expected = winding(committed, x, y)
                assertEquals("winding at ($x, $y)", expected, live.sumOf { winding(it, x, y) })
                if (expected != 0) sampled += 1
            }
        }
        assertTrue("the grid sampled ink", sampled > 500)
    }

    @Test
    fun framesTakenAtAnyPaceEndInTheSameOutline() {
        val points = spiral(300)
        val everyFrame = liveOutline(points, framesEvery = 1)
        val burstyFrames = liveOutline(points, framesEvery = 7)
        val oneFrame = liveOutline(points, framesEvery = points.size)

        assertEquals(everyFrame, burstyFrames)
        assertEquals(everyFrame, oneFrame)
    }

    @Test
    fun predictedPointsAreDrawnOnceAndLeaveNoTrace() {
        val points = wavyStroke(80)
        val ribbon = LiveRibbon()
        points.forEach { (x, y, r) -> ribbon.add(x, y, r) }
        ribbon.settle(RecordingSink())

        val predicted = RecordingSink()
        ribbon.emitTail(predicted, listOf(RibbonVertex(500f, 500f, 2f), RibbonVertex(510f, 505f, 2f)))
        val withPrediction = predicted.contours.single()
        assertEquals("prediction is not recorded", points.size, ribbon.size)
        assertTrue("the predicted point is drawn", withPrediction.any { it.first > 490f })

        val next = RecordingSink()
        ribbon.emitTail(next)
        val unpredicted = RecordingSink()
        LiveRibbon().apply {
            points.forEach { (x, y, r) -> add(x, y, r) }
            settle(RecordingSink())
            emitTail(unpredicted)
        }
        assertEquals("the next frame is as if nothing was predicted", unpredicted.contours, next.contours)
    }

    @Test
    fun committedRibbonOutlineIsUnchangedByTheRefactor() {
        // The shared helpers must reproduce, bit for bit, the outline the
        // committed renderer drew before #318 — thumbnails, the SPA and the
        // live stroke all agree with that one.
        for (points in listOf(
            wavyStroke(2),
            wavyStroke(57),
            spiral(250),
            listOf(Triple(0f, 0f, 1f), Triple(0f, 0f, 1f), Triple(3f, 0f, 1f)),
        )) {
            assertEquals(referenceRibbon(points), committedOutline(points).contour())
        }
    }

    @Test
    fun resetStartsANewStroke() {
        val ribbon = LiveRibbon()
        wavyStroke(200).forEach { (x, y, r) -> ribbon.add(x, y, r) }
        ribbon.settle(RecordingSink())
        ribbon.reset()

        assertEquals(0, ribbon.size)
        assertEquals(0, ribbon.settledTo)
    }

    private class Outline(
        val left: List<Pair<Float, Float>>,
        val right: List<Pair<Float, Float>>,
    ) {
        fun contour(): List<Pair<Float, Float>> = left + right.reversed()
    }

    private fun committedOutline(points: List<Triple<Float, Float, Float>>): Outline {
        val n = points.size
        val px = FloatArray(n) { points[it].first }
        val py = FloatArray(n) { points[it].second }
        val radius = FloatArray(n) { points[it].third }
        val nx = FloatArray(n)
        val ny = FloatArray(n)
        ribbonNormals(px, py, n, 0, n - 1, nx, ny)
        val sink = RecordingSink()
        ribbonContour(px, py, radius, nx, ny, 0, n - 1, sink)
        val contour = sink.contours.single()
        return Outline(contour.subList(0, n), contour.subList(n, 2 * n).reversed())
    }

    /** The settled chunks then the tail, as the frame after the last point draws them. */
    private fun liveOutline(
        points: List<Triple<Float, Float, Float>>,
        framesEvery: Int,
    ): List<List<Pair<Float, Float>>> {
        val ribbon = LiveRibbon()
        val settled = RecordingSink()
        points.forEachIndexed { index, (x, y, r) ->
            ribbon.add(x, y, r)
            if (ribbon.size >= 2 && (index % framesEvery == 0)) ribbon.settle(settled)
        }
        ribbon.settle(settled)
        val tail = RecordingSink()
        ribbon.emitTail(tail)
        return settled.contours + tail.contours
    }

    private class RecordingSink : RibbonSink {
        val contours = mutableListOf<List<Pair<Float, Float>>>()
        private var open: MutableList<Pair<Float, Float>>? = null
        val vertexCount: Int get() = contours.sumOf { it.size }

        override fun moveTo(
            x: Float,
            y: Float,
        ) {
            open = mutableListOf(x to y)
        }

        override fun lineTo(
            x: Float,
            y: Float,
        ) {
            checkNotNull(open) { "lineTo before moveTo" } += x to y
        }

        override fun close() {
            contours += checkNotNull(open) { "close before moveTo" }
            open = null
        }
    }

    // Winding number of a closed polygon around (x, y), by summed angle.
    private fun winding(
        polygon: List<Pair<Float, Float>>,
        x: Float,
        y: Float,
    ): Int {
        var total = 0.0
        for (i in polygon.indices) {
            val (ax, ay) = polygon[i]
            val (bx, by) = polygon[(i + 1) % polygon.size]
            var delta = atan2((by - y).toDouble(), (bx - x).toDouble()) - atan2((ay - y).toDouble(), (ax - x).toDouble())
            while (delta > PI) delta -= 2 * PI
            while (delta < -PI) delta += 2 * PI
            total += delta
        }
        return Math.round(total / (2 * PI)).toInt()
    }

    private fun wavyStroke(n: Int): List<Triple<Float, Float, Float>> =
        List(n) { i -> Triple(i * 1.5f, (sin(i / 9.0) * 20).toFloat(), 1f + (i % 17) / 8f) }

    private fun spiral(n: Int): List<Triple<Float, Float, Float>> =
        List(n) { i ->
            val angle = i / 6.0
            val r = 8.0 + i * 0.2
            Triple((cos(angle) * r).toFloat(), (sin(angle) * r).toFloat(), 2f + (i % 11) / 4f)
        }

    // The committed ribbon exactly as `buildPressureRibbon` wrote it before
    // #318, kept here as the reference the shared helpers must reproduce.
    private fun referenceRibbon(points: List<Triple<Float, Float, Float>>): List<Pair<Float, Float>> {
        val n = points.size
        val px = FloatArray(n) { points[it].first }
        val py = FloatArray(n) { points[it].second }
        val radius = FloatArray(n) { points[it].third }
        val nx = FloatArray(n)
        val ny = FloatArray(n)
        for (i in 0 until n) {
            var ax = 0f
            var ay = 0f
            if (i > 0) {
                val dx = px[i] - px[i - 1]
                val dy = py[i] - py[i - 1]
                val len = kotlin.math.sqrt(dx * dx + dy * dy)
                if (len > 1e-3f) {
                    ax += -dy / len
                    ay += dx / len
                }
            }
            if (i < n - 1) {
                val dx = px[i + 1] - px[i]
                val dy = py[i + 1] - py[i]
                val len = kotlin.math.sqrt(dx * dx + dy * dy)
                if (len > 1e-3f) {
                    ax += -dy / len
                    ay += dx / len
                }
            }
            val len = kotlin.math.sqrt(ax * ax + ay * ay)
            if (len > 1e-3f) {
                nx[i] = ax / len
                ny[i] = ay / len
            } else {
                nx[i] = 0f
                ny[i] = 1f
            }
        }
        val out = mutableListOf(px[0] + nx[0] * radius[0] to py[0] + ny[0] * radius[0])
        for (i in 1 until n) out += px[i] + nx[i] * radius[i] to py[i] + ny[i] * radius[i]
        for (i in n - 1 downTo 0) out += px[i] - nx[i] * radius[i] to py[i] - ny[i] * radius[i]
        return out
    }
}
