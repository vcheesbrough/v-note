package link.desync.sovereignnotes

import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import link.desync.sovereignnotes.SignInEnvironment.Held
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * #678: another app *starts* `MainActivity` with a "completed sign-in" that
 * answers nothing this app sent to the browser — well formed, or with extras
 * AppAuth never wrote. The app starts as it would from the launcher: no code
 * is exchanged, nothing is stored, and it does not crash. The intent is then
 * spent (#188), so rotating the activity changes none of that.
 */
@RunWith(AndroidJUnit4::class)
class ForgedSignInRedirectLaunchInstrumentedTest {
    private val environment = SignInEnvironment { Held.Nothing }
    private val composeRule = createEmptyComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environment).around(composeRule)

    @Test
    fun aForgedRedirectThatStartsTheActivityIsALaunchLikeAnyOther() {
        startsSignedOut(forgedSignInRedirect(environment.tokenEndpoint))
    }

    @Test
    fun aMalformedRedirectThatStartsTheActivityDoesNotCrashIt() {
        startsSignedOut(malformedSignInRedirect())
    }

    // A refused intent is spent like a taken one (#188): neither this
    // instance nor a recreated one holds it.
    private fun startsSignedOut(intent: Intent) {
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            awaitSignedOut()
            scenario.assertHoldsNoLiveSignIn()

            scenario.recreate()

            awaitSignedOut()
            SystemClock.sleep(SETTLE_MILLIS)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            assertEquals("no code was exchanged", 0, environment.tokenRequests.get())
            assertNull(environment.tokenStore.accessToken())
            assertNull(environment.store.identity.current())
            scenario.assertHoldsNoLiveSignIn()
        }
    }

    private fun awaitSignedOut() {
        composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS) {
            composeRule.onAllNodesWithText("Sign in to continue").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private companion object {
        const val AWAIT_MILLIS = 15_000L

        // For a request that should not happen to have happened.
        const val SETTLE_MILLIS = 1_000L
    }
}
