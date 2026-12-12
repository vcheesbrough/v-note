package link.desync.sovereignnotes

import android.os.SystemClock
import android.view.MotionEvent
import androidx.input.motionprediction.MotionEventPredictor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.ink.CanvasInputs
import link.desync.sovereignnotes.ink.CanvasTool
import link.desync.sovereignnotes.ink.StylusGesture
import link.desync.sovereignnotes.ink.ViewportTransform
import link.desync.sovereignnotes.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val PEN = 0
private const val FINGER = 1

/**
 * #318 scope 3: the stylus stream asks for unbuffered dispatch once, and
 * motion prediction only ever reaches the live layer — never the stroke under
 * the nib, never the committed stroke.
 */
@RunWith(AndroidJUnit4::class)
class StylusPredictionInstrumentedTest {
    private val inputs = CanvasInputs()
    private val unbuffered = mutableListOf<Int>()
    private val finished = mutableListOf<Stroke>()
    private val predictor = FakePredictor()
    private val gesture = StylusGesture(inputs) { ViewportTransform() }
    private val downTime = SystemClock.uptimeMillis()

    init {
        inputs.requestUnbufferedDispatch = { unbuffered += it.actionMasked }
        inputs.onStrokeFinished = { finished += it }
        inputs.predictor = predictor
    }

