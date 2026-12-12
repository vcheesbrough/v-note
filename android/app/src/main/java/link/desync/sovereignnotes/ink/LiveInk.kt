package link.desync.sovereignnotes.ink

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle

// The stroke under the nib, built incrementally (#318).
//
// Rebuilding the whole pressure ribbon on every frame made a frame's cost grow
// with the length of the stroke being drawn, and on a dense page that was what
// left the ink trailing the pen. The stroke is split instead into a **settled
// prefix**, appended once to a retained path, and a short **tail** rebuilt each
// frame, so a frame costs O(tail) whatever the stroke's length.
//
// Pen-up must not change what the user sees: the live stroke has to rasterize
// exactly as the single-contour committed ribbon does. Every chunk is a closed
// contour over a vertex range, and consecutive chunks share their end vertex,
// so the shared edge is traced once in each direction. Filled NonZero in one
// path, the chunks' winding numbers add up to exactly the committed contour's
// (see [ribbonContour]) — no overlap, no seam, no double-blended edge. That is
// why the frame is one path (settled copied in, tail appended) and not two
// draws: two separately antialiased fills would show a faint line where they
// meet.

/** Segments per settled chunk: the tail is rebuilt from at most this many plus one. */
internal const val LIVE_RIBBON_CHUNK_SEGMENTS = 32

private const val INITIAL_CAPACITY = 256

/**
 * The live ribbon's vertices and the bookkeeping of what is settled. Pure — no
 * `android.graphics` — so its cost and its output are unit-tested on the JVM.
 *
 * A vertex's averaged normal changes when the next point arrives, so a vertex
 * is final only once the one after it exists. Settled chunks therefore stop at
 * the last-but-one vertex, and the tail always reaches back to the end of the
 * settled part.
 */
internal class LiveRibbon(
    private val chunkSegments: Int = LIVE_RIBBON_CHUNK_SEGMENTS,
) {
    init {
        require(chunkSegments >= 1) { "a chunk needs at least one segment" }
    }

    private var px = FloatArray(INITIAL_CAPACITY)
    private var py = FloatArray(INITIAL_CAPACITY)
    private var radius = FloatArray(INITIAL_CAPACITY)
    private var nx = FloatArray(INITIAL_CAPACITY)
    private var ny = FloatArray(INITIAL_CAPACITY)

    /** Real (recorded) vertices; extra vertices only ever exist inside [emitTail]. */
    var size = 0
        private set

    /** Settled chunks cover vertices `0..settledTo`; the tail starts here. */
    var settledTo = 0
        private set

    /** Vertices the last [emitTail] computed — the per-frame cost (#318 acceptance 4). */
    var lastTailVertices = 0
        private set

    fun reset() {
        size = 0
        settledTo = 0
        lastTailVertices = 0
    }

    fun add(
        x: Float,
        y: Float,
        r: Float,
    ) {
        ensureCapacity(size + 1)
        px[size] = x
        py[size] = y
        radius[size] = r
        size += 1
    }

    /**
     * Hand every chunk whose vertices are now final to [sink], each as its own
     * closed contour. Called as the stroke grows; each vertex is settled once.
     */
    fun settle(sink: RibbonSink) {
        val lastFinal = size - 2
        while (lastFinal - settledTo >= chunkSegments) {
            val end = settledTo + chunkSegments
            ribbonNormals(px, py, size, settledTo, end, nx, ny)
            ribbonContour(px, py, radius, nx, ny, settledTo, end, sink)
            settledTo = end
        }
    }

    /**
     * The tail contour — vertices `settledTo..size-1`, then any [extra] points
     * after them — into [sink]. [extra] is drawn and forgotten: it never becomes
     * part of the stroke (motion prediction). Needs at least two vertices.
     */
    fun emitTail(
        sink: RibbonSink,
        extra: List<RibbonVertex> = emptyList(),
    ) {
        val n = size + extra.size
        check(n >= 2) { "a ribbon needs two vertices" }
        ensureCapacity(n)
        extra.forEachIndexed { index, vertex ->
            px[size + index] = vertex.x
            py[size + index] = vertex.y
            radius[size + index] = vertex.radius
        }
        ribbonNormals(px, py, n, settledTo, n - 1, nx, ny)
        ribbonContour(px, py, radius, nx, ny, settledTo, n - 1, sink)
        lastTailVertices = n - settledTo
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= px.size) return
        val capacity = maxOf(needed, px.size * 2)
        px = px.copyOf(capacity)
        py = py.copyOf(capacity)
        radius = radius.copyOf(capacity)
        nx = nx.copyOf(capacity)
        ny = ny.copyOf(capacity)
    }
}

