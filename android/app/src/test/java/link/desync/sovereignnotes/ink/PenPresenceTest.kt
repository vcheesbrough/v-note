package link.desync.sovereignnotes.ink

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

    // A button pressed mid-stroke is not the pen hovering: lifted straight
    // out of range afterwards, it is gone like any other pen.
    @Test
    fun aButtonPressedMidStrokeDoesNotKeepTheLiftedPenNear() {
        val pen = PenPresence()
        pen.land(1_000L)
        pen.hover(MotionEvent.ACTION_BUTTON_PRESS, 1_100L)
        pen.lift(1_400L)

        assertFalse(pen.isNear(1_400L + PEN_HANDOFF_MILLIS + 1))
    }

    @Test
    fun aButtonReleasedMidStrokeDoesNotKeepTheLiftedPenNear() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 990L)
        pen.land(1_000L)
        pen.hover(MotionEvent.ACTION_BUTTON_RELEASE, 1_100L)
        pen.lift(1_400L)

        assertFalse(pen.isNear(1_400L + PEN_HANDOFF_MILLIS + 1))
    }

    // A lift the canvas never saw: the next stream starts with nothing down.
    @Test
    fun aNewStreamEndsAContactWhoseLiftWasMissed() {
        val pen = PenPresence()
        pen.land(1_000L)
        pen.streamStarted()

        assertFalse(pen.isNear(1_000L + PEN_HANDOFF_MILLIS + 1))
    }

    @Test
    fun aHoverAfterAMissedLiftEndsTheContact() {
        val pen = PenPresence()
        pen.land(1_000L)
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_400L)
        pen.hover(MotionEvent.ACTION_HOVER_EXIT, 1_410L)

        assertFalse(pen.isNear(1_410L + PEN_HANDOFF_MILLIS + 1))
    }

    // Off the canvas's edge, onto the top bar, and out of range there: the
    // canvas's last hover event was a move, but Compose said the pen left.
    @Test
    fun aPenThatLeftTheCanvasIsNotNearOnceTheHandoffHasPassed() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_000L)
        pen.leave(1_020L)

        assertTrue(pen.isNear(1_020L + PEN_HANDOFF_MILLIS))
        assertFalse(pen.isNear(1_020L + PEN_HANDOFF_MILLIS + 1))
    }

    @Test
    fun aForgottenPenIsNotNear() {
        val pen = PenPresence()
        pen.hover(MotionEvent.ACTION_HOVER_MOVE, 1_000L)
        pen.forget()

        assertFalse(pen.isNear(1_001L))
    }
}
