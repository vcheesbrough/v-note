package link.desync.sovereignnotes.store

import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import java.nio.ByteBuffer

// How confirmed strokes are kept on the device (#666): every number as its
// own bytes, not as text. A page's ink is read back whole each time the page
// opens, on the main thread, and as JSON that read was a parse of some ninety
// characters a point — seconds for a full page of handwriting, with the app
// frozen meanwhile. Read back this way it is a copy.
//
// This is the device's own format and never leaves it: the wire and the
// outbox stay JSON. A change of layout takes a new [PACKED_VERSION], and
// [unpackStrokes] keeps reading the old ones.

private const val PACKED_VERSION: Byte = 1

// x, y and pressure as doubles, t as a long.
private const val POINT_BYTES = 32

// A point with no pressure. Never a real pressure: every stroke is also
// carried as JSON, on the wire and in the outbox, and JSON has no NaN.
private val NO_PRESSURE = Double.NaN

internal fun packStrokes(strokes: List<Stroke>): ByteArray {
    val texts = strokes.map { stroke -> stroke.texts().map { it.toByteArray(Charsets.UTF_8) } }
    val size =
        1 + Int.SIZE_BYTES +
            strokes.indices.sumOf { index ->
                texts[index].sumOf { Int.SIZE_BYTES + it.size } +
                    Int.SIZE_BYTES + Double.SIZE_BYTES + Int.SIZE_BYTES +
                    strokes[index].points.size * POINT_BYTES
            }
    val buffer = ByteBuffer.allocate(size)
    buffer.put(PACKED_VERSION)
    buffer.putInt(strokes.size)
    strokes.forEachIndexed { index, stroke ->
        texts[index].forEach { text ->
            buffer.putInt(text.size)
            buffer.put(text)
        }
        buffer.putInt(stroke.style.styleVersion)
        buffer.putDouble(stroke.style.parameters.width)
        buffer.putInt(stroke.points.size)
        for (point in stroke.points) {
            buffer.putDouble(point.x)
            buffer.putDouble(point.y)
            buffer.putLong(point.t)
            buffer.putDouble(point.pressure ?: NO_PRESSURE)
        }
    }
    return buffer.array()
}

internal fun unpackStrokes(packed: ByteArray): List<Stroke> {
    val buffer = ByteBuffer.wrap(packed)
    val version = buffer.get()
    check(version == PACKED_VERSION) { "unknown packed stroke version $version" }
    return List(buffer.getInt()) {
        val id = buffer.text()
        val toolKind = buffer.text()
        val color = buffer.text()
        val capStyle = buffer.text()
        val joinStyle = buffer.text()
        val styleVersion = buffer.getInt()
        val width = buffer.getDouble()
        val points =
            List(buffer.getInt()) {
                val x = buffer.getDouble()
                val y = buffer.getDouble()
                val t = buffer.getLong()
                val pressure = buffer.getDouble()
                StrokePoint(x, y, t, if (pressure.isNaN()) null else pressure)
            }
        Stroke(points, id, StrokeStyle(toolKind, styleVersion, SolidRoundParameters(color, width, capStyle, joinStyle)))
    }
}

// A stroke's text fields, in the order they are packed.
private fun Stroke.texts(): List<String> =
    listOf(id, style.toolKind, style.parameters.color, style.parameters.capStyle, style.parameters.joinStyle)

private fun ByteBuffer.text(): String {
    val bytes = ByteArray(getInt())
    get(bytes)
    return String(bytes, Charsets.UTF_8)
}