/** One ribbon vertex in world space, at its nib radius. */
internal data class RibbonVertex(
    val x: Float,
    val y: Float,
    val radius: Float,
)

internal fun ribbonVertex(
    point: StrokePoint,
    style: StrokeStyle,
): RibbonVertex = RibbonVertex(point.x.toFloat(), point.y.toFloat(), ribbonRadius(point, style))

/**
 * The live stroke's geometry, frame by frame. Fed the whole live point list on
 * every draw, it consumes only the points added since the last one, so it keeps
 * up with a list that only ever grows within a gesture. A new gesture is
 * recognised by a new first point (or a shorter list, or a new style) and
 * starts over.
 *
 * It makes the same dot-or-ribbon call [buildInkGeometry] makes, on the same
 * running extent, and its ribbon fills exactly the committed ribbon's area.
 *
 * Deliberately not Compose state, for the same reason as [StrokeGeometryCache]:
 * it is read and written in the draw phase.
 */
internal class LiveInkGeometry(
    chunkSegments: Int = LIVE_RIBBON_CHUNK_SEGMENTS,
) {
    private val ribbon = LiveRibbon(chunkSegments)
    private val settled = Path()
    private val settledSink = PathRibbonSink(settled)
    private val frame = Path()
    private val frameSink = PathRibbonSink(frame)

    private var style: StrokeStyle? = null
    private var firstPoint: StrokePoint? = null
    private var minX = 0.0
    private var maxX = 0.0
    private var minY = 0.0
    private var maxY = 0.0
    private var maxWidth = 0.0

    private var built: InkGeometry? = null
    private var builtSize = -1
    private var builtExtra: List<StrokePoint> = emptyList()

    /** Vertices the last ribbon frame rebuilt; see [LiveRibbon.lastTailVertices]. */
    val lastTailVertices: Int get() = ribbon.lastTailVertices

    /**
     * Geometry for [points] under [style], with [predicted] points drawn after
     * them on this frame only. Null when there is nothing to draw.
     */
    fun geometry(
        points: List<StrokePoint>,
        style: StrokeStyle,
        predicted: List<StrokePoint> = emptyList(),
    ): InkGeometry? {
        if (points.isEmpty()) {
            restart(style)
            return null
        }
        if (style != this.style || points.size < ribbon.size || points[0] !== firstPoint) {
            restart(style)
            firstPoint = points[0]
        }
        if (points.size == builtSize && predicted == builtExtra) {
            return built
        }
        for (index in ribbon.size until points.size) {
            consume(points[index], style)
        }
        built = build(points, style, predicted)
        builtSize = points.size
        builtExtra = predicted
        return built
    }

    private fun build(
        points: List<StrokePoint>,
        style: StrokeStyle,
        predicted: List<StrokePoint>,
    ): InkGeometry {
        if (points.size == 1) {
            return InkGeometry.Dot(
                center = Offset(points[0].x.toFloat(), points[0].y.toFloat()),
                radius = (style.renderedWidth(points[0].pressure) / 2.0).toFloat(),
            )
        }
        ribbon.settle(settledSink)
        // Prediction is a guess about where the nib is going, not ink: it never
        // decides whether the stroke is a dot.
        smallStrokeDot(minX, maxX, minY, maxY, maxWidth)?.let { return it }
        frame.reset()
        frame.addPath(settled)
        ribbon.emitTail(frameSink, predicted.map { ribbonVertex(it, style) })
        return InkGeometry.Ribbon(frame)
    }

    private fun consume(
        point: StrokePoint,
        style: StrokeStyle,
    ) {
        val width = style.renderedWidth(point.pressure)
        if (ribbon.size == 0) {
            minX = point.x
            maxX = point.x
            minY = point.y
            maxY = point.y
            maxWidth = width
        } else {
            minX = minOf(minX, point.x)
            maxX = maxOf(maxX, point.x)
            minY = minOf(minY, point.y)
            maxY = maxOf(maxY, point.y)
            maxWidth = maxOf(maxWidth, width)
        }
        ribbon.add(point.x.toFloat(), point.y.toFloat(), ribbonRadius(point, style))
    }

    private fun restart(style: StrokeStyle) {
        this.style = style
        firstPoint = null
        ribbon.reset()
        settled.reset()
        built = null
        builtSize = -1
        builtExtra = emptyList()
    }
}
