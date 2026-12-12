package link.desync.sovereignnotes

import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEW_REFRESH
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEW_TOKEN
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEXT
import link.desync.sovereignnotes.SignInEnvironment.Companion.OLD_TOKEN
import link.desync.sovereignnotes.SignInEnvironment.Companion.PREVIOUS
import link.desync.sovereignnotes.SignInEnvironment.Held
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * #676: the activity is recreated (a rotation, a dark-mode switch, a resize)
 * while a sign-in is under way. The sign-in is held outside the instance, so
 * the one that follows carries on with it: the user is not sent back through
 * the browser, the code is exchanged once, and the identity-switch dialog is
 * still there.
 *
 * #671's guarantee holds across it: until `/me` has said who signed in and
 * the app has decided what that does to this install, the sign-in's token
 * reaches nothing but `/me` — from the instance that went away as from the
 * one that took over.
 *
 * The sign-in is delivered as AppAuth delivers it ([completeSignIn]). What
 * the device holds follows from the test's name ([Held]).
 */
@RunWith(AndroidJUnit4::class)
class SignInSurvivesRecreateInstrumentedTest {
    private val environment =
        SignInEnvironment { methodName ->
            when {
                methodName.startsWith("owing") -> Held.AnIdentityOwing
                methodName.startsWith("signedIn") -> Held.AnIdentity
                else -> Held.Nothing
            }
        }
    private val tokenStore get() = environment.tokenStore
    private val store get() = environment.store

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environment).around(composeRule)

    // Recreated while `/me` is out: the instance that asked is gone and
    // adopts nothing, and the next asks again with the tokens that were held.
    @Test
    fun signedOutRecreatedWhileTheProfileCheckIsOutTheSignInIsKept() {
        awaitText("Sign in to continue")
        environment.meDelayMillis = ME_DELAY_MILLIS
        completeSignIn()
        awaitProfileChecks(1)

        recreate()

        awaitProfileChecks(2)
        awaitTag("create-page-button")
        assertEquals(NEW_TOKEN, tokenStore.accessToken())
        assertEquals(NEW_REFRESH, tokenStore.refreshToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)
        assertEquals("the code was exchanged once: no second sign-in", 1, environment.tokenRequests.get())
        // The new instance's `/me` answers no sooner than its delay after it
        // was asked. The first one's answer came earlier, to an instance that
        // had gone: adopting it would have loaded the library by then.
        assertEquals(
            "nothing used the sign-in's token before the new instance's /me answered",
            emptyList<String>(),
            environment.usedTheNewTokenBefore(environment.meAskedAt[1] + ME_DELAY_MILLIS),
        )
    }

    // Recreated on the error screen a failed `/me` leaves: the sign-in is
    // still held, unstored, and Retry asks again.
    @Test
    fun signedOutRecreatedOnTheErrorScreenRetryStillHasTheSignIn() {
        awaitText("Sign in to continue")
        environment.signsInAs = null
        completeSignIn()
        awaitText("HTTP 500", substring = true)

        recreate()

        // The new instance asks, and is refused as the first was.
        awaitProfileChecks(2)
        awaitText("HTTP 500", substring = true)
        assertNull("an unidentified sign-in is not stored", tokenStore.accessToken())
        assertNull(store.identity.current())

        environment.signsInAs = NEXT
        composeRule.onNodeWithText("Retry").performClick()

        awaitTag("create-page-button")
        assertEquals(NEW_TOKEN, tokenStore.accessToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)
        assertEquals("the code was exchanged once: no second sign-in", 1, environment.tokenRequests.get())
    }

    // Recreated while the code is being exchanged: the exchange is not the
    // instance's, so it finishes and the next instance takes its answer.
    // Recreating it again after that exchanges nothing.
    @Test
    fun signedOutRecreatedWhileTheCodeIsExchangedTheSignInCompletes() {
        awaitText("Sign in to continue")
        environment.tokenDelayMillis = TOKEN_DELAY_MILLIS
        completeSignIn()
        composeRule.waitUntil(timeoutMillis = 10_000) { environment.tokenRequests.get() == 1 }

        recreate()

        awaitTag("create-page-button")
        assertEquals(NEW_TOKEN, tokenStore.accessToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)

        recreate()
        recreate()

        awaitTag("create-page-button")
        // A second exchange would have been asked for as the instance started.
        SystemClock.sleep(SETTLE_MILLIS)
        assertEquals("the code was exchanged once", 1, environment.tokenRequests.get())
        assertEquals(NEW_TOKEN, tokenStore.accessToken())
    }

    // Recreated while the code is being exchanged, and the exchange then
    // fails. The new instance is waiting on nothing else, so it is the one
    // that has to say so: the error screen, not a spinner for ever.
    @Test
    fun signedOutRecreatedWhileTheCodeIsExchangedAFailedExchangeIsStillReported() {
        awaitText("Sign in to continue")
        environment.tokenDelayMillis = TOKEN_DELAY_MILLIS
        environment.tokenFails = true
        completeSignIn()
        composeRule.waitUntil(timeoutMillis = 10_000) { environment.tokenRequests.get() == 1 }

        recreate()

        awaitText("Token request failed", substring = true)
        assertEquals("the code was not tried again", 1, environment.tokenRequests.get())
        assertNull("nothing was stored", tokenStore.accessToken())
        assertNull(store.identity.current())
        assertEquals("there was no token to ask /me with", 0, environment.meAskedAt.size)
    }

    // The user signs out while the code is being exchanged. The exchange
    // finishes, and its answer is nobody's: signing out is not undone by a
    // sign-in that was still on its way.
    @Test
    fun signedInSigningOutWhileTheCodeIsExchangedDropsTheSignIn() {
        awaitTag("create-page-button")
        environment.tokenDelayMillis = TOKEN_DELAY_MILLIS
        // Sign-out opens the provider's end-session page in a browser, which
        // a test must not: the launch is taken here instead.
        val browser =
            InstrumentationRegistry.getInstrumentation().addMonitor(
                IntentFilter(Intent.ACTION_VIEW).apply {
                    addDataScheme("https")
                    addDataScheme("http")
                },
                null,
                true,
            )
        try {
            completeSignIn()
            composeRule.waitUntil(timeoutMillis = 10_000) { environment.tokenRequests.get() == 1 }

            composeRule.onNodeWithTag("main-menu-button").performClick()
            composeRule.onNodeWithText("Sign out").performClick()

            awaitText("Sign in to continue")
            // Past the exchange's answer, and long enough to act on it.
            SystemClock.sleep(TOKEN_DELAY_MILLIS + SETTLE_MILLIS)
            assertNull("the sign-in was not stored", tokenStore.accessToken())
            assertEquals("/me was never asked with its token", 0, environment.meAskedAt.size)
            assertEquals(emptyList<String>(), environment.usedTheNewToken())
            assertEquals("the device's identity is kept, signed out", true, store.identity.signedOut())
            awaitText("Sign in to continue")
        } finally {
            InstrumentationRegistry.getInstrumentation().removeMonitor(browser)
        }
    }

    // The device is signed in and the same identity signs in again. The
    // recreated instance syncs on with the device's own tokens, asks `/me`
    // again, and stores the sign-in's only once it has answered.
    @Test
    fun signedInRecreatedWhileTheProfileCheckIsOutTheSignInIsKept() {
        awaitTag("create-page-button")
        environment.signsInAs = PREVIOUS
        environment.meDelayMillis = ME_DELAY_MILLIS
        completeSignIn()
        awaitProfileChecks(1)

        recreate()

        awaitProfileChecks(2)
        assertEquals("not stored while /me is out", OLD_TOKEN, tokenStore.accessToken())
        composeRule.waitUntil(timeoutMillis = 15_000) { tokenStore.accessToken() == NEW_TOKEN }
        assertEquals(NEW_REFRESH, tokenStore.refreshToken())
        assertEquals(PREVIOUS.sub, store.identity.current()?.sub)
        assertEquals("the code was exchanged once: no second sign-in", 1, environment.tokenRequests.get())
        assertEquals(
            "nothing used the sign-in's token before the new instance's /me answered",
            emptyList<String>(),
            environment.usedTheNewTokenBefore(environment.meAskedAt[1] + ME_DELAY_MILLIS),
        )
    }

    // Recreated with the identity-switch dialog open: it is still there,
    // nothing syncs while the user decides, and the sign-in's tokens are
    // still held for Delete and continue — stored only after the reset.
    @Test
    fun owingRecreatedWithTheSwitchDialogOpenDeleteAndContinueStillSwitches() {
        recreateWithTheSwitchDialogOpen()

        val confirmedAt = SystemClock.elapsedRealtime()
        composeRule.onNodeWithTag("identity-switch-delete").performClick()

        // The tokens are the last thing the takeover stores.
        composeRule.waitUntil(timeoutMillis = 10_000) { tokenStore.accessToken() == NEW_TOKEN }
        assertEquals(NEW_REFRESH, tokenStore.refreshToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)
        assertEquals("the previous identity's changes are gone", 0, store.outbox.read.unsyncedCount())
        awaitTag("create-page-button")
        // The new identity's library loads with its token: sync is running.
        composeRule.waitUntil(timeoutMillis = 10_000) { environment.usedTheNewToken().contains("/api/v10/pages") }
        assertEquals(
            "nothing used the new token before the user confirmed",
            emptyList<String>(),
            environment.usedTheNewTokenBefore(confirmedAt),
        )
        assertEquals("the code was exchanged once: no second sign-in", 1, environment.tokenRequests.get())
    }

    // Cancel in the recreated instance changes nothing, as it did in the
    // one that opened the dialog: the device's identity syncs on.
    @Test
    fun owingRecreatedWithTheSwitchDialogOpenCancelStillChangesNothing() {
        recreateWithTheSwitchDialogOpen()

        val upgradesBeforeCancel = environment.pageUpgrades.get()
        composeRule.onNodeWithTag("identity-switch-cancel").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag("identity-switch-dialog").fetchSemanticsNodes().isEmpty()
        }
        assertEquals("the previous sign-in is still there", OLD_TOKEN, tokenStore.accessToken())
        assertEquals("old-refresh", tokenStore.refreshToken())
        assertEquals(PREVIOUS.sub, store.identity.current()?.sub)
        assertEquals("the owed change is still owed", 1, store.outbox.read.unsyncedCount())
        // Sync is running again for the identity the device holds.
        composeRule.waitUntil(timeoutMillis = 10_000) { environment.pageUpgrades.get() > upgradesBeforeCancel }
        assertEquals("the new identity's token was never used", emptyList<String>(), environment.usedTheNewToken())
    }

    // A different identity signs in over an owed change, and the activity
    // is recreated under the dialog that asks about it.
    private fun recreateWithTheSwitchDialogOpen() {
        composeRule.waitUntil(timeoutMillis = 10_000) { environment.pageUpgrades.get() >= 1 }
        completeSignIn()
        awaitTag("identity-switch-dialog")

        recreate()

        awaitTag("identity-switch-dialog")
        assertEquals("the sign-in's tokens are not stored while the user decides", OLD_TOKEN, tokenStore.accessToken())
        assertEquals("/me had answered: the new instance does not ask again", 1, environment.meAskedAt.size)
        // A sync started by the new instance would have tried the owed page
        // at once.
        val upgradesWhileDeciding = environment.pageUpgrades.get()
        SystemClock.sleep(DECIDING_WINDOW_MILLIS)
        assertEquals("nothing syncs while the user decides", upgradesWhileDeciding, environment.pageUpgrades.get())
        assertEquals("nothing synced with the new identity's token", emptyList<String>(), environment.usedTheNewToken())
    }

    private fun completeSignIn() {
        val tokenEndpoint = environment.tokenEndpoint
        composeRule.runOnUiThread { composeRule.activity.completeSignIn(tokenEndpoint) }
    }

    private fun recreate() {
        composeRule.activityRule.scenario.recreate()
    }

    // `/me` has been asked [count] times with the sign-in's token.
    private fun awaitProfileChecks(count: Int) {
        composeRule.waitUntil(timeoutMillis = 10_000) { environment.meAskedAt.size >= count }
    }

    private fun awaitTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = 15_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitText(
        text: String,
        substring: Boolean = false,
    ) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private companion object {
        // Long enough for the activity to be recreated while it is out, and
        // for anything that would use a stored token to do so.
        const val ME_DELAY_MILLIS = 3_000L
        const val TOKEN_DELAY_MILLIS = 3_000L

        // Longer than the owed page's first backoff steps.
        const val DECIDING_WINDOW_MILLIS = 4_000L

        // For a request that should not happen to have happened.
        const val SETTLE_MILLIS = 1_000L
    }
}
