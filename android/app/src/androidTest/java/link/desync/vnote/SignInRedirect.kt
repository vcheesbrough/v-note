package link.desync.vnote

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.vnote.auth.PendingAuthorization
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import org.junit.Assert.assertNotEquals

/**
 * A browser sign-in completes (#671): hands the activity the redirect AppAuth
 * would, carrying a code for it to exchange at [tokenEndpoint]. No browser
 * and no identity provider — the instrumentation's network guard forbids
 * both — but everything from the redirect on runs as shipped. Call on the UI
 * thread.
 */
internal fun MainActivity.completeSignIn(tokenEndpoint: String) {
    InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(this, signInRedirect(tokenEndpoint))
}

/**
 * The redirect itself, addressed to the activity: what AppAuth's pending
 * intent delivers, to a running activity or as the intent that starts one.
 *
 * The app exchanges a code only for a sign-in it started, at the provider it
 * started it with (#678), so this starts one first: it leaves the request
 * where the app's own sign-in leaves it ([PendingAuthorization]), with a
 * provider whose token endpoint is [tokenEndpoint]. The intent only answers
 * it. [forgedSignInRedirect] is the same intent without that.
 */
internal fun signInRedirect(tokenEndpoint: String): Intent {
    val request = authorizationRequest(tokenEndpoint)
    pendingAuthorization().start(request)
    return redirectAnswering(request)
}

/**
 * What another app on the device can send (#678): a well-formed completed
 * sign-in, naming [tokenEndpoint] as its provider, that answers no request
 * the app started.
 */
internal fun forgedSignInRedirect(tokenEndpoint: String): Intent = redirectAnswering(authorizationRequest(tokenEndpoint))

/**
 * The user backs out of the browser (#188): with a sign-in started first, as
 * [signInRedirect] does, AppAuth's canceled intent, addressed to the activity.
 */
internal fun signInCancellation(tokenEndpoint: String): Intent {
    pendingAuthorization().start(authorizationRequest(tokenEndpoint))
    return Intent(InstrumentationRegistry.getInstrumentation().targetContext, MainActivity::class.java)
        .setAction(MainActivity.AUTH_CANCELED_ACTION)
}

/**
 * Fails when the activity still holds a sign-in intent (#188): one it has
 * handled is spent, and a recreated instance is handed what it holds.
 */
internal fun ActivityScenario<MainActivity>.assertHoldsNoSignInIntent() {
    var action: String? = null
    onActivity { action = it.intent?.action }
    assertNotEquals("the activity no longer holds the redirect", MainActivity.AUTH_COMPLETED_ACTION, action)
    assertNotEquals("the activity no longer holds the cancellation", MainActivity.AUTH_CANCELED_ACTION, action)
}

/** A completed-sign-in intent whose extras are not what AppAuth writes. */
internal fun malformedSignInRedirect(): Intent =
    Intent(InstrumentationRegistry.getInstrumentation().targetContext, MainActivity::class.java)
        .setAction(MainActivity.AUTH_COMPLETED_ACTION)
        .putExtra(AuthorizationResponse.EXTRA_RESPONSE, "{ not an authorization response")

/** The sign-in request the app has out with the browser, as the app stores it. */
internal fun pendingAuthorization() = PendingAuthorization(InstrumentationRegistry.getInstrumentation().targetContext)

internal fun authorizationRequest(tokenEndpoint: String): AuthorizationRequest {
    val provider =
        AuthorizationServiceConfiguration(
            Uri.parse("https://auth.example.test/authorize"),
            Uri.parse(tokenEndpoint),
        )
    return AuthorizationRequest
        .Builder(provider, "v-note-dev", ResponseTypeValues.CODE, Uri.parse("https://v-notes-dev.desync.link/auth/mobile/callback"))
        .build()
}

/** AppAuth's completed intent for [request], addressed to the activity. */
internal fun redirectAnswering(
    request: AuthorizationRequest,
    code: String = "auth-code",
): Intent =
    AuthorizationResponse
        .Builder(request)
        .setState(request.state)
        .setAuthorizationCode(code)
        .build()
        .toIntent()
        .setClass(InstrumentationRegistry.getInstrumentation().targetContext, MainActivity::class.java)
        .setAction(MainActivity.AUTH_COMPLETED_ACTION)
