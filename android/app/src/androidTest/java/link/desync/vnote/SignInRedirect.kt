package link.desync.vnote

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
    val provider =
        AuthorizationServiceConfiguration(
            Uri.parse("https://auth.example.test/authorize"),
            Uri.parse(tokenEndpoint),
        )
    val request =
        AuthorizationRequest
            .Builder(provider, "v-note-dev", ResponseTypeValues.CODE, Uri.parse("https://v-notes-dev.desync.link/auth/mobile/callback"))
            .build()
    val completed =
        AuthorizationResponse
            .Builder(request)
            .setState(request.state)
            .setAuthorizationCode("auth-code")
            .build()
            .toIntent()
            .setAction(MainActivity.AUTH_COMPLETED_ACTION)
    val launchedWith = intent
    InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(this, completed)
    // The activity keeps the redirect as its intent, and the test rule only
    // follows an activity that still has the intent it was launched with:
    // without this it never sees the activity close.
    intent = launchedWith
}
