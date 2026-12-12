package link.desync.sovereignnotes.auth

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import link.desync.sovereignnotes.net.HttpClients
import link.desync.sovereignnotes.telemetry.AppLog
import link.desync.sovereignnotes.telemetry.Telemetry
import net.openid.appauth.AppAuthConfiguration
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.GrantTypeValues
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume

open class AuthRepository(
    private val context: Context,
    private val config: AuthConfig,
    private val tokenStore: TokenStore,
    private val serviceConfigurationOverride: AuthorizationServiceConfiguration? = null,
    private val pendingAuthorization: PendingAuthorization = PendingAuthorization(context),
) {
    // Both through [HttpClients] (#464), so the instrumentation runner's
    // network guard covers the token endpoint and AppAuth's discovery fetch.
    // In the app there is no guard: a default `AuthorizationService` and a
    // plain client, as before.
    private val appAuthConnections = HttpClients.appAuthConnectionBuilder()
    private val authService =
        appAuthConnections?.let { connections ->
            AuthorizationService(context, AppAuthConfiguration.Builder().setConnectionBuilder(connections).build())
        } ?: AuthorizationService(context)
    private val http = HttpClients.build()

    // The identity provider's host, which a network may fail to reach while
    // the backend answers (#159): named in the sync diagnostics.
    val providerHost: String get() =
        link.desync.sovereignnotes.api
            .hostOf(config.issuerUrl)

    // Open so an instrumented test can stand in for the identity provider,
    // which it cannot reach.
    open suspend fun discoverConfiguration(): AuthorizationServiceConfiguration =
        serviceConfigurationOverride
            ?: fetchConfiguration()

    // Cancellable (#679): a caller that has gone away stops waiting at once.
    // AppAuth's fetch carries on in the background, and its answer, when it
    // comes, is dropped.
    private suspend fun fetchConfiguration(): AuthorizationServiceConfiguration =
        suspendCancellableCoroutine { continuation ->
            val callback =
                AuthorizationServiceConfiguration.RetrieveConfigurationCallback { configuration, error ->
                    when {
                        configuration != null -> continuation.resume(configuration)
                        else ->
                            continuation.resumeWith(
                                Result.failure(
                                    error
                                        ?: IllegalStateException("OIDC discovery failed for ${config.issuerUrl}"),
                                ),
                            )
                    }
                }
            val issuer = Uri.parse(config.issuerUrl)
            val connections = appAuthConnections
            if (connections != null) {
                AuthorizationServiceConfiguration.fetchFromIssuer(issuer, callback, connections)
            } else {
                AuthorizationServiceConfiguration.fetchFromIssuer(issuer, callback)
            }
        }

    // Hands [request], from [startAuthorization], to the browser. Only the
    // repository of an activity that is still alive may: its
    // `AuthorizationService` is disposed with it (#679).
    open fun launchAuthorization(
        request: AuthorizationRequest,
        completedIntent: PendingIntent,
        canceledIntent: PendingIntent,
    ) {
        launchAuthorization(request) { authService.performAuthorizationRequest(it, completedIntent, canceledIntent) }
    }

    // [launch] hands the request to the browser. The request is remembered
    // until it is answered (#678): its `state` is what a redirect has to
    // carry, and its provider, from this app's own discovery, is where the
    // code goes. Remembered here and not at discovery (#679): a request no
    // instance launches, because the user signed out or the activity
    // finished while discovery was out, is never remembered.
    //
    // If [launch] throws, no browser took the request and no sign-in is out:
    // a request left remembered would be one that forged cancellations and
    // errors are believed about.
    internal fun launchAuthorization(
        request: AuthorizationRequest,
        launch: (AuthorizationRequest) -> Unit,
    ) {
        pendingAuthorization.start(request)
        try {
            launch(request)
        } catch (
            @Suppress("TooGenericExceptionCaught") failed: Exception,
        ) {
            pendingAuthorization.clear()
            throw failed
        }
    }

    // The request a sign-in sends to the browser, built on this app's own
    // discovery. Needs nothing of the activity (#679), so it can outlive the
    // instance that asked for it, and remembers nothing:
    // [launchAuthorization] does both of those.
    internal suspend fun startAuthorization(): AuthorizationRequest {
        val serviceConfig = discoverConfiguration()
        val request =
            AuthorizationRequest
                .Builder(
                    serviceConfig,
                    config.clientId,
                    ResponseTypeValues.CODE,
                    Uri.parse(config.redirectUri),
                ).setScopes(config.scopes.split(' ').filter { it.isNotBlank() })
                .build()
        return request
    }

    // The browser was closed on the sign-in. False when no sign-in was out:
    // the cancellation is not about anything this app started.
    fun cancelLogin(): Boolean = pendingAuthorization.clear()

    // What a completed-sign-in intent is (#678). The activity it reaches is
    // exported, so anything on the device can send one: it is a sign-in only
    // if it carries the `state` of the request [launchAuthorization]
    // remembered. Nothing else in it is believed. The request it claims to
    // answer is ignored, and the code is exchanged with the remembered
    // request's verifier at the remembered request's token endpoint.
    //
    // An answer, a code or the provider's error, spends the request, so the
    // same intent delivered again is refused. One that cannot be read is
    // reported as a failed sign-in and spends nothing. Makes no network
    // request.
    fun receiveRedirect(data: Intent?): SignInRedirect {
        if (pendingAuthorization.current() == null) return SignInRedirect.Refused
        val intent = data ?: return SignInRedirect.Refused
        val response: AuthorizationResponse?
        val error: AuthorizationException?
        try {
            response = AuthorizationResponse.fromIntent(intent)
            error = AuthorizationException.fromIntent(intent)
        } catch (
            // Extras that are not what AppAuth wrote: bad JSON, or a parcel
            // this app cannot read. It answers nothing, so the request stands.
            @Suppress("TooGenericExceptionCaught") malformed: Exception,
        ) {
            // Its text is the sender's: only what kind of failure it was is logged.
            AppLog.w(TAG, "malformed sign-in redirect: ${malformed.javaClass.simpleName}")
            return SignInRedirect.Failed(IllegalStateException("Malformed authorization response"))
        }
        return when {
            // The provider's refusal, or AppAuth's own. It carries no state
            // to check; all it can do is end the sign-in that was out. Its
            // text is the sender's as much as a malformed intent's is: the
            // user is shown, and the log is given, only this app's words
            // and the error's numeric kind.
            error != null -> {
                pendingAuthorization.clear()
                AppLog.w(TAG, "sign-in redirect carried an error: type=${error.type} code=${error.code}")
                SignInRedirect.Failed(IllegalStateException("The sign-in was not completed"))
            }
            response == null -> SignInRedirect.Failed(IllegalStateException("Missing authorization response"))
            else -> accept(response)
        }
    }

    private fun accept(response: AuthorizationResponse): SignInRedirect {
        val request = pendingAuthorization.answeredBy(response.state) ?: return SignInRedirect.Refused
        val code =
            response.authorizationCode
                ?: return SignInRedirect.Failed(IllegalStateException("Missing authorization code"))
        return SignInRedirect.Accepted(
            TokenRequest
                .Builder(request.configuration, request.clientId)
                .setGrantType(GrantTypeValues.AUTHORIZATION_CODE)
                .setRedirectUri(request.redirectUri)
                .setCodeVerifier(request.codeVerifier)
                .setAuthorizationCode(code)
                .setNonce(request.nonce)
                .build(),
        )
    }

    // Completes a sign-in: the tokens the provider gave for the authorization
    // code. They are handed back and **not stored** (#671). Whose they are is
    // not known until `/me` answers, and everything that syncs reads the
    // store: a token stored here would be used at once for the data of
    // whichever identity the device holds. The caller stores them once it has
    // decided what the sign-in does to this install.
    suspend fun redeem(redirect: SignInRedirect.Accepted): Result<TokenStore.Tokens> =
        performTokenRequest(redirect.exchange, "auth.sign_in")

    // True when a usable access token is now stored. Refreshes only when the
    // token has expired (or is about to) or [force] says the server refused
    // it — lazily, when a sync request needs one, never ahead of time (#159).
    open suspend fun refreshAccessTokenIfNeeded(force: Boolean = false): Boolean {
        if (tokenStore.refreshToken() == null) {
            lastRefreshOutcome = RefreshOutcome.Refused
            return false
        }
        val expiry = tokenStore.accessTokenExpiryEpochSeconds()
        val now = System.currentTimeMillis() / 1000
        if (!force && expiry != null && expiry > now + 60) {
            return true
        }
        return refresh() == RefreshOutcome.Refreshed
    }

    suspend fun refreshAccessToken(refreshToken: String = tokenStore.refreshToken().orEmpty()): Boolean =
        refresh(refreshToken) == RefreshOutcome.Refreshed

    // What the last refresh came to, for a caller that got `false` from
    // [refreshAccessTokenIfNeeded] and must tell a refused session from an
    // unreachable provider. A subclass that fakes the Boolean leaves it
    // [RefreshOutcome.Refused], which is what `false` meant before #159.
    @Volatile
    var lastRefreshOutcome: RefreshOutcome = RefreshOutcome.Refused
        private set

    // One refresh, and what came of it (#159). Network failures never end the
    // session: the backend and the identity provider are separate hosts, and
    // a network that reaches neither, or a provider restarting behind a 502,
    // or a captive portal answering HTML, is not a refused session. Only an
    // OAuth `invalid_grant` from the provider clears the tokens.
    suspend fun refresh(refreshToken: String = tokenStore.refreshToken().orEmpty()): RefreshOutcome =
        refreshOnce(refreshToken).also { lastRefreshOutcome = it }

    private suspend fun refreshOnce(refreshToken: String): RefreshOutcome {
        if (refreshToken.isBlank()) {
            return RefreshOutcome.Refused
        }
        // Discovery fails by throwing when the provider cannot be reached at
        // all (#150): that is the provider being unavailable, nothing more.
        val serviceConfig =
            try {
                discoverConfiguration()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") unreachable: Exception,
            ) {
                AppLog.w(TAG, "token refresh skipped: identity provider unreachable", unreachable)
                return RefreshOutcome.Unavailable
            }
        val request =
            TokenRequest
                .Builder(serviceConfig, config.clientId)
                .setGrantType("refresh_token")
                .setRefreshToken(refreshToken)
                .build()
        var result = refreshTokens(request, refreshToken)
        // A response lost on the way back (a dropped connection, a timeout)
        // may still have been acted on. Retry once with the same refresh
        // token: the provider only replaces it in its last week (#159's
        // `refresh_token_threshold`), so the old one almost always still works.
        if (result.exceptionOrNull() is IOException) {
            AppLog.i(TAG, "token refresh response lost; retrying once with the same refresh token")
            result = refreshTokens(request, refreshToken)
        }
        return result.fold(
            onSuccess = { RefreshOutcome.Refreshed },
            onFailure = { failure ->
                if (failure is TokenRefusedException) {
                    AppLog.w(TAG, "refresh token refused; the session has ended")
                    // Only the session that was refused ends: one stored
                    // since is not this refresh's to clear (#671), and is
                    // not refused.
                    if (tokenStore.settleRefresh(refreshToken, tokens = null)) RefreshOutcome.Refused else RefreshOutcome.Unavailable
                } else {
                    RefreshOutcome.Unavailable
                }
            },
        )
    }

    // One refresh round trip with [refreshToken], stored when it succeeds —
    // unless other tokens were stored while it was out (#671): they are a
    // newer sign-in's, and this answer is the previous session's.
    private suspend fun refreshTokens(
        request: TokenRequest,
        refreshToken: String,
    ): Result<Unit> =
        performTokenRequest(request, "auth.token_refresh").mapCatching { tokens ->
            if (!tokenStore.settleRefresh(refreshToken, tokens)) {
                AppLog.i(TAG, "token refresh dropped: other tokens were stored while it was out")
                throw TokenEndpointException("Token refresh superseded by a newer sign-in")
            }
        }

    // One token-endpoint round trip, as a span named [spanName] (#406),
    // returning the tokens it was given without storing them. The request
    // itself carries no `traceparent`: it goes to the identity provider,
    // which is not ours to put in our traces.
    private suspend fun performTokenRequest(
        tokenRequest: TokenRequest,
        spanName: String,
    ): Result<TokenStore.Tokens> =
        withContext(Dispatchers.IO) {
            val span = Telemetry.span(spanName)
            runCatching {
                val bodyBuilder = FormBody.Builder()
                bodyBuilder.add("client_id", config.clientId)
                for ((key, value) in tokenRequest.requestParameters) {
                    bodyBuilder.add(key, value)
                }
                val request =
                    Request
                        .Builder()
                        .url(tokenRequest.configuration.tokenEndpoint.toString())
                        .header("Accept", "application/json")
                        .post(bodyBuilder.build())
                        .build()
                http.newCall(request).execute().use { response ->
                    val body = response.body.string()
                    // A captive portal answers with HTML, often with 200:
                    // anything that is not the provider's JSON is no answer.
                    val json = runCatching { JSONObject(body) }.getOrNull()
                    if (!response.isSuccessful) {
                        val error = json?.optString("error").orEmpty()
                        val description =
                            json?.optString("error_description")?.ifBlank { null }
                                ?: error.ifBlank { "HTTP ${response.code}" }
                        if (error == INVALID_GRANT) throw TokenRefusedException(description)
                        throw TokenEndpointException("Token request failed: $description")
                    }
                    if (json == null || json.optString("access_token").isBlank()) {
                        throw TokenEndpointException("Token request failed: HTTP ${response.code} without a token")
                    }
                    tokensIn(json)
                }
            }.onSuccess {
                span.end()
            }.onFailure { error ->
                span.fail(error.javaClass.simpleName)
                // The message is the provider's `error_description`, or ours —
                // never a token: those are only ever in the request and response
                // bodies, which are not logged.
                AppLog.w(TAG, "$spanName failed", error, context = span.context)
            }
        }

    fun createEndSessionIntent(): Intent? =
        runCatching {
            Intent(Intent.ACTION_VIEW, Uri.parse(config.endSessionUrl))
        }.getOrNull()

    fun signOutLocal() {
        tokenStore.clear()
    }

    // Open so an instrumented test can see which repositories are disposed.
    open fun shutdown() {
        authService.dispose()
    }

    // The caller has checked that there is an access token.
    private fun tokensIn(tokenResponse: JSONObject): TokenStore.Tokens =
        TokenStore.Tokens(
            accessToken = tokenResponse.getString("access_token"),
            refreshToken = tokenResponse.optString("refresh_token").ifBlank { null },
            accessTokenExpiryEpochSeconds =
                if (tokenResponse.has("expires_in")) {
                    System.currentTimeMillis() / 1000 + tokenResponse.getLong("expires_in")
                } else {
                    null
                },
        )

    private companion object {
        const val TAG = "SovereignNotesAuth"
        const val INVALID_GRANT = "invalid_grant"
    }
}

// What a completed-sign-in intent turned out to be (#678).
sealed interface SignInRedirect {
    // It answers no sign-in this app has out: forged, stale, or delivered
    // again. Nothing is to change because of it.
    data object Refused : SignInRedirect

    // The sign-in that was out did not complete.
    class Failed(
        val error: Throwable,
    ) : SignInRedirect

    // It answers the sign-in that was out. [exchange] is built from the
    // request this app remembered, never from the intent.
    class Accepted internal constructor(
        internal val exchange: TokenRequest,
    ) : SignInRedirect
}

// What a refresh came to (#159). Only [Refused] means "sign in again".
enum class RefreshOutcome {
    Refreshed,

    // The provider answered `invalid_grant`, or there is no refresh token.
    Refused,

    // The provider could not be reached or gave no usable answer. The
    // session stands; try again later.
    Unavailable,
}

// The provider refused the grant: the one failure that ends a session.
class TokenRefusedException(
    message: String,
) : IllegalStateException(message)

// The provider was reached but gave no usable answer (5xx, HTML, no token).
class TokenEndpointException(
    message: String,
) : IllegalStateException(message)
