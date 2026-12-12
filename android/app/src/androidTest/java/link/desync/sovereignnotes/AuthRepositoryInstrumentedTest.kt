package link.desync.sovereignnotes

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.RefreshOutcome
import link.desync.sovereignnotes.auth.SignInRedirect
import link.desync.sovereignnotes.auth.TokenStore
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import net.openid.appauth.AuthorizationServiceConfiguration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class AuthRepositoryInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var authRepository: AuthRepository
    private lateinit var serviceConfiguration: AuthorizationServiceConfiguration

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        serviceConfiguration =
            AuthorizationServiceConfiguration(
                Uri.parse("https://auth.example.test/authorize"),
                Uri.parse(server.url("/token").toString()),
            )

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        tokenStore = TokenStore(context)
        tokenStore.clear()
        authRepository =
            AuthRepository(
                context = context,
                config =
                    AuthConfig(
                        issuerUrl = "https://auth.example.test/application/o/sovereign-notes-dev/",
                        clientId = "sovereign-notes-dev",
                        redirectUri = "https://sovereign-notes-dev.desync.link/auth/mobile/callback",
                        endSessionUrl = "https://auth.example.test/end-session/",
                        scopes = "openid profile email offline_access sovereign-notes:dev:access",
                    ),
                tokenStore = tokenStore,
                serviceConfigurationOverride = serviceConfiguration,
            )
    }

    @After
    fun tearDown() {
        authRepository.shutdown()
        tokenStore.clear()
        pendingAuthorization().clear()
        server.close()
    }

    @Test
    fun authorizationCallbackExchangesCodeEvenWhenIdTokenFailsAppAuthValidation() {
        server.enqueue(
            jsonResponse(
                """
                {
                  "access_token": "access-token",
                  "refresh_token": "refresh-token",
                  "expires_in": 3600,
                  "token_type": "Bearer",
                  "id_token": "not.a.jwt"
                }
                """.trimIndent(),
            ),
        )

        val result =
            runBlocking {
                signIn("auth-code")
            }

        val tokens = result.getOrThrow()
        assertEquals("access-token", tokens.accessToken)
        assertEquals("refresh-token", tokens.refreshToken)

        val request = server.takeRequest()
        assertEquals("/token", request.target)
        val body = request.body?.utf8().orEmpty()
        assertTrue(body.contains("client_id=sovereign-notes-dev"))
        assertTrue(body.contains("grant_type=authorization_code"))
        assertTrue(body.contains("code=auth-code"))
        assertTrue(body.contains("redirect_uri=https%3A%2F%2Fsovereign-notes-dev.desync.link%2Fauth%2Fmobile%2Fcallback"))
        // PKCE: the unified client is public (#274), so the verifier — not a
        // secret — is what binds this code to this app.
        assertTrue(body.contains("code_verifier="))
        assertTrue("a public client must never send a secret", !body.contains("client_secret"))
    }

    // #671: whose a sign-in's tokens are is not known until `/me` answers, and
    // everything that syncs reads the store. The store is left exactly as it
    // was — here, holding another sign-in's tokens.
    @Test
    fun aSignInIsHandedBackAndNotStored() {
        tokenStore.saveTokens("held-access", "held-refresh", 123L)
        server.enqueue(jsonResponse("""{"access_token": "signed-in-access", "expires_in": 3600}"""))

        val tokens =
            runBlocking {
                signIn("auth-code")
            }.getOrThrow()

        assertEquals("signed-in-access", tokens.accessToken)
        assertNull("never the stored identity's refresh token", tokens.refreshToken)
        assertEquals("held-access", tokenStore.accessToken())
        assertEquals("held-refresh", tokenStore.refreshToken())
        assertEquals(123L, tokenStore.accessTokenExpiryEpochSeconds())
    }

    @Test
    fun aRefreshWithoutANewRefreshTokenKeepsTheStoredOne() {
        tokenStore.saveTokens("stale-access", "kept-refresh", 1L)
        server.enqueue(jsonResponse("""{"access_token": "fresh-access", "expires_in": 3600}"""))

        assertTrue(runBlocking { authRepository.refreshAccessTokenIfNeeded(force = true) })

        assertEquals("fresh-access", tokenStore.accessToken())
        assertEquals("kept-refresh", tokenStore.refreshToken())
    }

    // #671: a refresh is a round trip, and someone else may sign in while
    // it is out. Its answer is the previous session's: it must not replace
    // the tokens stored since.
    @Test
    fun aRefreshAnsweredAfterAnotherSignInWasStoredIsDropped() {
        tokenStore.saveTokens("stale-access", "previous-refresh", 1L)
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .body("""{"access_token": "previous-fresh-access", "expires_in": 3600}""")
                .addHeader("Content-Type", "application/json")
                .headersDelay(REFRESH_DELAY_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build(),
        )

        val outcome = refreshWhileAnotherSignInIsStored()

        assertEquals("not refreshed, and not refused either", RefreshOutcome.Unavailable, outcome)
        assertEquals("next-access", tokenStore.accessToken())
        assertEquals("next-refresh", tokenStore.refreshToken())
    }

    // The same, refused: the previous session's `invalid_grant` does not
    // sign the new identity out.
    @Test
    fun aRefusalAnsweredAfterAnotherSignInWasStoredClearsNothing() {
        tokenStore.saveTokens("stale-access", "previous-refresh", 1L)
        server.enqueue(
            MockResponse
                .Builder()
                .code(400)
                .body("""{"error":"invalid_grant"}""")
                .addHeader("Content-Type", "application/json")
                .headersDelay(REFRESH_DELAY_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build(),
        )

        val outcome = refreshWhileAnotherSignInIsStored()

        assertEquals(RefreshOutcome.Unavailable, outcome)
        assertEquals("next-access", tokenStore.accessToken())
        assertEquals("next-refresh", tokenStore.refreshToken())
    }

    // Starts a refresh, stores another sign-in's tokens once the provider
    // has the request, and returns what the refresh came to.
    private fun refreshWhileAnotherSignInIsStored(): RefreshOutcome {
        val refreshing =
            java.util.concurrent.Executors
                .newSingleThreadExecutor()
        try {
            val outcome = refreshing.submit<RefreshOutcome> { runBlocking { authRepository.refresh() } }
            assertTrue(
                "the refresh went out with the previous session's token",
                server
                    .takeRequest()
                    .body
                    ?.utf8()
                    .orEmpty()
                    .contains("refresh_token=previous-refresh"),
            )
            tokenStore.save(TokenStore.Tokens("next-access", "next-refresh", System.currentTimeMillis() / 1000 + 3600))
            return outcome.get(30, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            refreshing.shutdownNow()
        }
    }

    @Test
    fun refreshTokenUsesDirectTokenExchangeAndStoresRotatedRefreshToken() {
        tokenStore.saveTokens(
            accessToken = "stale-access",
            refreshToken = "old-refresh",
            accessTokenExpiryEpochSeconds = 1L,
        )
        server.enqueue(
            jsonResponse(
                """
                {
                  "access_token": "fresh-access",
                  "refresh_token": "new-refresh",
                  "expires_in": 3600,
                  "token_type": "Bearer",
                  "id_token": "not.a.jwt"
                }
                """.trimIndent(),
            ),
        )

        val refreshed = runBlocking { authRepository.refreshAccessTokenIfNeeded(force = true) }

        assertTrue(refreshed)
        assertEquals("fresh-access", tokenStore.accessToken())
        assertEquals("new-refresh", tokenStore.refreshToken())

        val body =
            server
                .takeRequest()
                .body
                ?.utf8()
                .orEmpty()
        assertTrue(body.contains("client_id=sovereign-notes-dev"))
        assertTrue(body.contains("grant_type=refresh_token"))
        assertTrue(body.contains("refresh_token=old-refresh"))
    }

    /** The provider answered and refused the refresh token: the session is over. */
    @Test
    fun aRefusedRefreshSignsOut() {
        tokenStore.saveTokens(accessToken = "stale-access", refreshToken = "revoked", accessTokenExpiryEpochSeconds = 1L)
        server.enqueue(
            MockResponse
                .Builder()
                .code(400)
                .body("""{"error":"invalid_grant"}""")
                .addHeader("Content-Type", "application/json")
                .build(),
        )

        val refreshed = runBlocking { authRepository.refreshAccessTokenIfNeeded() }

        assertEquals(false, refreshed)
        assertNull("refused: tokens cleared", tokenStore.refreshToken())
    }

    /**
     * #159: only an OAuth `invalid_grant` ends the session. Everything else a
     * token endpoint can answer while the network or the provider is in
     * trouble — Traefik's 502/503 while Authentik restarts, a captive portal's
     * HTML (with an error status or a 200) — keeps the tokens, and the
     * refresh reports the provider unavailable rather than refused.
     */
    @Test
    fun noAnswerButInvalidGrantEndsTheSession() {
        val answers =
            mapOf(
                "502" to
                    MockResponse
                        .Builder()
                        .code(502)
                        .body("Bad Gateway")
                        .build(),
                "503" to
                    MockResponse
                        .Builder()
                        .code(503)
                        .body("Service Unavailable")
                        .build(),
                "captive portal, error status" to html(511),
                "captive portal, 200" to html(200),
                "another OAuth error" to
                    MockResponse
                        .Builder()
                        .code(400)
                        .body("""{"error":"temporarily_unavailable"}""")
                        .addHeader("Content-Type", "application/json")
                        .build(),
            )
        for ((what, answer) in answers) {
            tokenStore.saveTokens(accessToken = "stale-access", refreshToken = "kept", accessTokenExpiryEpochSeconds = 1L)
            server.enqueue(answer)

            val outcome = runBlocking { authRepository.refresh() }

            assertEquals("$what: the provider is unavailable, not refusing", RefreshOutcome.Unavailable, outcome)
            assertEquals("$what: refresh token kept", "kept", tokenStore.refreshToken())
            assertEquals("$what: access token kept", "stale-access", tokenStore.accessToken())
        }
    }

    /**
     * #159: a refresh response lost on the way back (the connection drops
     * after the provider took the request) is retried once with the same
     * refresh token, which the provider only replaces in its last week.
     */
    @Test
    fun aLostRefreshResponseIsRetriedOnceWithTheSameToken() {
        tokenStore.saveTokens(accessToken = "stale-access", refreshToken = "same-refresh", accessTokenExpiryEpochSeconds = 1L)
        server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build())
        server.enqueue(
            jsonResponse(
                """{"access_token":"fresh-access","token_type":"Bearer","expires_in":3600}""",
            ),
        )

        val outcome = runBlocking { authRepository.refresh() }

        assertEquals(RefreshOutcome.Refreshed, outcome)
        assertEquals("fresh-access", tokenStore.accessToken())
        assertEquals("the refresh token is kept when not replaced", "same-refresh", tokenStore.refreshToken())
        val first =
            server
                .takeRequest()
                .body
                ?.utf8()
                .orEmpty()
        val second =
            server
                .takeRequest()
                .body
                ?.utf8()
                .orEmpty()
        assertTrue("first try", first.contains("refresh_token=same-refresh"))
        assertTrue("retried with the same token", second.contains("refresh_token=same-refresh"))
    }

    /** The refused outcome is the one that clears the tokens. */
    @Test
    fun invalidGrantIsTheRefusedOutcome() {
        tokenStore.saveTokens(accessToken = "stale-access", refreshToken = "revoked", accessTokenExpiryEpochSeconds = 1L)
        server.enqueue(
            MockResponse
                .Builder()
                .code(400)
                .body("""{"error":"invalid_grant","error_description":"Token is not valid"}""")
                .addHeader("Content-Type", "application/json")
                .build(),
        )

        assertEquals(RefreshOutcome.Refused, runBlocking { authRepository.refresh() })
        assertNull(tokenStore.accessToken())
    }

    /**
     * #150: offline (airplane mode) the token endpoint cannot be reached. That
     * is not a refusal — the session must survive until the network is back.
     */
    @Test
    fun anUnreachableTokenEndpointKeepsTheSession() {
        tokenStore.saveTokens(accessToken = "stale-access", refreshToken = "kept", accessTokenExpiryEpochSeconds = 1L)
        val offline =
            repository(
                serviceConfigurationOverride =
                    AuthorizationServiceConfiguration(
                        Uri.parse("https://auth.example.test/authorize"),
                        Uri.parse("${TestNetwork.SERVER_BASE_URL}/token"),
                    ),
            )
        try {
            val refreshed = runBlocking { offline.refreshAccessTokenIfNeeded() }

            assertEquals(false, refreshed)
            assertEquals("kept", tokenStore.refreshToken())
            assertEquals("stale-access", tokenStore.accessToken())
        } finally {
            offline.shutdown()
        }
    }

    /**
     * #150: OIDC discovery fails by throwing when the provider is unreachable.
     * The refresh must report failure and keep the session, not throw: its
     * caller at startup is a bare coroutine, where a throw crashed the app.
     */
    @Test
    fun anUnreachableDiscoveryKeepsTheSessionWithoutThrowing() {
        tokenStore.saveTokens(accessToken = "stale-access", refreshToken = "kept", accessTokenExpiryEpochSeconds = 1L)
        // https, as on a device: AppAuth refuses an http issuer outright, before
        // any network, which is not what an offline device sees.
        val offline = repository(issuerUrl = "https://127.0.0.1:9/application/o/sovereign-notes-dev/")
        try {
            val refreshed = runBlocking { offline.refreshAccessTokenIfNeeded() }

            assertEquals(false, refreshed)
            assertEquals("kept", tokenStore.refreshToken())
        } finally {
            offline.shutdown()
        }
    }

    /**
     * #679: discovery stops waiting the moment its coroutine is cancelled. An
     * activity recreated while it is out must not resume when the provider
     * answers and reach for an `AuthorizationService` it has disposed.
     */
    @Test
    fun aCancelledDiscoveryStopsWaitingAtOnce() {
        val release = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            val reached = CountDownLatch(1)
            // Takes the connection and answers nothing until released:
            // discovery is out until then.
            val provider =
                thread(name = "silent-provider") {
                    runCatching {
                        silent.accept().use {
                            reached.countDown()
                            release.await(PROVIDER_SILENT_MILLIS, TimeUnit.MILLISECONDS)
                        }
                    }
                }
            val repository = repository(issuerUrl = "https://127.0.0.1:${silent.localPort}/application/o/sovereign-notes-dev/")
            try {
                runBlocking {
                    val discovery = async(Dispatchers.Default) { repository.discoverConfiguration() }
                    assertTrue("discovery reached the provider", reached.await(10, TimeUnit.SECONDS))

                    val cancelledAt = SystemClock.elapsedRealtime()
                    discovery.cancelAndJoin()
                    val waited = SystemClock.elapsedRealtime() - cancelledAt

                    assertTrue("stopped waiting at once, not after $waited ms", waited < CANCELLED_WITHIN_MILLIS)
                    assertTrue(discovery.isCancelled)
                }
            } finally {
                release.countDown()
                repository.shutdown()
                // Unblocks an accept() still waiting, if discovery never connected.
                silent.close()
                provider.join()
            }
        }
    }

    private fun repository(
        issuerUrl: String = "https://auth.example.test/application/o/sovereign-notes-dev/",
        serviceConfigurationOverride: AuthorizationServiceConfiguration? = null,
    ): AuthRepository =
        AuthRepository(
            context = InstrumentationRegistry.getInstrumentation().targetContext,
            config =
                AuthConfig(
                    issuerUrl = issuerUrl,
                    clientId = "sovereign-notes-dev",
                    redirectUri = "https://sovereign-notes-dev.desync.link/auth/mobile/callback",
                    endSessionUrl = "https://auth.example.test/end-session/",
                    scopes = "openid profile email offline_access sovereign-notes:dev:access",
                ),
            tokenStore = tokenStore,
            serviceConfigurationOverride = serviceConfigurationOverride,
        )

    // A sign-in from the request the app sends to the browser to the
    // tokens its code is exchanged for: everything but the browser.
    private suspend fun signIn(code: String): Result<TokenStore.Tokens> {
        val request = authRepository.startAuthorization().also { authRepository.launchAuthorization(it) {} }
        val redirect = authRepository.receiveRedirect(redirectAnswering(request, code))
        return authRepository.redeem(redirect as SignInRedirect.Accepted)
    }

    private fun html(code: Int): MockResponse =
        MockResponse
            .Builder()
            .code(code)
            .body("<html><body>Sign in to the hotel Wi-Fi</body></html>")
            .addHeader("Content-Type", "text/html")
            .build()

    private fun jsonResponse(body: String): MockResponse =
        MockResponse
            .Builder()
            .code(200)
            .body(body)
            .addHeader("Content-Type", "application/json")
            .build()

    private companion object {
        // Long enough for the test to store other tokens while the refresh
        // is out.
        const val REFRESH_DELAY_MILLIS = 1_500L

        // Longer than a cancelled discovery may wait, and shorter than
        // AppAuth's own timeouts, so a discovery that waits for the
        // provider is seen waiting.
        const val PROVIDER_SILENT_MILLIS = 8_000L
        const val CANCELLED_WITHIN_MILLIS = 2_000L
    }
}
