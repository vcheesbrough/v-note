package link.desync.vnote

import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource

/**
 * Turns the device, not just the activity (#687): `ActivityScenario.recreate()`
 * recreates the activity whatever its `configChanges` say, so it cannot show
 * what a real rotation does. Freezes the device in its natural (portrait)
 * orientation around the test, so the emulator's sensor cannot move it, and
 * leaves it frozen there.
 *
 * The rule cannot tell when the display has turned back: with no activity
 * up, the display it can read still reports the old rotation. A test that
 * turns the device turns it back itself while its activity can still say
 * so, or the next test's activity starts in landscape.
 *
 * Auto-rotate is deliberately not switched back on. On the CI emulator,
 * activities launched after a thaw started in landscape, so a thaw would
 * hand the next test, or the next test class, a turned device. Run by hand
 * on a real device, this leaves its auto-rotate off.
 */
internal class DeviceRotation : ExternalResource() {
    private val uiAutomation: UiAutomation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    override fun before() = turn(landscape = false)

    override fun after() = turn(landscape = false)

    fun turn(landscape: Boolean) {
        uiAutomation.setRotation(if (landscape) UiAutomation.ROTATION_FREEZE_90 else UiAutomation.ROTATION_FREEZE_0)
    }

    // The app lays out at the new size before the window manager has
    // finished turning its windows. On API 29, a gesture injected in that
    // gap (up to most of a second) arrived in part or not at all, so a test
    // waits for this to be false before it touches the screen.
    fun windowsTurning(): Boolean = windowManagerState().contains(TURNING)

    private fun windowManagerState(): String =
        ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand("dumpsys window")).use {
            it.readBytes().decodeToString()
        }

    private companion object {
        // Each window's state in `dumpsys window`, while it is being turned.
        const val TURNING = "mOrientationChanging=true"
    }
}
