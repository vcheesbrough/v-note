package link.desync.sovereignnotes.ink

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import kotlin.math.sqrt

/**
 * One stroke's rendered shape, in **world space**.
 *
 * Shape is separated from drawing so it can be built once and replayed on every
 * later frame: the canvas applies the viewport transform, so world-space
 * geometry survives pan and zoom untouched. See [StrokeGeometryCache].
 */
internal sealed interface InkGeometry {
    /** A tap, or a stroke whose extent is smaller than its own nib. */
    data class Dot(
        val center: Offset,
        val radius: Float,
    ) : InkGeometry

    /** Every multi-point stroke: one filled variable-width ribbon. */
    data class Ribbon(
        val path: Path,
    ) : InkGeometry
}

/**
 * Build the world-space geometry for [points] under [style], or null when there
 * is nothing to draw.
 *
 * There is no separate uniform-width path. A stroke whose points carry no
 * pressure — the shape ink migrated up from the retired `solid_round` v1 style
 * has — takes the ribbon at a constant full-width nib like everything else. The
 * ribbon is a filled shape, so such ink draws with butt ends and un-rounded
 * joins rather than the round caps v1's stroked polyline gave it; that is the
 * accepted cost of having one render path and no v1 special-casing left.
 */
internal fun buildInkGeometry(
    points: List<StrokePoint>,
    style: StrokeStyle,
): InkGeometry? {
    if (points.isEmpty()) {
        return null
    }
    if (points.size == 1) {
        return InkGeometry.Dot(
            center = Offset(points[0].x.toFloat(), points[0].y.toFloat()),
            radius = (style.renderedWidth(points[0].pressure) / 2.0).toFloat(),
        )
    }
    // A tap/dot commits (near-)coincident points; the ribbon would collapse to a
    // zero-area sliver and vanish. If the stroke's extent is smaller than its own
    // nib, render a dot at the largest pressure width.
    smallStrokeDot(
        minX = points.minOf { it.x },
        maxX = points.maxOf { it.x },
        minY = points.minOf { it.y },
        maxY = points.maxOf { it.y },
        maxWidth = points.maxOf { style.renderedWidth(it.pressure) },
    )?.let { return it }
    // Pressure-varying ink: one filled variable-width ribbon, drawn in a
    // single call. Per-segment stroking was O(points) draw calls per stroke,
    // re-run for every committed stroke every frame — the source of the
    // multi-stroke latency. A single fill restores ~constant-width cost.
    return InkGeometry.Ribbon(buildPressureRibbon(points, style))
}

internal fun DrawScope.drawInkGeometry(
    geometry: InkGeometry,
    color: Color,
) {
    when (geometry) {
        is InkGeometry.Dot ->
            drawCircle(
                color = color,
                radius = geometry.radius,
                center = geometry.center,
            )
        is InkGeometry.Ribbon -> drawPath(path = geometry.path, color = color)
    }
}

/**
 * The dot a stroke draws as when its extent is smaller than its own nib, or
 * null when it is long enough for a ribbon. Shared by committed and live ink
 * (see [LiveInkGeometry]) so the two make the same call on the same points.
 */
internal fun smallStrokeDot(
    minX: Double,
    maxX: Double,
    minY: Double,
    maxY: Double,
    maxWidth: Double,
): InkGeometry.Dot? =
    if (maxOf(maxX - minX, maxY - minY) < maxWidth) {
        InkGeometry.Dot(
            center = Offset(((minX + maxX) / 2.0).toFloat(), ((minY + maxY) / 2.0).toFloat()),
            radius = (maxWidth / 2.0).toFloat(),
        )
    } else {
        null
    }

/** The nib radius a point is drawn at. */
internal fun ribbonRadius(
    point: StrokePoint,
    style: StrokeStyle,
): Float = (style.renderedWidth(point.pressure) / 2.0).toFloat()

/**
 * Where a ribbon's outline goes. A Compose [Path] in the app; a recorder in the
 * JVM tests, which cannot allocate an `android.graphics.Path`.
 */
internal interface RibbonSink {
    fun moveTo(
        x: Float,
        y: Float,
    )

    fun lineTo(
        x: Float,
        y: Float,
    )

    fun close()
}

internal class PathRibbonSink(
    private val path: Path,
) : RibbonSink {
    override fun moveTo(
        x: Float,
        y: Float,
    ) = path.moveTo(x, y)

    override fun lineTo(
        x: Float,
        y: Float,
    ) = path.lineTo(x, y)

    override fun close() = path.close()
}

// One filled polygon approximating a variable-width stroke: walk the left offset
// forward, then the right offset back, and close (flat end caps). Per-vertex
// averaged normals keep joins smooth. Filled once (NonZero), this replaces the
// O(points) per-segment stroking that scaled badly across many strokes.
private fun buildPressureRibbon(
    points: List<StrokePoint>,
    style: StrokeStyle,
): Path {
    val n = points.size
    val px = FloatArray(n) { points[it].x.toFloat() }
    val py = FloatArray(n) { points[it].y.toFloat() }
    val radius = FloatArray(n) { ribbonRadius(points[it], style) }
    val nx = FloatArray(n)
    val ny = FloatArray(n)
    ribbonNormals(px, py, n, 0, n - 1, nx, ny)
    val path = Path()
    ribbonContour(px, py, radius, nx, ny, 0, n - 1, PathRibbonSink(path))
    return path
}

/**
 * Left-side unit normal of each vertex in [from]..[to] of a polyline of [n]
 * vertices, averaged from its incident segments so the offset edges meet
 * smoothly at joins. A vertex's normal depends on its neighbours only: once the
 * vertex after it exists, it is final.
 */
