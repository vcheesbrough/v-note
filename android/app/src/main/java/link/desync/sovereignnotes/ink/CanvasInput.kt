package link.desync.sovereignnotes.ink

import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.input.motionprediction.MotionEventPredictor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.telemetry.AppLog

// The canvas's touch handling: one MotionEvent stream, split per pointer into
// stylus ink/erasing and finger pan/zoom with momentum.
//
// Both used to be separate Compose input handlers, and the stylus one refused
// any stream that did not *start* with a stylus. Compose's interop filter then
// ignores the rest of that stream, so a pen that landed while a finger or palm
// was already down never drew — its pointer went to the pan handler instead
// (#390). Owning the whole stream here lets each pointer be routed on its own.

private const val NANOS_PER_SECOND = 1_000_000_000f
private const val TAG = "CanvasInput"

internal enum class PointerRole { Stylus, Finger, Ignored }

// Which pointer of the current touch stream does what. Pure, so the routing
// rules are unit-tested without MotionEvents.
//
// - The first stylus contact draws, whenever it lands — also mid-pan.
// - Fingers pan until a stylus touches; from then on, until every pointer is
//   up, they are a resting hand and are ignored, so the page cannot slide
//   under the pen.
// - A second stylus contact while one is drawing is ignored.
internal class CanvasPointerRouter {
    var stylusPointerId: Int? = null
        private set
    private val fingerIds = linkedSetOf<Int>()
    private var stylusTouchedThisStream = false

    fun down(
        pointerId: Int,
        isStylus: Boolean,
    ): PointerRole =
        when {
            isStylus && stylusPointerId == null -> {
                stylusPointerId = pointerId
                stylusTouchedThisStream = true
                fingerIds.clear()
                PointerRole.Stylus
            }
            isStylus || stylusTouchedThisStream -> PointerRole.Ignored
            else -> {
                fingerIds += pointerId
                PointerRole.Finger
            }
        }

    fun roleOf(pointerId: Int): PointerRole =
        when (pointerId) {
            stylusPointerId -> PointerRole.Stylus
            in fingerIds -> PointerRole.Finger
            else -> PointerRole.Ignored
        }

    fun up(pointerId: Int): PointerRole {
        val role = roleOf(pointerId)
        if (role == PointerRole.Stylus) {
            stylusPointerId = null
        }
        fingerIds.remove(pointerId)
        return role
    }

    fun reset() {
        stylusPointerId = null
        fingerIds.clear()
        stylusTouchedThisStream = false
    }

    // The stream was interrupted (#687): its pointers are forgotten, and a
    // finger that joins it is a resting hand, as if a stylus had touched,
    // until every pointer is up and the next ACTION_DOWN resets. A pen may
    // still land and draw.
    fun abandon() {
        stylusPointerId = null
        fingerIds.clear()
        stylusTouchedThisStream = true
    }
}

// What the canvas's current composition says. Written after every composition,
// so the long-lived input handler reads current values without being rebuilt.
internal class CanvasInputs {
    var selectedTool: CanvasTool = CanvasTool.Drawing
    var drawingStyle: StrokeStyle = StrokeStyle()
    var strokes: List<Stroke> = emptyList()
    var eraserRadiusPx: Float = 0f
    var onStrokeFinished: (Stroke) -> Unit = {}
    var onStrokesErased: (Collection<String>) -> Unit = {}

    // Ask the view to deliver this stylus stream unbatched (#318): Android
    // otherwise coalesces a frame's samples and hands them over just before
    // the frame, a frame later than they were drawn with the pen.
    var requestUnbufferedDispatch: (MotionEvent) -> Unit = {}

    // Predicts where the nib is going, so the live layer can draw a little
    // ahead of the last real sample. Null where there is no view (tests).
    var predictor: MotionEventPredictor? = null
}

