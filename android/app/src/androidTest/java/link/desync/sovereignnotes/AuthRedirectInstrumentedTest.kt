package link.desync.sovereignnotes

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.SignInRedirect
import link.desync.sovereignnotes.auth.TokenStore
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress

/**
 * #678: a completed-sign-in intent reaches an exported activity, so anything
 * on the device can send one. It is a sign-in only when it answers the
 * request the app itself sent to the browser, and what it says about that
 * request — above all where the code is to be exchanged — is not believed.
 *
 * The request is started as the app starts it: [AuthRepository.startAuthorization],
 * then [AuthRepository.launchAuthorization] with a browser that takes it and
 * does nothing.
 */
@RunWith(AndroidJUnit4::class)
class AuthRedirectInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private lateinit var authRepository: AuthRepository
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        tokenStore = TokenStore(context)
        tokenStore.clear()
        pendingAuthorization().clear()
        authRepository = repository()
    }

    @After
    fun tearDown() {
        authRepository.shutdown()
        tokenStore.clear()
        pendingAuthorization().clear()
        server.close()
    }

    @Test
    fun aRedirectWithNoSignInOutIsRefused() {
        val redirect = authRepository.receiveRedirect(forgedSignInRedirect(server.url("/token").toString()))

        assertEquals(SignInRedirect.Refused, redirect)
        assertEquals("nothing was asked of any token endpoint", 0, server.requestCount)
    }

    // Another request's answer does not answer this one, and does not end
    // it either: the browser's own redirect is still accepted afterwards.
    @Test
    fun aRedirectWithAnotherStateIsRefusedAndTheSignInStillStands() {
        val started = startAuthorization()

        val forged = authRepository.receiveRedirect(forgedSignInRedirect(server.url("/token").toString()))

        assertEquals(SignInRedirect.Refused, forged)
        assertTrue(authRepository.receiveRedirect(redirectAnswering(started)) is SignInRedirect.Accepted)
        assertEquals(0, server.requestCount)
    }

    // The intent carries a whole authorization request of its own. Even
    // with the right state, nothing of it is used: the code goes to the
    // provider the app discovered, with the verifier the app made.
    @Test
    fun theCodeIsExchangedAtTheAppsOwnTokenEndpointNotTheIntents() {
        server.enqueue(jsonResponse("""{"access_token": "access-token", "expires_in": 3600}"""))
        val started = startAuthorization()
        val theirs = authorizationRequest(server.url("/attacker/token").toString())
        val intent =
            AuthorizationResponse
                .Builder(theirs)
                .setState(started.state)
                .setAuthorizationCode("auth-code")
                .build()
                .toIntent()

        val redirect = authRepository.receiveRedirect(intent)
        val tokens = runBlocking { authRepository.redeem(redirect as SignInRedirect.Accepted) }.getOrThrow()

        assertEquals("access-token", tokens.accessToken)
        assertEquals("one request, to one endpoint", 1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("/token", request.target)
        val body = Uri.parse("?" + request.body?.utf8().orEmpty())
        assertEquals("auth-code", body.getQueryParameter("code"))
        assertEquals(started.codeVerifier, body.getQueryParameter("code_verifier"))
        assertEquals("https://sovereign-notes-dev.desync.link/auth/mobile/callback", body.getQueryParameter("redirect_uri"))
    }

    // A request is answered once (#188's replay): the same intent again
    // answers nothing.
    @Test
    fun aRedirectDeliveredAgainIsRefused() {
        val intent = redirectAnswering(startAuthorization())

        assertTrue(authRepository.receiveRedirect(intent) is SignInRedirect.Accepted)

        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(intent))
    }

    // Starting again forgets the request before: its answer is stale.
    @Test
    fun onlyTheNewestSignInIsAnswered() {
        val first = startAuthorization()
        val second = startAuthorization()

        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(redirectAnswering(first)))
        assertTrue(authRepository.receiveRedirect(redirectAnswering(second)) is SignInRedirect.Accepted)
    }

    // The process died while the browser was up: the redirect starts a new
    // one, whose repository still knows the request.
    @Test
    fun theSignInOutIsRememberedByALaterRepository() {
        val started = startAuthorization()
        authRepository.shutdown()
        authRepository = repository()

        assertTrue(authRepository.receiveRedirect(redirectAnswering(started)) is SignInRedirect.Accepted)
    }

    @Test
    fun aMalformedRedirectIsAFailedSignInAndNotACrash() {
        val started = startAuthorization()

        val redirect = authRepository.receiveRedirect(malformedSignInRedirect())

        assertTrue(redirect is SignInRedirect.Failed)
        // It answered nothing: the browser's redirect is still the sign-in.
        assertTrue(authRepository.receiveRedirect(redirectAnswering(started)) is SignInRedirect.Accepted)
    }

    @Test
    fun aMalformedRedirectWithNoSignInOutIsRefused() {
        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(malformedSignInRedirect()))
        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(Intent(MainActivity.AUTH_COMPLETED_ACTION)))
        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(null))
    }

    // The provider refused, or the user did, at the provider: the sign-in
    // that was out has failed, and is over. The error's text is whatever
    // the intent's sender wrote, so none of it reaches the screen or the log.
    @Test
    fun aProvidersErrorFailsTheSignInThatWasOutInTheAppsOwnWords() {
        val started = startAuthorization()
        val theirs =
            AuthorizationException.fromOAuthTemplate(
                AuthorizationException.AuthorizationRequestErrors.ACCESS_DENIED,
                "access_denied",
                "Your account is locked. Call 555-0100.",
                null,
            )

        val redirect = authRepository.receiveRedirect(theirs.toIntent())

        val shown = (redirect as SignInRedirect.Failed).error
        assertEquals("The sign-in was not completed", shown.message)
        assertTrue("not the sender's exception", shown !is AuthorizationException)
        assertNull(shown.cause)
        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(redirectAnswering(started)))
    }

    // The browser never opened: no sign-in is out, so nothing that arrives
    // afterwards is about one.
    @Test
    fun aSignInWhoseBrowserNeverOpenedIsNotRemembered() {
        var sent: AuthorizationRequest? = null
        val failure =
            runCatching {
                authRepository.launchAuthorization(discovered()) { request ->
                    sent = request
                    throw ActivityNotFoundException("no browser")
                }
            }.exceptionOrNull()

        assertTrue("the caller is still told", failure is ActivityNotFoundException)
        assertNull(pendingAuthorization().current())
        assertEquals(false, authRepository.cancelLogin())
        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(redirectAnswering(checkNotNull(sent))))
    }

    @Test
    fun aSignInWhoseBrowserOpenedIsRemembered() {
        var sent: AuthorizationRequest? = null

        authRepository.launchAuthorization(discovered()) { request -> sent = request }

        assertEquals(sent?.state, pendingAuthorization().current()?.state)
    }

    @Test
    fun aProvidersErrorWithNoSignInOutIsRefused() {
        val denied = AuthorizationException.AuthorizationRequestErrors.ACCESS_DENIED

        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(denied.toIntent()))
    }

    @Test
    fun aRedirectWithoutACodeFailsTheSignIn() {
        val started = startAuthorization()
        val intent =
            AuthorizationResponse
                .Builder(started)
                .setState(started.state)
                .build()
                .toIntent()

        assertTrue(authRepository.receiveRedirect(intent) is SignInRedirect.Failed)
    }

    // A cancellation ends the sign-in that was out, once; with none out it
    // is about nothing.
    @Test
    fun cancellingEndsTheSignInThatWasOut() {
        assertEquals("no sign-in is out", false, authRepository.cancelLogin())
        val started = startAuthorization()

        assertEquals(true, authRepository.cancelLogin())

        assertEquals(false, authRepository.cancelLogin())
        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(redirectAnswering(started)))
    }

    // A request no browser has been handed is not out (#679): one built for
    // a sign-in nobody went on to launch answers nothing.
    @Test
    fun aRequestIsNotRememberedUntilItIsLaunched() {
        val built = discovered()

        assertNull(pendingAuthorization().current())
        assertEquals(SignInRedirect.Refused, authRepository.receiveRedirect(redirectAnswering(built)))
    }

    // What the app sends to the browser is what it remembers.
    @Test
    fun startingASignInRemembersItsRequest() {
        assertNull(pendingAuthorization().current())

        val started = startAuthorization()

        val remembered = pendingAuthorization().current()
        assertNotNull(remembered)
        assertEquals(started.state, remembered?.state)
        assertEquals(started.codeVerifier, remembered?.codeVerifier)
        assertEquals(server.url("/token").toString(), remembered?.configuration?.tokenEndpoint.toString())
        assertEquals("sovereign-notes-dev", remembered?.clientId)
    }

    // A sign-in out with the browser, as the app starts one.
    private fun startAuthorization(): AuthorizationRequest = discovered().also { request -> authRepository.launchAuthorization(request) {} }

    // The request discovery builds, not yet handed to any browser.
    private fun discovered(): AuthorizationRequest = runBlocking { authRepository.startAuthorization() }

    private fun repository(): AuthRepository =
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
            serviceConfigurationOverride =
                AuthorizationServiceConfiguration(
                    Uri.parse("https://auth.example.test/authorize"),
                    Uri.parse(server.url("/token").toString()),
                ),
        )

    private fun jsonResponse(body: String): MockResponse =
        MockResponse
            .Builder()
            .code(200)
            .body(body)
            .addHeader("Content-Type", "application/json")
            .build()
}