@Suppress("LongParameterList")
internal fun ribbonNormals(
    px: FloatArray,
    py: FloatArray,
    n: Int,
    from: Int,
    to: Int,
    nx: FloatArray,
    ny: FloatArray,
) {
    for (i in from..to) {
        var ax = 0f
        var ay = 0f
        if (i > 0) {
            val dx = px[i] - px[i - 1]
            val dy = py[i] - py[i - 1]
            val len = sqrt(dx * dx + dy * dy)
            if (len > 1e-3f) {
                ax += -dy / len
                ay += dx / len
            }
        }
        if (i < n - 1) {
            val dx = px[i + 1] - px[i]
            val dy = py[i + 1] - py[i]
            val len = sqrt(dx * dx + dy * dy)
            if (len > 1e-3f) {
                ax += -dy / len
                ay += dx / len
            }
        }
        val len = sqrt(ax * ax + ay * ay)
        if (len > 1e-3f) {
            nx[i] = ax / len
            ny[i] = ay / len
        } else {
            nx[i] = 0f
            ny[i] = 1f
        }
    }
}

/**
 * The closed outline of vertices [from]..[to]: left offsets forward, right
 * offsets back. The whole stroke is one such contour. Consecutive ranges that
 * share an end vertex trace that shared edge in opposite directions, so filled
 * NonZero in **one** path their winding numbers add up to exactly the single
 * contour's — the live stroke relies on this to match its committed rendering.
 */
@Suppress("LongParameterList")
internal fun ribbonContour(
    px: FloatArray,
    py: FloatArray,
    radius: FloatArray,
    nx: FloatArray,
    ny: FloatArray,
    from: Int,
    to: Int,
    sink: RibbonSink,
) {
    sink.moveTo(px[from] + nx[from] * radius[from], py[from] + ny[from] * radius[from])
    for (i in from + 1..to) {
        sink.lineTo(px[i] + nx[i] * radius[i], py[i] + ny[i] * radius[i])
    }
    for (i in to downTo from) {
        sink.lineTo(px[i] - nx[i] * radius[i], py[i] - ny[i] * radius[i])
    }
    sink.close()
}

/** Everything needed to draw one stroke, derived once and then reused. */
internal data class RenderedInk(
    val geometry: InkGeometry,
    val color: Color,
)

internal fun renderedInk(stroke: Stroke): RenderedInk? =
    buildInkGeometry(stroke.points, stroke.style)?.let { geometry ->
        RenderedInk(geometry, parseColor(stroke.style.parameters.color))
    }

/**
 * Whether [next] draws exactly as [current] does on the committed layer: the
 * same strokes in the same order, each with the style and point count
 * [StrokeGeometryCache] keys its geometry on. Deliberately not deep equality —
 * comparing every point of a dense page on every publish would cost what it
 * saves. A stroke never changes its points under the same id and count; an
 * optimistic stroke and its server echo are the same ink.
 */
internal fun drawsTheSame(
    current: List<Stroke>,
    next: List<Stroke>,
): Boolean {
    if (current === next) return true
    if (current.size != next.size) return false
    return current.indices.all { index -> drawsTheSame(current[index], next[index]) }
}

private fun drawsTheSame(
    before: Stroke,
    after: Stroke,
): Boolean =
    before === after ||
        (before.id == after.id && before.style == after.style && before.points.size == after.points.size)

/**
 * Per-stroke [RenderedInk], keyed by stroke id.
 *
 * Committed ink is redrawn on every frame of every pan, zoom and live stylus
 * sample. Rebuilding each stroke's `Path` — and, for pressure ink, its whole
 * offset-normal ribbon — plus re-parsing its colour hex made the per-frame cost
 * O(points on the page), which is what put the nib ahead of its own ink on a
 * dense page. Geometry is world-space, so one build per stroke serves every
 * later frame, at any pan or zoom.
 *
 * Deliberately **not** Compose state: it is read and written during the draw
 * phase, where a write must never schedule a recomposition.
 *
 * [render] is injectable so the caching and eviction rules can be unit-tested
 * without `android.graphics`.
 */
internal class StrokeGeometryCache(
    private val render: (Stroke) -> RenderedInk? = ::renderedInk,
) {
    private class Entry(
        val style: StrokeStyle,
        val pointCount: Int,
        val ink: RenderedInk?,
    ) {
        var usedAt: Long = 0
    }

    private val entries = HashMap<String, Entry>()
    private var generation = 0L

    internal val size: Int get() = entries.size

    /**
     * Visit every stroke's geometry in draw order, building what is missing and
     * dropping entries for strokes that have left the page.
     */
    fun visitRenderable(
        strokes: List<Stroke>,
        visit: (InkGeometry, Color) -> Unit,
    ) {
        generation += 1
        for (stroke in strokes) {
            val cached = entries[stroke.id]
            // The point count guards against an id whose geometry grew — a
            // stroke is immutable once committed, but an optimistic batch and
            // its server echo share an id, so the cheap check earns its keep.
            val entry =
                if (cached != null &&
                    cached.pointCount == stroke.points.size &&
                    cached.style == stroke.style
                ) {
                    cached
                } else {
                    Entry(
                        style = stroke.style,
                        pointCount = stroke.points.size,
                        ink = render(stroke),
                    ).also { entries[stroke.id] = it }
                }
            entry.usedAt = generation
            entry.ink?.let { visit(it.geometry, it.color) }
        }
        // Only scan when the map has outgrown the page. An erase leaves it
        // oversized; so does an erase plus an add in the same frame, because the
        // added stroke is inserted before this check runs.
        if (entries.size > strokes.size) {
            entries.values.retainAll { it.usedAt == generation }
        }
    }
}