internal class CanvasInputController(
    scope: CoroutineScope,
) {
    val inputs = CanvasInputs()

    // View transform on the infinite canvas. Stored ink never mutates when the
    // viewport pans/zooms — only this transform changes (see PLAN → Canvas & navigation).
    var viewport by mutableStateOf(ViewportTransform())
        private set

    var hoverEraserPoint by mutableStateOf<StrokePoint?>(null)
        private set
    var hoverShowsEraser by mutableStateOf(false)
        private set

    val stylus = StylusGesture(inputs) { viewport }
    private val pan = PanGesture(scope, { viewport }) { viewport = it }
    private val router = CanvasPointerRouter()
    private var hoverButtonEraserArmed = false
    private val pen = PenPresence()

    fun onMotionEvent(event: MotionEvent): Boolean =
        when (val action = normalizedSamsungSpenAction(event.actionMasked)) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_HOVER_EXIT,
            MotionEvent.ACTION_BUTTON_PRESS,
            MotionEvent.ACTION_BUTTON_RELEASE,
            -> onHover(event, action)
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> onPointerDown(event, action)
            MotionEvent.ACTION_MOVE -> onMove(event)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> onPointerUp(event, action)
            MotionEvent.ACTION_CANCEL -> onCancel(event, action)
            else -> stylus.isActive
        }

    fun dispose() {
        pan.stop()
    }

    // The device turned, or the window was resized, under the canvas (#687).
    // A pointer still down now reports in a different frame, so whatever it
    // was doing is dropped whole, as a cancel would: the stroke or erase in
    // progress, the eraser cursor, and a pinch or fling, which would
    // otherwise carry on moving the page. The pointers already down are
    // ignored, and a finger joining them is a resting hand; a pen that lands
    // draws. The side-button eraser is disarmed too: its pen's lift, which
    // would have disarmed it, now goes unseen. A button still held arms it
    // again on the next hover or press.
    fun cancelGesture() {
        stylus.clear()
        router.abandon()
        pan.stop()
        hoverShowsEraser = false
        hoverEraserPoint = null
        hoverButtonEraserArmed = false
        pen.forget()
    }

    // Compose says the hovering pen left the canvas: off its edge, or out of
    // range over it. The canvas will not see that pen's button again.
    fun onPenLeftCanvas(eventTime: Long) {
        pen.leave(eventTime)
    }

    private fun onHover(
        event: MotionEvent,
        action: Int,
    ): Boolean {
        val toolType = event.getToolType(event.actionIndex.coerceAtLeast(0))
        if (
            !shouldHandleCanvasMotion(
                toolType = toolType,
                action = action,
                activeStylusGesture = stylus.isActive,
                hoverButtonEraserArmed = hoverButtonEraserArmed,
                stylusButtonPressed = event.hasStylusButtonPressed(),
            )
        ) {
            return false
        }
        pen.hover(action, event.eventTime)
        if (action == MotionEvent.ACTION_HOVER_EXIT) {
            hoverShowsEraser = false
            hoverEraserPoint = null
            return true
        }
        val selectedTool = inputs.selectedTool
        hoverButtonEraserArmed =
            nextHoverButtonEraserArmed(
                currentlyArmed = hoverButtonEraserArmed,
                selectedTool = selectedTool,
                action = action,
                toolType = toolType,
                buttonState = event.buttonState,
                actionButton = event.actionButton,
            )
        hoverShowsEraser =
            if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE) {
                effectiveCanvasTool(selectedTool, toolType, event.buttonState, hoverButtonEraserArmed) ==
                    CanvasTool.Eraser
            } else {
                selectedTool == CanvasTool.Eraser || hoverButtonEraserArmed
            }
        hoverEraserPoint = if (hoverShowsEraser) event.toWorldPoint(viewport, event.eventTime) else null
        return true
    }

    // Every DOWN is accepted, finger or stylus. Refusing one makes Compose's
    // interop filter skip the rest of the stream, which is how a pen landing
    // beside a resting finger used to be lost.
    private fun onPointerDown(
        event: MotionEvent,
        action: Int,
    ): Boolean {
        if (action == MotionEvent.ACTION_DOWN) {
            router.reset()
            stylus.clear()
            pen.streamStarted()
        }
        // The side-button latch outlives a button let go where the canvas
        // cannot see it (#691). A contact long after the pen was last seen is
        // not that pen, so the latch must not make it erase.
        if (!pen.isNear(event.eventTime)) {
            hoverButtonEraserArmed = false
        }
        val index = event.actionIndex
        val isStylus =
            shouldHandleCanvasMotion(
                toolType = event.getToolType(index),
                action = MotionEvent.ACTION_DOWN,
                activeStylusGesture = false,
                hoverButtonEraserArmed = hoverButtonEraserArmed,
                stylusButtonPressed = event.hasStylusButtonPressed(),
            )
        when (router.down(event.getPointerId(index), isStylus)) {
            PointerRole.Stylus -> {
                // The pen wins: no pan or fling keeps moving the page under it.
                pan.stop()
                hoverShowsEraser = false
                hoverEraserPoint = null
                pen.land(event.eventTime)
                stylus.start(event, index, hoverButtonEraserArmed)
            }
            PointerRole.Finger -> {
                if (action == MotionEvent.ACTION_DOWN) {
                    pan.stop()
                }
                pan.update(event, router)
            }
            PointerRole.Ignored -> Unit
        }
        return true
    }

    private fun onMove(event: MotionEvent): Boolean {
        val stylusId = router.stylusPointerId
        if (stylusId == null) {
            pan.update(event, router)
            return true
        }
        val index = event.findPointerIndex(stylusId)
        if (index >= 0) {
            stylus.move(event, index)
        }
        return true
    }

    private fun onPointerUp(
        event: MotionEvent,
        action: Int,
    ): Boolean {
        val index = event.actionIndex
        when (router.up(event.getPointerId(index))) {
            PointerRole.Stylus -> {
                stylus.finish(event, index)
                pen.lift(event.eventTime)
                hoverButtonEraserArmed = disarmEraserOnLift(event, MotionEvent.ACTION_UP, inputs.selectedTool)
            }
            PointerRole.Finger -> if (action == MotionEvent.ACTION_UP) pan.end() else pan.update(event, router)
            PointerRole.Ignored -> Unit
        }
        if (action == MotionEvent.ACTION_UP) {
            router.reset()
            pan.abandon()
        }
        return true
    }

    private fun onCancel(
        event: MotionEvent,
        action: Int,
    ): Boolean {
        if (router.stylusPointerId != null) {
            pen.lift(event.eventTime)
        }
        stylus.clear()
        router.reset()
        pan.abandon()
        hoverButtonEraserArmed = disarmEraserOnLift(event, action, inputs.selectedTool)
        return true
    }
}

