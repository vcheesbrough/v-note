package link.desync.vnote

import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues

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
 */
internal fun signInRedirect(tokenEndpoint: String): Intent {
    val provider =
        AuthorizationServiceConfiguration(
            Uri.parse("https://auth.example.test/authorize"),
            Uri.parse(tokenEndpoint),
        )
    val request =
        AuthorizationRequest
            .Builder(provider, "v-note-dev", ResponseTypeValues.CODE, Uri.parse("https://v-notes-dev.desync.link/auth/mobile/callback"))
            .build()
    return AuthorizationResponse
        .Builder(request)
        .setState(request.state)
        .setAuthorizationCode("auth-code")
        .build()
        .toIntent()
        .setClass(InstrumentationRegistry.getInstrumentation().targetContext, MainActivity::class.java)
        .setAction(MainActivity.AUTH_COMPLETED_ACTION)
}