    @Test
    fun predictedPointsAreDrawnButNeverInked() {
        onMain {
            gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false)
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 20f), 0)
        }

        assertEquals("the prediction reaches the live layer", listOf(400.0), gesture.livePrediction.map { it.x })
        assertEquals("but not the live stroke", listOf(10.0, 20.0), gesture.liveStroke.map { it.x })

        onMain { gesture.finish(stylus(MotionEvent.ACTION_UP, 30f), 0) }

        assertEquals("the committed stroke has only real samples", listOf(10.0, 20.0, 30.0), finished.single().points.map { it.x })
        assertTrue("the prediction ends with the stroke", gesture.livePrediction.isEmpty())
        assertEquals(
            "the predictor sees the whole stream, up included",
            listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP),
            predictor.recorded,
        )
    }

    @Test
    fun aCancelledStrokeStillEndsThePredictorsStream() {
        onMain {
            gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false)
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 20f), 0)
            // What the controller does on ACTION_CANCEL (palm rejection).
            gesture.clear()
        }

        assertEquals(
            listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL),
            predictor.recorded,
        )
        assertEquals("the cancel is for the pen", listOf(PEN), predictor.cancelledPointers)

        onMain { gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false) }
        assertEquals("the next stroke starts a fresh stream", MotionEvent.ACTION_DOWN, predictor.recorded.last())
    }

    @Test
    fun aHandLandingMidStrokeEndsPredictionWithoutAGap() {
        onMain {
            gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false)
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 20f), 0)
            gesture.move(penThenFinger(MotionEvent.ACTION_MOVE, 30f), 0)
        }
        assertTrue("no prediction once a hand is down", gesture.livePrediction.isEmpty())

        onMain {
            // The hand lifts, the pen draws on alone, then lifts beside it.
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 40f), 0)
            gesture.finish(penThenFinger(MotionEvent.ACTION_POINTER_UP, 50f), 0)
        }

        assertEquals(
            "the stream ends when the hand lands, and nothing after the gap reaches the predictor",
            listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL),
            predictor.recorded,
        )
        assertEquals(listOf(10.0, 20.0, 30.0, 40.0, 50.0), finished.single().points.map { it.x })
    }

    @Test
    fun theStreamAsksForUnbufferedDispatchOnce() {
        onMain {
            gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false)
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 20f), 0)
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 30f), 0)
            gesture.finish(stylus(MotionEvent.ACTION_UP, 40f), 0)
        }

        assertEquals(listOf(MotionEvent.ACTION_DOWN), unbuffered)

        onMain { gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false) }
        assertEquals("the next stroke asks again", listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_DOWN), unbuffered)
    }

    @Test
    fun aPenJoiningARestingHandAsksOnItsFirstMoveAndIsNotPredicted() {
        onMain {
            gesture.start(withFinger(MotionEvent.ACTION_POINTER_DOWN, 10f), 1, hoverButtonEraserArmed = false)
            gesture.move(withFinger(MotionEvent.ACTION_MOVE, 20f), 1)
            gesture.move(withFinger(MotionEvent.ACTION_MOVE, 30f), 1)
        }

        // The view ignores a request made on ACTION_POINTER_DOWN.
        assertEquals(listOf(MotionEvent.ACTION_MOVE), unbuffered)
        assertTrue("the predictor never saw a stream it did not start", predictor.recorded.isEmpty())
        assertEquals(listOf(10.0, 20.0, 30.0), gesture.liveStroke.map { it.x })
    }

    @Test
    fun theEraserIsNeitherUnbufferedNorPredicted() {
        inputs.selectedTool = CanvasTool.Eraser
        onMain {
            gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false)
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 20f), 0)
            gesture.finish(stylus(MotionEvent.ACTION_UP, 30f), 0)
        }

        assertTrue(unbuffered.isEmpty())
        assertTrue(predictor.recorded.isEmpty())
    }

    @Test
    fun aPredictorThatRejectsTheStreamNeverCostsTheStroke() {
        predictor.rejects = true
        onMain {
            gesture.start(stylus(MotionEvent.ACTION_DOWN, 10f), 0, hoverButtonEraserArmed = false)
            gesture.move(stylus(MotionEvent.ACTION_MOVE, 20f), 0)
            gesture.finish(stylus(MotionEvent.ACTION_UP, 30f), 0)
        }

        assertEquals("predicting stops after the first rejection", 1, predictor.attempts)
        assertEquals(listOf(10.0, 20.0, 30.0), finished.single().points.map { it.x })
    }

    private fun stylus(
        action: Int,
        x: Float,
    ): MotionEvent =
        MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            1,
            arrayOf(pointer(PEN, MotionEvent.TOOL_TYPE_STYLUS)),
            arrayOf(coords(x, 50f)),
            0,
            0,
            1f,
            1f,
            0,
            0,
            android.view.InputDevice.SOURCE_STYLUS,
            0,
        )

    // The pen started the stream (pointer 0); a finger joined as pointer 1.
    private fun penThenFinger(
        action: Int,
        x: Float,
    ): MotionEvent =
        MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            2,
            arrayOf(pointer(PEN, MotionEvent.TOOL_TYPE_STYLUS), pointer(FINGER, MotionEvent.TOOL_TYPE_FINGER)),
            arrayOf(coords(x, 50f), coords(300f, 300f)),
            0,
            0,
            1f,
            1f,
            0,
            0,
            android.view.InputDevice.SOURCE_TOUCHSCREEN or android.view.InputDevice.SOURCE_STYLUS,
            0,
        )

    // A finger (pointer 0) already resting, the pen as pointer 1.
    private fun withFinger(
        action: Int,
        x: Float,
    ): MotionEvent {
        val masked = if (action == MotionEvent.ACTION_POINTER_DOWN) action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT) else action
        return MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            masked,
            2,
            arrayOf(pointer(FINGER, MotionEvent.TOOL_TYPE_FINGER), pointer(PEN, MotionEvent.TOOL_TYPE_STYLUS)),
            arrayOf(coords(300f, 300f), coords(x, 50f)),
            0,
            0,
            1f,
            1f,
            0,
            0,
            android.view.InputDevice.SOURCE_TOUCHSCREEN or android.view.InputDevice.SOURCE_STYLUS,
            0,
        )
    }

    private fun pointer(
        id: Int,
        toolType: Int,
    ) = MotionEvent.PointerProperties().apply {
        this.id = id
        this.toolType = toolType
    }

    private fun coords(
        x: Float,
        y: Float,
    ) = MotionEvent.PointerCoords().apply {
        this.x = x
        this.y = y
        pressure = 0.5f
    }

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    /** Predicts the pen at x=400 every time. */
    private inner class FakePredictor : MotionEventPredictor {
        val recorded = mutableListOf<Int>()
        val cancelledPointers = mutableListOf<Int>()
        var rejects = false
        var attempts = 0

        override fun record(event: MotionEvent) {
            attempts += 1
            if (rejects) throw IllegalArgumentException("inconsistent stream")
            recorded += event.actionMasked
            if (event.actionMasked == MotionEvent.ACTION_CANCEL) cancelledPointers += event.getPointerId(0)
        }

        override fun predict(): MotionEvent = stylus(MotionEvent.ACTION_MOVE, 400f)
    }
}