// One stylus contact: the live stroke under the nib, or the eraser's sweep.
internal class StylusGesture(
    private val inputs: CanvasInputs,
    private val viewport: () -> ViewportTransform,
) {
    val liveStroke = mutableStateListOf<StrokePoint>()
    val liveEraserPath = mutableStateListOf<StrokePoint>()

    // Where the predictor expects the nib next (#318): drawn after the live
    // stroke on the live layer only. Never part of [liveStroke], never
    // committed — a guess, replaced by the real samples when they arrive.
    var livePrediction by mutableStateOf<List<StrokePoint>>(emptyList())
        private set

    // The style captured at touch-down, so a palette change mid-stroke cannot
    // restyle it. Null while erasing or idle.
    var liveStyle by mutableStateOf<StrokeStyle?>(null)
        private set

    private var tool: CanvasTool? = null
    private var startTime = 0L
    private var pointerId = 0
    private var unbufferedRequested = false
    private var predicting = false
    private var predictorOwesEnd = false
    private var lastPredicted: PredictedSample? = null
    private val erasedThisGesture = mutableSetOf<String>()

    val isActive: Boolean get() = tool != null

    fun start(
        event: MotionEvent,
        index: Int,
        hoverButtonEraserArmed: Boolean,
    ) {
        clear()
        startTime = event.eventTime
        pointerId = event.getPointerId(index)
        predicting = event.actionMasked == MotionEvent.ACTION_DOWN
        val active =
            effectiveCanvasTool(
                inputs.selectedTool,
                event.getToolType(index),
                event.buttonState,
                hoverButtonEraserArmed = hoverButtonEraserArmed,
            )
        tool = active
        liveStyle = inputs.drawingStyle.takeIf { active == CanvasTool.Drawing }
        val point = sample(event, index)
        if (active == CanvasTool.Drawing) {
            liveStroke.add(point)
            afterDrawingSample(event)
        } else {
            erase(point)
        }
    }

    fun move(
        event: MotionEvent,
        index: Int,
    ) {
        when (tool) {
            CanvasTool.Drawing -> {
                val capturesPressure = liveStyle != null
                // Replay coalesced samples in order, then the current one —
                // preserving fast pressure changes.
                for (h in 0 until event.historySize) {
                    liveStroke.add(
                        event.historicalWorldPoint(
                            h,
                            viewport(),
                            startTime,
                            event.capturedHistoricalPressure(h, capturesPressure, index),
                            index,
                        ),
                    )
                }
                liveStroke.add(sample(event, index))
                afterDrawingSample(event)
            }
            CanvasTool.Eraser -> erase(sample(event, index))
            null -> Unit
        }
    }

    // Only ink is unbuffered and predicted: the eraser hit-tests the page on
    // every sample (#250), so more samples would only cost it more.
    private fun afterDrawingSample(event: MotionEvent) {
        // The view honours a request only on ACTION_DOWN or ACTION_MOVE, so a
        // pen that landed beside a resting finger (ACTION_POINTER_DOWN) asks on
        // its first move. It lapses by itself when the stream ends.
        val action = event.actionMasked
        if (!unbufferedRequested && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE)) {
            unbufferedRequested = true
            inputs.requestUnbufferedDispatch(event)
        }
        val predicted = recordForPrediction(event)?.predict()
        livePrediction =
            if (predicted == null) {
                emptyList()
            } else {
                try {
                    predicted.predictedWorldPoints(pointerId, viewport(), startTime, liveStyle != null)
                } finally {
                    predicted.recycle()
                }
            }
    }

    // Predictors follow one pointer through a whole stream, from its
    // ACTION_DOWN, so only a pen that started the stream alone is predicted,
    // and only while it is alone; one that joined a resting hand simply draws
    // without. A hand landing mid-stroke ends prediction for the stroke rather
    // than leave the predictor a stream with a gap in it. A predictor that
    // still rejects the stream stops predicting for the rest of the stroke —
    // a guess is never worth a dropped stroke.
    private fun recordForPrediction(event: MotionEvent): MotionEventPredictor? {
        val predictor = inputs.predictor?.takeIf { predicting } ?: return null
        if (event.pointerCount != 1) {
            endPrediction()
            return null
        }
        if (!feed(predictor, event)) {
            predicting = false
            predictorOwesEnd = false
            return null
        }
        val action = event.actionMasked
        predictorOwesEnd = action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL
        if (predictorOwesEnd) lastPredicted = PredictedSample(event)
        return predictor
    }

    // The platform predictor (API 34+) clears its history only on ACTION_UP
    // or ACTION_CANCEL, so a stream it saw that ended any other way — a
    // cancel, a pen lifting beside a resting hand, a hand landing mid-stroke —
    // is closed with a synthetic cancel. Otherwise the next stroke's first
    // prediction is extrapolated from the end of this one.
    private fun endPrediction() {
        predicting = false
        if (!predictorOwesEnd) return
        predictorOwesEnd = false
        val predictor = inputs.predictor ?: return
        val cancel = lastPredicted?.cancel(pointerId) ?: return
        try {
            feed(predictor, cancel)
        } finally {
            cancel.recycle()
        }
    }

    private fun feed(
        predictor: MotionEventPredictor,
        event: MotionEvent,
    ): Boolean =
        try {
            predictor.record(event)
            true
        } catch (rejected: IllegalArgumentException) {
            AppLog.w(TAG, "motion prediction rejected the stylus stream; drawing without it", rejected)
            false
        }

    fun finish(
        event: MotionEvent,
        index: Int,
    ) {
        val point = sample(event, index)
        val style = liveStyle
        when (tool) {
            CanvasTool.Drawing -> {
                liveStroke.add(point)
                // The predictor resets on the stream's end.
                recordForPrediction(event)
                if (style != null) {
                    inputs.onStrokeFinished(Stroke(points = liveStroke.toList(), style = style))
                }
            }
            CanvasTool.Eraser -> erase(point)
            null -> Unit
        }
        clear()
    }

    fun clear() {
        endPrediction()
        lastPredicted = null
        liveStroke.clear()
        liveEraserPath.clear()
        livePrediction = emptyList()
        unbufferedRequested = false
        tool = null
        liveStyle = null
        erasedThisGesture.clear()
    }

    private fun sample(
        event: MotionEvent,
        index: Int,
    ): StrokePoint = event.toWorldPoint(viewport(), startTime, event.capturedPressure(liveStyle != null, index), index)

    private fun erase(point: StrokePoint) {
        eraseAtPoint(
            point,
            liveEraserPath,
            inputs.strokes,
            erasedThisGesture,
            inputs.eraserRadiusPx / viewport().scale,
            inputs.onStrokesErased,
        )
    }
}

