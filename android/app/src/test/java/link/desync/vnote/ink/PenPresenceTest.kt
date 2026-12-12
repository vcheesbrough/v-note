package link.desync.vnote.ink

import android.view.MotionEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// #691: the side-button eraser latch is trusted only while the pen is around.
class PenPresenceTest {
    @Test
    fun aPenNeverSeenIsNotNear() {
        assertFalse(PenPresence().isNear(1_000L))
    }

    @Test
    fun aHoveringPenIsNearHoweverLongItHoldsStill() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_ENTER, 1_000L)
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_010L)

        assertTrue(pen.isNear(1_010L + PEN_HANDOFF_MILLIS * 10))
    }

    @Test
    fun aTouchingPenIsNearForTheWholeContact() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_000L)
        pen.land(1_005L)

        assertTrue(pen.isNear(1_005L + PEN_HANDOFF_MILLIS * 10))
    }

    // The card's sequence: erase with the button held, lift, hover, leave
    // range with the button still held, let go of it there, then a finger.
    @Test
    fun aContactLongAfterThePenLeftRangeIsNotThePen() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_000L)
        pen.land(1_005L)
        pen.lift(1_400L)
        pen.hover(MotionEvent.ACTION_HOVER_ENTER, 1_410L)
        pen.hover(MotionEvent.ACTION_HOVER_EXIT, 1_500L)

        assertFalse(pen.isNear(1_500L + PEN_HANDOFF_MILLIS + 1))
    }

    @Test
    fun aContactLongAfterThePenLiftedStraightOutOfRangeIsNotThePen() {
        val pen = PenPresence()
        pen.land(1_000L)
        pen.lift(1_400L)

        assertFalse(pen.isNear(1_400L + PEN_HANDOFF_MILLIS + 1))
    }

    // A pen landing ends its hover with an exit just before the contact: on
    // Samsung's misclassified stream that contact must still be the pen's.
    @Test
    fun aContactRightAfterTheHoverExitIsThePen() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_000L)
        pen.hover(MotionEvent.ACTION_HOVER_EXIT, 1_008L)

        assertTrue(pen.isNear(1_010L))
        assertTrue(pen.isNear(1_008L + PEN_HANDOFF_MILLIS))
    }

    @Test
    fun theButtonPressedInRangeCountsAsHovering() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_BUTTON_PRESS, 1_000L)

        assertTrue(pen.isNear(1_000L + PEN_HANDOFF_MILLIS * 10))
    }

    @Test
    fun aForgottenPenIsNotNear() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_000L)
        pen.forget()

        assertFalse(pen.isNear(1_001L))
    }
}
