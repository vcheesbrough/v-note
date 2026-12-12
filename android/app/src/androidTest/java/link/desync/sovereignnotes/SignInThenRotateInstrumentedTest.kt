package link.desync.sovereignnotes

import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEW_TOKEN
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEXT
import link.desync.sovereignnotes.SignInEnvironment.Held
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * #188: the user signs in, waits for the library, and rotates the device.
 * The recreated instance carries on signed in. It shows no error, makes no
 * second exchange of the sign-in's code (the provider refuses a spent code:
 * "the provided grant or refresh token is invalid"), and reloads the
 * session as any start does.
 *
 * Both ways a sign-in reaches the activity: delivered to the activity that
 * is running, and as the intent that starts it (the activity was gone while
 * the browser was up). In the second, the redirect is spent once handled,
 * in the activity's intent, which is what a recreated instance is handed.
 * So is a cancellation that starts it.
 */
@RunWith(AndroidJUnit4::class)
class SignInThenRotateInstrumentedTest {
    private val environment = SignInEnvironment { Held.Nothing }
    private val tokenStore get() = environment.tokenStore
    private val store get() = environment.store
    private val composeRule = createEmptyComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environment).around(composeRule)

    @Test
    fun aSignInDeliveredToTheRunningActivityThenRotatedStaysSignedIn() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            await("the signed-out screen") { hasText("Sign in to continue") }
            val tokenEndpoint = environment.tokenEndpoint
            scenario.onActivity { it.completeSignIn(tokenEndpoint) }

            rotateOnceSignedIn(scenario)
        }
    }

    @Test
    fun aSignInThatStartedTheActivityThenRotatedStaysSignedIn() {
        ActivityScenario.launch<MainActivity>(signInRedirect(environment.tokenEndpoint)).use { scenario ->
            rotateOnceSignedIn(scenario)
        }
    }

    // The user backed out of the browser, and the cancellation is what
    // starts the activity. It is spent like a redirect: the rotated
    // instance is signed out, and cancels nothing again.
    @Test
    fun aCancellationThatStartedTheActivityThenRotatedIsSpent() {
        ActivityScenario.launch<MainActivity>(signInCancellation(environment.tokenEndpoint)).use { scenario ->
            await("the cancellation to be reported") { hasText("Sign in was canceled") }
            assertNull("the sign-in that was out is over", pendingAuthorization().current())
            scenario.assertHoldsNoLiveSignIn()

            scenario.recreate()

            await("the signed-out screen") { hasText("Sign in to continue") }
            assertEquals("no code was exchanged", 0, environment.tokenRequests.get())
            assertNull(tokenStore.accessToken())
            scenario.assertHoldsNoLiveSignIn()
        }
    }

    private fun rotateOnceSignedIn(scenario: ActivityScenario<MainActivity>) {
        await("the library, signed in") { hasTag("create-page-button") }
        // The identity is saved just after the tokens, on the main thread.
        await("the sign-in to be stored") {
            tokenStore.accessToken() == NEW_TOKEN && store.identity.current()?.sub == NEXT.sub
        }
        // Settled before the rotation, so what is counted after it is the
        // recreated instance's own.
        await("the library to load from the server") { libraryLoads() >= 1 }
        scenario.assertHoldsNoLiveSignIn()
        val profileChecks = environment.meAskedAt.size
        val libraryLoads = libraryLoads()

        scenario.recreate()

        // A reloaded session loads the library from the server and checks
        // `/me` in the background, both with the stored sign-in's token.
        await("the recreated instance to reload the session") {
            environment.meAskedAt.size > profileChecks && libraryLoads() > libraryLoads
        }
        await("the library, signed in") { hasTag("create-page-button") }
        // A second exchange, and the error it ends in, would have come as the
        // instance started.
        SystemClock.sleep(SETTLE_MILLIS)
        assertEquals("the code was exchanged once", 1, environment.tokenRequests.get())
        // The session's error screen is the only one with Retry.
        assertEquals("no error screen", false, hasText("Retry"))
        assertEquals("not the reported error", false, hasText("Token request failed", substring = true))
        assertEquals("still signed in", true, hasTag("create-page-button"))
        assertEquals(NEW_TOKEN, tokenStore.accessToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)
        scenario.assertHoldsNoLiveSignIn()
    }

    // Library fetches that carried the sign-in's token.
    private fun libraryLoads(): Int = environment.usedTheNewToken().count { it == "/api/v10/pages" }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS, condition = condition)
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("timed out waiting for $what", timeout)
        }
    }

    private fun hasTag(tag: String): Boolean = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun hasText(
        text: String,
        substring: Boolean = false,
    ): Boolean = composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()

    private companion object {
        const val AWAIT_MILLIS = 15_000L

        // For a request that should not happen to have happened.
        const val SETTLE_MILLIS = 1_000L
    }
}
