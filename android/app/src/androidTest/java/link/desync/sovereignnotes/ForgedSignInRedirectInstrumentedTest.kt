package link.desync.sovereignnotes

import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEW_TOKEN
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEXT
import link.desync.sovereignnotes.SignInEnvironment.Companion.OLD_TOKEN
import link.desync.sovereignnotes.SignInEnvironment.Companion.PREVIOUS
import link.desync.sovereignnotes.SignInEnvironment.Held
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * #678: `MainActivity` is exported, so another app on the device can hand it
 * a "completed sign-in". One that does not answer a sign-in this app sent to
 * the browser changes nothing: no code is exchanged, nothing is stored, and
 * the screen stays as it was. The browser's own redirect still signs in.
 *
 * The intents arrive as another app's would, at the running activity
 * (`onNewIntent`); one that *starts* the activity is
 * ForgedSignInRedirectLaunchInstrumentedTest. What the device holds follows
 * from the test's name ([Held]).
 */
@RunWith(AndroidJUnit4::class)
class ForgedSignInRedirectInstrumentedTest {
    private val environment =
        SignInEnvironment { methodName -> if (methodName.startsWith("signedIn")) Held.AnIdentity else Held.Nothing }
    private val tokenStore get() = environment.tokenStore
    private val store get() = environment.store

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environment).around(composeRule)

    @Test
    fun signedOutAForgedRedirectChangesNothing() {
        awaitText(SIGNED_OUT)

        deliver(forgedSignInRedirect(environment.tokenEndpoint))

        assertNothingCameOfIt()
        assertNull(tokenStore.accessToken())
        assertNull(store.identity.current())
        composeRule.onNodeWithText(SIGNED_OUT).assertIsDisplayed()
    }

    // The login fixation: a different identity's sign-in, with nothing owed,
    // would reset the install without asking (#159).
    @Test
    fun signedInAForgedRedirectChangesNothing() {
        awaitTag(LIBRARY)

        deliver(forgedSignInRedirect(environment.tokenEndpoint))

        assertNothingCameOfIt()
        assertEquals(OLD_TOKEN, tokenStore.accessToken())
        assertEquals(PREVIOUS.sub, store.identity.current()?.sub)
        assertEquals("the library is the previous identity's still", 1, store.library.pages().size)
        composeRule.onNodeWithTag(LIBRARY).assertIsDisplayed()
    }

    // With a sign-in out, a forgery neither completes it nor ends it: the
    // browser's redirect, arriving after, is the sign-in.
    @Test
    fun aForgedRedirectDoesNotAnswerTheSignInThatIsOut() {
        awaitText(SIGNED_OUT)
        val browsers = signInRedirect(environment.tokenEndpoint)

        deliver(forgedSignInRedirect(environment.tokenEndpoint))
        assertNothingCameOfIt()
        composeRule.onNodeWithText(SIGNED_OUT).assertIsDisplayed()

        deliver(browsers)
        composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS) {
            tokenStore.accessToken() == NEW_TOKEN && store.identity.current()?.sub == NEXT.sub
        }
        assertEquals(1, environment.tokenRequests.get())
    }

    // A sign-in is answered once: its redirect, sent again by anyone, is
    // not a second sign-in.
    @Test
    fun aRedirectDeliveredAgainIsNotExchangedAgain() {
        awaitText(SIGNED_OUT)
        val browsers = signInRedirect(environment.tokenEndpoint)
        deliver(browsers)
        composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS) { tokenStore.accessToken() == NEW_TOKEN }
        awaitTag(LIBRARY)

        deliver(browsers)

        SystemClock.sleep(SETTLE_MILLIS)
        assertEquals("the code was exchanged once", 1, environment.tokenRequests.get())
        assertEquals("/me was asked once", 1, environment.meAskedAt.size)
        composeRule.onNodeWithTag(LIBRARY).assertIsDisplayed()
    }

    // The mark a launch redirect is spent with (#188) is the sender's word on
    // a delivered one, so the activity takes no notice of it: a redirect
    // that answers the sign-in out is the sign-in, marked or not, and it is
    // not kept as the activity's intent (#676).
    @Test
    fun aRedirectMarkedSpentBySomeoneElseIsStillTheSignIn() {
        awaitText(SIGNED_OUT)

        deliver(signInRedirect(environment.tokenEndpoint).putExtra(MainActivity.EXTRA_SIGN_IN_SPENT, true))

        composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS) {
            tokenStore.accessToken() == NEW_TOKEN && store.identity.current()?.sub == NEXT.sub
        }
        assertEquals("the code was exchanged once", 1, environment.tokenRequests.get())
        var held: String? = null
        composeRule.runOnUiThread { held = composeRule.activity.intent?.action }
        assertNotEquals("a redirect is not kept as the activity's intent", MainActivity.AUTH_COMPLETED_ACTION, held)
    }

    @Test
    fun signedOutAMalformedRedirectChangesNothing() {
        awaitText(SIGNED_OUT)

        deliver(malformedSignInRedirect())

        assertNothingCameOfIt()
        composeRule.onNodeWithText(SIGNED_OUT).assertIsDisplayed()
    }

    // With a sign-in out it is reported as one that failed, and the app
    // carries on: the browser's redirect still signs in.
    @Test
    fun aMalformedRedirectWhileASignInIsOutIsAFailedSignIn() {
        awaitText(SIGNED_OUT)
        val browsers = signInRedirect(environment.tokenEndpoint)

        deliver(malformedSignInRedirect())

        awaitText("Malformed authorization response", substring = true)
        assertEquals(0, environment.tokenRequests.get())

        deliver(browsers)
        composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS) { tokenStore.accessToken() == NEW_TOKEN }
    }

    @Test
    fun signedOutAForgedCancellationChangesNothing() {
        awaitText(SIGNED_OUT)

        deliver(cancellation())

        SystemClock.sleep(SETTLE_MILLIS)
        composeRule.onNodeWithText(SIGNED_OUT).assertIsDisplayed()
    }

    // The browser's own cancellation ends the sign-in: a redirect for it
    // that turns up afterwards answers nothing.
    @Test
    fun aCancelledSignInIsOver() {
        awaitText(SIGNED_OUT)
        val browsers = signInRedirect(environment.tokenEndpoint)

        deliver(cancellation())
        awaitText("Sign in was canceled", substring = true)

        deliver(browsers)
        assertNothingCameOfIt()
        assertNull(tokenStore.accessToken())
    }

    private fun cancellation(): Intent =
        Intent(InstrumentationRegistry.getInstrumentation().targetContext, MainActivity::class.java)
            .setAction(MainActivity.AUTH_CANCELED_ACTION)

    private fun deliver(intent: Intent) {
        composeRule.runOnUiThread {
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(composeRule.activity, intent)
        }
    }

    // Long enough for an exchange, and the `/me` after it, to have been asked.
    private fun assertNothingCameOfIt() {
        composeRule.waitForIdle()
        SystemClock.sleep(SETTLE_MILLIS)
        assertEquals("no code was exchanged", 0, environment.tokenRequests.get())
        assertEquals("nobody was asked who signed in", 0, environment.meAskedAt.size)
        assertEquals("nothing carried a new token", emptyList<String>(), environment.usedTheNewToken())
    }

    private fun awaitTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitText(
        text: String,
        substring: Boolean = false,
    ) {
        composeRule.waitUntil(timeoutMillis = AWAIT_MILLIS) {
            composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private companion object {
        const val SIGNED_OUT = "Sign in to continue"
        const val LIBRARY = "create-page-button"
        const val AWAIT_MILLIS = 15_000L

        // For a request that should not happen to have happened.
        const val SETTLE_MILLIS = 1_000L
    }
}