// Finger pan and pinch zoom, with momentum after a single-finger fling.
private class PanGesture(
    private val scope: CoroutineScope,
    private val viewport: () -> ViewportTransform,
    private val setViewport: (ViewportTransform) -> Unit,
) {
    private var tracker: ViewportGestureTracker? = null
    private var momentumJob: Job? = null

    // Feed the fingers [router] currently lets pan; starts tracking if idle.
    fun update(
        event: MotionEvent,
        router: CanvasPointerRouter,
    ) {
        val fingers =
            (0 until event.pointerCount).filter { router.roleOf(event.getPointerId(it)) == PointerRole.Finger }
        if (fingers.isEmpty()) {
            return
        }
        val positions = fingers.map { Offset(event.getX(it), event.getY(it)) }
        val centroid = positions.fold(Offset.Zero) { acc, position -> acc + position } / positions.size.toFloat()
        val spread =
            if (positions.size >= 2) positions.sumOf { (it - centroid).getDistance().toDouble() }.toFloat() / positions.size else 0f
        val active = tracker ?: ViewportGestureTracker().also { tracker = it }
        val step = active.update(positions.size, centroid, spread, event.eventTime)
        if (step.panDelta != Offset.Zero || step.zoom != 1f) {
            setViewport(viewport().applyGesture(step.panDelta, step.zoom, step.centroid))
        }
    }

    // The last finger lifted: fling if it was moving fast enough.
    fun end() {
        val ended = tracker ?: return
        tracker = null
        if (ended.shouldLaunchMomentum()) {
            val initial = ended.velocity()
            momentumJob =
                scope.launch {
                    runPanMomentum(initial) { delta -> setViewport(viewport().pan(delta)) }
                }
        }
    }

    // Drop the gesture without a fling.
    fun abandon() {
        tracker = null
    }

    // Stop everything, including a fling still running.
    fun stop() {
        tracker = null
        momentumJob?.cancel()
        momentumJob = null
    }
}

