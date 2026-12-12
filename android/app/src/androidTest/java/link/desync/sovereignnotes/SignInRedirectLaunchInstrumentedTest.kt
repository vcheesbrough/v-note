package link.desync.sovereignnotes

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEW_TOKEN
import link.desync.sovereignnotes.SignInEnvironment.Companion.NEXT
import link.desync.sovereignnotes.SignInEnvironment.Held
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * #676: the redirect that completes a sign-in *starts* the activity (it was
 * gone while the browser was up), so the redirect is the activity's intent.
 * Its code is exchanged by the instance it started and by no other, and the
 * redirect is then spent (#188): an instance recreated in the same process
 * is handed it spent, without its response.
 *
 * No Compose rule: this test launches the activity itself, with the
 * redirect, and reads what came of it from the device and the server.
 */
@RunWith(AndroidJUnit4::class)
class SignInRedirectLaunchInstrumentedTest {
    private val environment = SignInEnvironment { Held.Nothing }
    private val tokenStore get() = environment.tokenStore
    private val store get() = environment.store

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environment)

    @Test
    fun aRedirectThatStartedTheActivityIsExchangedOnceHoweverOftenItIsRecreated() {
        ActivityScenario.launch<MainActivity>(signInRedirect(environment.tokenEndpoint)).use { scenario ->
            await("the sign-in to be stored") { tokenStore.accessToken() == NEW_TOKEN }

            repeat(RECREATIONS) { scenario.recreate() }

            // A second exchange would have been asked for as each instance
            // started.
            SystemClock.sleep(SETTLE_MILLIS)
            assertEquals("the code was exchanged once", 1, environment.tokenRequests.get())
            assertEquals(NEW_TOKEN, tokenStore.accessToken())
            assertEquals(NEXT.sub, store.identity.current()?.sub)
        }
    }

    // Recreated before `/me` has answered: the new instance exchanges no
    // code, and asks `/me` with the tokens the first exchange gave.
    @Test
    fun aRedirectThatStartedTheActivityIsNotExchangedAgainWhileTheProfileCheckIsOut() {
        environment.meDelayMillis = ME_DELAY_MILLIS
        ActivityScenario.launch<MainActivity>(signInRedirect(environment.tokenEndpoint)).use { scenario ->
            await("/me to be asked") { environment.meAskedAt.size >= 1 }

            scenario.recreate()

            await("the sign-in to be stored") { tokenStore.accessToken() == NEW_TOKEN }
            // The identity is saved just after the tokens, on the main thread.
            await("the identity to be saved") { store.identity.current()?.sub == NEXT.sub }
            assertEquals("the code was exchanged once", 1, environment.tokenRequests.get())
            assertEquals(
                "nothing used the sign-in's token before the new instance's /me answered",
                emptyList<String>(),
                environment.usedTheNewTokenBefore(environment.meAskedAt[1] + ME_DELAY_MILLIS),
            )
        }
    }

    private fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + AWAIT_MILLIS
        while (!condition()) {
            if (SystemClock.elapsedRealtime() > deadline) fail("timed out waiting for $what")
            SystemClock.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        const val RECREATIONS = 3
        const val ME_DELAY_MILLIS = 3_000L
        const val AWAIT_MILLIS = 15_000L
        const val POLL_MILLIS = 50L

        // For a request that should not happen to have happened.
        const val SETTLE_MILLIS = 1_000L
    }
}
