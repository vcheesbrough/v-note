package link.desync.sovereignnotes

import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import link.desync.sovereignnotes.SignInEnvironment.Held
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.TokenStore
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationServiceConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * #679: the user taps Sign in, and the activity is recreated (a rotation, a
 * dark-mode switch, a resize) while OIDC discovery is out. The tap is not
 * lost: once discovery answers, the instance then alive opens the browser,
 * once, with no second tap. The instance that went away stays silent: it
 * never reaches its disposed `AuthorizationService`, and reports nothing.
 *
 * The identity provider and the browser are [FakeProvider]'s: an instrumented
 * test can reach neither. Everything between them runs as shipped.
 */
@RunWith(AndroidJUnit4::class)
class SignInStartSurvivesRecreateInstrumentedTest {
    // Signed out, and the API on loopback.
    private val environment = SignInEnvironment { Held.Nothing }
    private val provider = FakeProvider()
    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule =
        RuleChain
            .outerRule(SnapshotThreadGuard())
            .around(environment)
            .around(provider)
            .around(composeRule)

    @Test
    fun recreatedWhileDiscoveryIsOutTheNextInstanceOpensTheBrowserOnce() {
        tapSignInAndAwaitDiscovery()

        recreate()

        // The new instance waits on the sign-in under way rather than
        // offering Sign in again.
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Checking access").assertExists()
        assertEquals(0, composeRule.onAllNodesWithText("Sign in").fetchSemanticsNodes().size)

        provider.answerDiscovery()

        composeRule.waitUntil(timeoutMillis = 10_000) { provider.launches.isNotEmpty() }
        SystemClock.sleep(SETTLE_MILLIS)
        assertEquals("the browser opened once", 1, provider.launches.size)
        val (launchedBy, request) = provider.launches.single()
        assertEquals("one repository per instance", 2, provider.repositories.size)
        assertSame("by the instance that is alive", provider.repositories.last(), launchedBy)
        assertFalse("whose service is not disposed", launchedBy.disposed)
        assertEquals("discovery was asked once: no second sign-in", 1, provider.discoveries.get())
        assertEquals("the browser got the request the app remembered", request.state, pendingAuthorization().current()?.state)
        assertNoError()
    }

    // Discovery fails after the recreation. The new instance is the one
    // that says so; the one that went away says nothing.
    @Test
    fun recreatedWhileDiscoveryIsOutAFailedDiscoveryIsReportedByTheNextInstance() {
        tapSignInAndAwaitDiscovery()

        recreate()
        provider.failDiscovery(DISCOVERY_FAILURE)

        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(DISCOVERY_FAILURE, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("no browser opened", 0, provider.launches.size)
        assertNull("no sign-in is out", pendingAuthorization().current())
        assertEquals(1, provider.discoveries.get())
    }

    // The browser opened. Recreating the activity after that opens nothing
    // more: the sign-in it asked for has been handed over.
    @Test
    fun recreatedAfterTheBrowserOpenedItIsNotOpenedAgain() {
        tapSignInAndAwaitDiscovery()
        provider.answerDiscovery()
        composeRule.waitUntil(timeoutMillis = 10_000) { provider.launches.isNotEmpty() }

        recreate()
        recreate()

        composeRule.waitForIdle()
        SystemClock.sleep(SETTLE_MILLIS)
        assertEquals("the browser opened once", 1, provider.launches.size)
        assertSame("by the first instance", provider.repositories.first(), provider.launches.single().first)
        assertEquals(1, provider.discoveries.get())
    }

    private fun tapSignInAndAwaitDiscovery() {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText("Sign in to continue").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Sign in").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000) { provider.discoveries.get() == 1 }
    }

    private fun recreate() {
        composeRule.activityRule.scenario.recreate()
    }

    // The error screen's Retry is there only when something was reported.
    private fun assertNoError() {
        assertEquals("nothing was reported", 0, composeRule.onAllNodesWithText("Retry").fetchSemanticsNodes().size)
    }

    /**
     * The identity provider, whose discovery answers when the test says so,
     * and the browser, which records what it was handed and by which
     * activity instance's repository. A repository that has been shut down
     * refuses, as AppAuth's disposed `AuthorizationService` does.
     */
    private class FakeProvider : TestRule {
        val repositories = CopyOnWriteArrayList<Repository>()
        val launches = CopyOnWriteArrayList<Pair<Repository, AuthorizationRequest>>()
        val discoveries = AtomicInteger()
        private val discovery = CompletableDeferred<AuthorizationServiceConfiguration>()

        fun answerDiscovery() {
            discovery.complete(
                AuthorizationServiceConfiguration(
                    Uri.parse("https://auth.example.test/authorize"),
                    Uri.parse("https://auth.example.test/token"),
                ),
            )
        }

        fun failDiscovery(message: String) {
            discovery.completeExceptionally(IllegalStateException(message))
        }

        override fun apply(
            base: Statement,
            description: Description,
        ): Statement =
            object : Statement() {
                override fun evaluate() {
                    MainActivity.authRepositoryFactory = { context, tokenStore ->
                        Repository(context, tokenStore).also { repositories += it }
                    }
                    try {
                        base.evaluate()
                    } finally {
                        MainActivity.authRepositoryFactory = null
                    }
                }
            }

        inner class Repository(
            context: Context,
            tokenStore: TokenStore,
        ) : AuthRepository(context, CONFIG, tokenStore) {
            @Volatile
            var disposed = false
                private set

            override suspend fun discoverConfiguration(): AuthorizationServiceConfiguration {
                discoveries.incrementAndGet()
                return discovery.await()
            }

            override fun launchAuthorization(
                request: AuthorizationRequest,
                completedIntent: PendingIntent,
                canceledIntent: PendingIntent,
            ) {
                launches += this to request
                // Through the repository's own launch, which remembers the
                // request, with a browser that takes it.
                launchAuthorization(request) {
                    check(!disposed) { "Service has been disposed and rendered inoperable" }
                }
            }

            override fun shutdown() {
                disposed = true
                super.shutdown()
            }
        }
    }

    private companion object {
        const val DISCOVERY_FAILURE = "identity provider unreachable"

        // For a launch that should not happen to have happened.
        const val SETTLE_MILLIS = 1_000L

        val CONFIG =
            AuthConfig(
                issuerUrl = "https://auth.example.test/application/o/sovereign-notes-dev/",
                clientId = "sovereign-notes-dev",
                redirectUri = "https://sovereign-notes-dev.desync.link/auth/mobile/callback",
                endSessionUrl = "https://auth.example.test/end-session/",
                scopes = "openid profile email offline_access sovereign-notes:dev:access",
            )
    }
}
