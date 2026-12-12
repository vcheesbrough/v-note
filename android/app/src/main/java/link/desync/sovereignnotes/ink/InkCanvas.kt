package link.desync.sovereignnotes.ink

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.util.Consumer
import androidx.input.motionprediction.MotionEventPredictor
import androidx.tracing.trace
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokeStyle
import androidx.compose.ui.graphics.drawscope.Stroke as DrawStroke

// The infinite ink canvas: the committed and live render layers over the
// touch handling in CanvasInput.kt (stylus capture and erasing, finger
// pan/zoom with momentum).
//
// Ink is always captured (#390, #159): the session writes every finished
// stroke to the device's outbox, so the canvas never drops a pen-down —
// not while the replay is a round trip away, not offline, not while sync
// waits for a sign-in.
//
// Other devices' ink arrives as a new [strokes] list at any moment (#630).
// It only reaches the committed layer: the stroke under the nib lives in the
// input controller and the live layer, and survives the recomposition.

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun InkCanvas(
    strokes: List<Stroke>,
    paper: Paper,
    selectedTool: CanvasTool,
    drawingStyle: StrokeStyle,
    onStrokeFinished: (Stroke) -> Unit,
    onStrokesErased: (Collection<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    // One handler for the canvas's lifetime: it is never rebuilt, so a gesture
    // in progress survives recomposition, and it reads the current tool, style
    // and ink from [CanvasInputs], refreshed after every composition.
    val input = remember { CanvasInputController(scope) }
    val eraserRadiusPx = with(LocalDensity.current) { 12.dp.toPx() }
    val view = LocalView.current
    val predictor = remember(view) { MotionEventPredictor.newInstance(view) }
    SideEffect {
        input.inputs.selectedTool = selectedTool
        input.inputs.drawingStyle = drawingStyle
        input.inputs.strokes = strokes
        input.inputs.eraserRadiusPx = eraserRadiusPx
        input.inputs.onStrokeFinished = onStrokeFinished
        input.inputs.onStrokesErased = onStrokesErased
        input.inputs.requestUnbufferedDispatch = view::requestUnbufferedDispatch
        input.inputs.predictor = predictor
    }
    DisposableEffect(Unit) {
        onDispose { input.dispose() }
    }
    // The activity handles rotation and resizing in place (#687), and those
    // are the only configuration changes it is told of: any other recreates
    // it. Heard straight from the activity, not on the next composition: a
    // touch event can be handled before that runs.
    val activity = LocalActivity.current as? ComponentActivity
    DisposableEffect(activity) {
        val onFrameChanged = Consumer<Configuration> { input.cancelGesture() }
        activity?.addOnConfigurationChangedListener(onFrameChanged)
        onDispose { activity?.removeOnConfigurationChangedListener(onFrameChanged) }
    }

    Box(
        modifier =
            modifier
                .clipToBounds()
                .background(Color.White)
                .testTag("ink-canvas")
                .pointerInput(input) { awaitPenLeavingCanvas(input) }
                .pointerInteropFilter { event -> input.onMotionEvent(event) },
    ) {
        CommittedInkLayer(input, paper, strokes)
        LiveInkLayer(input, drawingStyle, eraserRadiusPx)
    }
}

// A hovering pen that moves off the canvas, onto the top bar or the palette,
// leaves range there, where the canvas hears nothing more of it (#691). The
// interop filter only sees raw events, so Compose's own Exit is watched here,
// in the Final pass: after the filter has handled the same event.
private suspend fun PointerInputScope.awaitPenLeavingCanvas(input: CanvasInputController) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            if (event.type != PointerEventType.Exit) continue
            event.changes
                .firstOrNull { it.type == PointerType.Stylus || it.type == PointerType.Eraser }
                ?.let { input.onPenLeftCanvas(it.uptimeMillis) }
        }
    }
}

// Paper and committed ink, in their own render layer.
//
// Splitting them off the live stroke is what keeps inking cheap: a draw
// node is invalidated by the state *it* reads, so a stylus sample now
// dirties only the live canvas below. This layer's display list is
// replayed as-is instead of re-recorded, and its draw block — the one
// whose cost grows with the page — does not run again until the ink,
// the paper or the viewport actually changes.
@Composable
private fun CommittedInkLayer(
    input: CanvasInputController,
    paper: Paper,
    strokes: List<Stroke>,
) {
    // Committed ink is rebuilt only when a stroke arrives, leaves or changes
    // style. Deliberately not Compose state: it is touched during the draw
    // phase, where a write must not schedule a recomposition.
    val strokeGeometry = remember { StrokeGeometryCache() }
    Canvas(modifier = Modifier.fillMaxSize().graphicsLayer()) {
        trace("sovereign-notes:ink-committed") {
            val viewport = input.viewport
            val canvasSize = size
            // Grain first, and deliberately *outside* the transform: it tiles in
            // device space so it keeps a constant size at every zoom, unlike the
            // rules, which are world-anchored and ride the ink.
            drawPaperTexture(paper)
            withTransform({
                translate(viewport.offset.x, viewport.offset.y)
                scale(viewport.scale, viewport.scale, pivot = Offset.Zero)
            }) {
                // Paper first, under the ink transform, so it stays locked to the
                // ink through pan and zoom and can never overpaint a stroke.
                drawPaperMarks(paper, viewport, canvasSize)
                strokeGeometry.visitRenderable(strokes) { geometry, color ->
                    drawInkGeometry(geometry, color)
                }
            }
        }
    }
}

// The stroke under the nib, plus the eraser cursor — everything that
// changes between frames of a single gesture.
//
// The stroke is extended frame by frame, not rebuilt (#318): a frame costs the
// same at the end of a long stroke as at its start, and draws exactly what
// the committed layer will once the pen lifts. The predicted points ride on
// its tail for this frame only.
@Composable
private fun LiveInkLayer(
    input: CanvasInputController,
    drawingStyle: StrokeStyle,
    eraserRadiusPx: Float,
) {
    val stylus = input.stylus
    val liveGeometry = remember { LiveInkGeometry() }
    Canvas(modifier = Modifier.fillMaxSize()) {
        trace("sovereign-notes:ink-live") {
            val viewport = input.viewport
            withTransform({
                translate(viewport.offset.x, viewport.offset.y)
                scale(viewport.scale, viewport.scale, pivot = Offset.Zero)
            }) {
                val liveStyle = stylus.liveStyle ?: drawingStyle
                liveGeometry.geometry(stylus.liveStroke, liveStyle, stylus.livePrediction)?.let {
                    drawInkGeometry(it, parseColor(liveStyle.parameters.color))
                }
                val eraserCursor =
                    stylus.liveEraserPath.lastOrNull() ?: input.hoverEraserPoint.takeIf { input.hoverShowsEraser }
                if (eraserCursor != null) {
                    drawCircle(
                        color = Color.Black,
                        radius = eraserRadiusPx / viewport.scale,
                        center = Offset(eraserCursor.x.toFloat(), eraserCursor.y.toFloat()),
                        style = DrawStroke(width = 1.dp.toPx() / viewport.scale),
                    )
                }
            }
        }
    }
}
