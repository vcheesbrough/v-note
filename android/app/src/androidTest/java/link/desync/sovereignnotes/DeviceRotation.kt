package link.desync.sovereignnotes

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

    // Window and transition animations off while the rule holds (#395). The
    // app's window is still animating when [windowsTurning] goes false, and
    // the system maps an injected touch through the window's transform while
    // it runs: on API 29, edge to edge, a sweep injected straight after a
    // turn landed scaled, over 100 px from where it was aimed, and on the CI
    // emulator it erased the seed stroke below the one it was aimed at. How
    // a turn is animated is not what these tests are about.
    private val savedScales = mutableMapOf<String, String>()

    override fun before() {
        for (scale in ANIMATION_SCALES) {
            savedScales[scale] = shell("settings get global $scale").trim()
            shell("settings put global $scale 0")
        }
        turn(landscape = false)
    }

    override fun after() {
        turn(landscape = false)
        for ((scale, value) in savedScales) {
            if (value == "null" || value.isEmpty()) shell("settings delete global $scale") else shell("settings put global $scale $value")
        }
        savedScales.clear()
    }

    fun turn(landscape: Boolean) {
        uiAutomation.setRotation(if (landscape) UiAutomation.ROTATION_FREEZE_90 else UiAutomation.ROTATION_FREEZE_0)
    }

    // The app lays out at the new size before the window manager has
    // finished turning its windows. On API 29, a gesture injected in that
    // gap (up to most of a second) arrived in part or not at all, so a test
    // waits for this to be false before it touches the screen.
    fun windowsTurning(): Boolean = windowManagerState().contains(TURNING)

    private fun windowManagerState(): String = shell("dumpsys window")

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command)).use {
            it.readBytes().decodeToString()
        }

    private companion object {
        // Each window's state in `dumpsys window`, while it is being turned.
        const val TURNING = "mOrientationChanging=true"
        val ANIMATION_SCALES = listOf("window_animation_scale", "transition_animation_scale")
    }
}