private suspend fun runPanMomentum(
    initialVelocity: Offset,
    onPan: (Offset) -> Unit,
) {
    var velocity = initialVelocity
    var previousFrame = withFrameNanos { it }
    while (kotlin.coroutines.coroutineContext.isActive && shouldContinueMomentum(velocity)) {
        val frame = withFrameNanos { it }
        val deltaSeconds = (frame - previousFrame) / NANOS_PER_SECOND
        previousFrame = frame
        onPan(velocity * deltaSeconds)
        velocity = dampVelocity(velocity, deltaSeconds)
    }
}

// What a synthetic end-of-stream for the predictor needs from the last event
// it was fed: the same device, source and stream, at the pen's last position.
private class PredictedSample(
    event: MotionEvent,
) {
    private val downTime = event.downTime
    private val x = event.getX(0)
    private val y = event.getY(0)
    private val toolType = event.getToolType(0)
    private val deviceId = event.deviceId
    private val source = event.source

    fun cancel(pointerId: Int): MotionEvent =
        MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            MotionEvent.ACTION_CANCEL,
            1,
            arrayOf(
                MotionEvent.PointerProperties().also {
                    it.id = pointerId
                    it.toolType = toolType
                },
            ),
            arrayOf(
                MotionEvent.PointerCoords().also {
                    it.x = x
                    it.y = y
                },
            ),
            0,
            0,
            1f,
            1f,
            deviceId,
            0,
            source,
            0,
        )
}
