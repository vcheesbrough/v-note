package link.desync.sovereignnotes

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import link.desync.sovereignnotes.ink.CanvasInputController
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #687: a rotation drops the gesture in progress
 * (`CanvasInputController.cancelGesture`), so the canvas never sees its pen
 * lift. That lift is what disarms the side-button eraser on the Samsung path,
 * which may never send a button release. The cancel disarms it instead, or
 * the pen's next plain contact erases rather than draws.
 *
 * Drives the controller directly: the rotation itself is
 * `RotateOpenPageInstrumentedTest`'s.
 */
@RunWith(AndroidJUnit4::class)
class CancelGestureInstrumentedTest {
    @Test
    fun aSideButtonEraseCancelledMidStrokeLeavesThePenDrawing() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val input = CanvasInputController(CoroutineScope(Job()))
            val erasing = SystemClock.uptimeMillis()
            input.send(pen(MotionEvent.ACTION_HOVER_MOVE, erasing, MotionEvent.BUTTON_STYLUS_PRIMARY))
            input.send(pen(MotionEvent.ACTION_DOWN, erasing, MotionEvent.BUTTON_STYLUS_PRIMARY))
            assertNull("the side button erases", input.stylus.liveStyle)

            input.cancelGesture()
            // The button is let go with the pen; the canvas no longer follows that pen.
            input.send(pen(MotionEvent.ACTION_UP, erasing, buttonState = 0))

            input.send(pen(MotionEvent.ACTION_DOWN, SystemClock.uptimeMillis(), buttonState = 0))
            assertNotNull("the next plain contact draws", input.stylus.liveStyle)
        }
    }

    private fun CanvasInputController.send(event: MotionEvent) {
        onMotionEvent(event)
        event.recycle()
    }

    private fun pen(
        action: Int,
        downTime: Long,
        buttonState: Int,
    ): MotionEvent =
        MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            1,
            arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_STYLUS
                },
            ),
            arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = 300f
                    y = 300f
                    pressure = 1f
                },
            ),
            0,
            buttonState,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_STYLUS,
            0,
        )
}
