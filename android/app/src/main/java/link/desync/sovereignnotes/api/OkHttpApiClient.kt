package link.desync.sovereignnotes.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import link.desync.sovereignnotes.api.codec.decodeDrawingSettings
import link.desync.sovereignnotes.api.codec.decodeLibraryEvent
import link.desync.sovereignnotes.api.codec.decodeMe
import link.desync.sovereignnotes.api.codec.decodePage
import link.desync.sovereignnotes.api.codec.decodePageEvent
import link.desync.sovereignnotes.api.codec.decodePageIds
import link.desync.sovereignnotes.api.codec.decodePageList
import link.desync.sovereignnotes.api.codec.encodeCreatePage
import link.desync.sovereignnotes.api.codec.encodeDrawingSettingsUpdate
import link.desync.sovereignnotes.api.codec.encodeEmptyBin
import link.desync.sovereignnotes.api.version.ApiConnection
import link.desync.sovereignnotes.api.version.ApiRoute
import link.desync.sovereignnotes.api.version.IncompatibleVersionException
import link.desync.sovereignnotes.api.version.NegotiatedWebSocket
import link.desync.sovereignnotes.api.version.VERSION_NOT_SERVED_STATUS
import link.desync.sovereignnotes.api.version.VersionedTransport
import link.desync.sovereignnotes.api.version.isVersionNotServed
import link.desync.sovereignnotes.api.version.thumbnailParts
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.RefreshOutcome
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.DrawingSettingsUpdate
import link.desync.sovereignnotes.model.MeProfile
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.net.HttpClients
import link.desync.sovereignnotes.sync.ErrorClass
import link.desync.sovereignnotes.telemetry.AppLog
import link.desync.sovereignnotes.telemetry.TRACEPARENT_HEADER
import link.desync.sovereignnotes.telemetry.TracingInterceptor
import link.desync.sovereignnotes.telemetry.parseTraceparent
import link.desync.sovereignnotes.telemetry.traced
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

private const val REQUEST_ID_HEADER = "X-Request-Id"
private const val CORRELATION_ID_HEADER = "X-Correlation-Id"
private const val LOG_TAG = "SovereignNotesApi"
private const val NORMAL_CLOSURE = 1000
private const val HTTP_UNAUTHORIZED = 401

// Enough of a refused answer to read the version-not-served error's body.
private const val ERROR_BODY_PEEK_BYTES = 1024L

// The API's HTTP client. It follows no redirect (#651): Sovereign Notes' API never
// redirects, so a 3xx is always something in between — a captive portal, a
// proxy — and is a failed request like any other status, not an invitation to
// send the request, and its bearer token, to that something's host.
internal fun apiHttpClient(): OkHttpClient =
    HttpClients.build {
        followRedirects(false)
        followSslRedirects(false)
        addInterceptor(TracingInterceptor())
    }

// [ApiClient] over OkHttp: bearer-authenticated REST with one refresh-and-retry
// on 401, and the two realtime WebSockets. Wire formats live in `api.codec`.
// Every request — upgrades included — is traced by [TracingInterceptor] (#406).
//
// Every operation but `/health` travels on the routes of one negotiated
// protocol version (#404, `api.version`): the first call handshakes, and a
// call the server answers with version-not-served handshakes again and is
// repeated once on the newly selected version.
class OkHttpApiClient(
    override val baseUrl: String,
    private val tokenStore: TokenStore,
    private val authRepository: AuthRepository,
) : ApiClient {
    private val http = apiHttpClient()
    private val healthCheck =
        HealthCheck(
            http = http,
            baseUrl = baseUrl,
            decorate = { it.header(REQUEST_ID_HEADER, requestId()).traced("/health") },
            onFailure = { reason, response ->
                AppLog.d(
                    LOG_TAG,
                    "GET /health attempt failed: $reason request_id=${response?.requestId().orEmpty()}",
                    context = parseTraceparent(response?.request?.header(TRACEPARENT_HEADER)),
                )
            },
        )
    private val connection =
        ApiConnection(
            http = http,
            baseUrl = baseUrl,
            decorate = { builder, route -> builder.header(REQUEST_ID_HEADER, requestId()).traced(route.template) },
            log = { message -> AppLog.w(LOG_TAG, message) },
        )
    override val signInHost: String get() = authRepository.providerHost
    private val jsonMediaType = "application/json".toMediaType()

    // On the shared, traced client, so each probe is an `http.client` span the
    // server's `/health` span joins. Retrying is the caller's
    // ([link.desync.sovereignnotes.library.ServerHealthProbe]); only its final verdict
    // is worth a warning, so a single failed attempt logs at debug.
    override suspend fun checkHealth(): Result<Unit> = withContext(Dispatchers.IO) { healthCheck.check() }

    override suspend fun fetchMe(accessToken: String?): Result<MeProfile> =
        reachingServer {
            // A given token is one attempt: it is not stored, so there is
            // nothing to refresh it with.
            authorizedTextCall(Call("GET /me", "GET /me failed"), accessToken) { transport, token ->
                authorizedRequest(transport, transport.routes.me(), token).get().build()
            }.mapCatching { body -> decodeMe(JSONObject(body)) }
        }

    override suspend fun listPages(): Result<List<PageSummary>> =
        reachingServer {
            authorizedTextCall { transport, token ->
                authorizedRequest(transport, transport.routes.pages(), token)
                    .get()
                    .build()
            }.mapCatching { body -> decodePageList(JSONObject(body)) }
        }

    override suspend fun createPage(
        title: String?,
        paper: Paper,
        id: String?,
    ): Result<PageSummary> =
        reachingServer {
            authorizedTextCall { transport, token ->
                val body = encodeCreatePage(title, paper, id).toRequestBody(jsonMediaType)
                authorizedRequest(transport, transport.routes.pages(), token)
                    .post(body)
                    .build()
            }.mapCatching { body -> decodePage(JSONObject(body).getJSONObject("page")) }
        }

    override suspend fun deletePage(pageId: String): Result<Unit> =
        reachingServer {
            authorizedTextCall { transport, token ->
                authorizedRequest(transport, transport.routes.page(pageId), token)
                    .delete()
                    .build()
            }.map { }
        }

    override suspend fun listBin(): Result<List<PageSummary>> =
        reachingServer {
            authorizedTextCall { transport, token ->
                authorizedRequest(transport, transport.routes.bin(), token).get().build()
            }.mapCatching { body -> decodePageList(JSONObject(body)) }
        }

    override suspend fun restorePage(pageId: String): Result<PageSummary> =
        reachingServer {
            authorizedTextCall { transport, token ->
                authorizedRequest(transport, transport.routes.restorePage(pageId), token)
                    .post(ByteArray(0).toRequestBody(null))
                    .build()
            }.mapCatching { body -> decodePage(JSONObject(body).getJSONObject("page")) }
        }

    override suspend fun deletePagePermanently(pageId: String): Result<Unit> =
        reachingServer {
            authorizedTextCall { transport, token ->
                authorizedRequest(transport, transport.routes.binnedPage(pageId), token).delete().build()
            }.map { }
        }

    override suspend fun emptyBin(pageIds: List<String>): Result<List<String>> =
        reachingServer {
            authorizedTextCall { transport, token ->
                val body = encodeEmptyBin(pageIds).toRequestBody(jsonMediaType)
                authorizedRequest(transport, transport.routes.bin(), token).delete(body).build()
            }.mapCatching { body -> decodePageIds(JSONObject(body)) }
        }

    // Always the server: what is fetched is kept by
    // [link.desync.sovereignnotes.library.PageThumbnails], on disk (#659).
    //
    // [url] is the server's, but it is the negotiated version's dialer that
    // addresses the request: the URL is kept with the library, and may have
    // been written for routes this session did not negotiate (#404).
    override suspend fun fetchThumbnail(url: String): Result<ByteArray> =
        reachingServer {
            // The status reaches the log (and through it OTLP) here: the tile
            // that asked only draws the placeholder (#656).
            val (pageId, sourceSeq) =
                thumbnailParts(url) ?: return@reachingServer Result.failure(IllegalArgumentException("Not a thumbnail URL"))
            authorizedCall(Call("thumbnail request", "Thumbnail request failed"), read = { it.body.bytes() }) { transport, token ->
                authorizedRequest(transport, transport.routes.thumbnail(pageId, sourceSeq), token).get().build()
            }
        }

    override suspend fun fetchDrawingSettings(): Result<DrawingSettings> =
        reachingServer {
            authorizedTextCall { transport, token ->
                authorizedRequest(transport, transport.routes.drawingSettings, token).get().build()
            }.mapCatching { body -> decodeDrawingSettings(JSONObject(body)) }
        }

    override suspend fun updateDrawingSettings(update: DrawingSettingsUpdate): Result<DrawingSettings> =
        reachingServer {
            authorizedTextCall { transport, token ->
                val body = encodeDrawingSettingsUpdate(update).toString().toRequestBody(jsonMediaType)
                authorizedRequest(transport, transport.routes.drawingSettings, token).patch(body).build()
            }.mapCatching { body -> decodeDrawingSettings(JSONObject(body)) }
        }

    override fun openLibrarySocket(listener: LibraryEventListener): WebSocket? {
        val token = tokenStore.accessToken() ?: return null
        return negotiatedSocket(
            { transport -> transport.routes.libraryChannel() },
            token,
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    listener.onOpen()
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    runCatching { decodeLibraryEvent(JSONObject(text)) }
                        .onSuccess(listener::onEvent)
                        .onFailure { listener.onError(it.message ?: "Invalid realtime event") }
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    logWebSocketFailure("library realtime", response, t)
                    listener.onConnectionFailure(connectionFailure(webSocket, t, response, "Realtime connection failed"))
                }

                // Same handshake reply as the page channel: unanswered, a
                // server-initiated close never reaches `onClosed`, so the
                // library would sit on a dead socket with no banner and no
                // reconnect — live page, thumbnail and re-sort events silently
                // stop arriving.
                override fun onClosing(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    webSocket.close(NORMAL_CLOSURE, null)
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    listener.onClosed()
                }
            },
        )
    }

    override fun openPageSocket(
        pageId: String,
        listener: PageEventListener,
    ): PageSocket? {
        val token = tokenStore.accessToken() ?: return null
        val webSocket =
            negotiatedSocket(
                { transport -> transport.routes.pageChannel(pageId) },
                token,
                object : WebSocketListener() {
                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        runCatching { decodePageEvent(JSONObject(text)) }
                            .onSuccess { event -> event?.let(listener::onEvent) }
                            .onFailure { listener.onError(it.message ?: "Invalid page event") }
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        logWebSocketFailure("page realtime", response, t)
                        val failure = connectionFailure(webSocket, t, response, "Page connection failed")
                        // Every refused upgrade is the same connection
                        // failure (#651), whatever its status: the answer may
                        // be a proxy's, not Sovereign Notes'. A 401 is named only so
                        // the token is refreshed before the reconnect.
                        if (response?.code == HTTP_UNAUTHORIZED) {
                            listener.onUnauthorized(failure.message)
                        } else {
                            listener.onConnectionFailure(failure)
                        }
                    }

                    // A close the *server* initiates arrives here, and OkHttp
                    // reports `onClosed` only once the handshake is answered.
                    // Without this reply the channel would go quiet with no
                    // disconnect ever surfaced — and since a replay is painted
                    // only when it ends, the page would stay blank.
                    //
                    // Answering is all this needs to do: `onClosed` follows and
                    // notifies the listener, so there is one notification path
                    // rather than two that happen to be idempotent.
                    override fun onClosing(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        // Always 1000: `close` rejects most codes a peer may
                        // legitimately send back (1001, 1011, …).
                        webSocket.close(NORMAL_CLOSURE, null)
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        listener.onClosed()
                    }
                },
            )
        return PageSocket(webSocket)
    }

    // A socket on the negotiated version's route. When no version has been
    // negotiated yet the handshake runs first, off the caller's thread: both
    // channels are opened from the main thread.
    private fun negotiatedSocket(
        route: (VersionedTransport) -> ApiRoute,
        token: String,
        listener: WebSocketListener,
    ): WebSocket =
        NegotiatedWebSocket(
            connection = connection,
            executor = http.dispatcher.executorService,
            request = { transport ->
                val channel = route(transport)
                authorizedRequest(transport.socketUrl(channel), channel, token).build()
            },
            open = http::newWebSocket,
            listener = listener,
            unopened = Request.Builder().url(baseUrl).build(),
        ).start()

    // Total, as the interface promises: OIDC discovery fails by throwing when
    // the identity provider is unreachable, and the caller is a bare coroutine
    // on the screen's scope, where an escaped exception crashes the app and
    // loses the ink it holds. A refresh that cannot run is a refresh that
    // failed. Cancellation still propagates.
    override suspend fun refreshSession(): Boolean =
        withContext(Dispatchers.IO) {
            try {
                authRepository.refreshAccessTokenIfNeeded(force = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Exception,
            ) {
                AppLog.w(LOG_TAG, "token refresh failed", failure)
                false
            }
        }

    // A refresh that did not succeed says why: refused, or the provider out
    // of reach (#159). Read from the repository, which records every attempt.
    override val lastRefreshOutcome: RefreshOutcome get() = authRepository.lastRefreshOutcome

    override fun shutdown() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        http.cache?.close()
    }

    // Run one REST call on IO, returning a request that never reached the
    // server — airplane mode, no route, DNS, refused, timed out — as a failed
    // [Result] like an HTTP error, never as a throw. Every caller is a bare
    // coroutine on the UI (session check, library refetch, create, delete,
    // thumbnails), where an escaped `IOException` crashes the app (#150).
    private suspend fun <T> reachingServer(call: suspend () -> Result<T>): Result<T> =
        withContext(Dispatchers.IO) {
            try {
                call()
            } catch (authUnavailable: AuthUnavailableException) {
                Result.failure(authUnavailable)
            } catch (incompatible: IncompatibleVersionException) {
                // No protocol version in common (#404): a failed call like
                // any other, named for what it is in the diagnostics.
                Result.failure(incompatible)
            } catch (handshakeRefused: HttpStatusException) {
                Result.failure(handshakeRefused)
            } catch (unreachable: IOException) {
                AppLog.d(LOG_TAG, "request did not reach the server: ${unreachable.javaClass.simpleName}")
                Result.failure(ServerUnreachableException(unreachable))
            }
        }

    // What a call is named by when it fails: in the log, and to the user.
    private class Call(
        val context: String,
        val failurePrefix: String,
    )

    // One call whose answer is text — every one but a thumbnail.
    private suspend fun authorizedTextCall(
        what: Call = API_CALL,
        token: String? = null,
        build: (VersionedTransport, String) -> Request,
    ): Result<String> = authorizedCall(what, token, { it.body.string() }, build)

    // One authorized call on the negotiated version's routes: [build] is
    // handed the transport, so the URL can only be one of that version's.
    //
    // Two answers are acted on rather than returned, once each. A 401 refreshes
    // the token and repeats the call — unless [token] was given, which is one
    // attempt: a token that is not stored has nothing to be refreshed with.
    // The version-not-served error handshakes again and repeats the call on
    // the newly selected version (#404); the refused call was not executed,
    // so repeating it is safe.
    private suspend fun <T> authorizedCall(
        what: Call,
        token: String? = null,
        read: (Response) -> T,
        build: (VersionedTransport, String) -> Request,
    ): Result<T> {
        var accessToken = token ?: tokenStore.accessToken() ?: return noToken()
        var mayRefresh = token == null
        var transport = connection.transport()
        var mayRenegotiate = true
        while (true) {
            http.newCall(build(transport, accessToken)).execute().use { response ->
                when {
                    response.code == HTTP_UNAUTHORIZED && mayRefresh -> {
                        accessToken = refreshedToken() ?: return noToken()
                        mayRefresh = false
                    }
                    refusesVersion(response) && !mayRenegotiate -> return Result.failure(connection.refusedAgain(transport))
                    refusesVersion(response) -> {
                        transport = connection.renegotiate(transport)
                        mayRenegotiate = false
                    }
                    !response.isSuccessful -> {
                        logHttpFailure(what.context, response)
                        return Result.failure(httpFailure(what.failurePrefix, response))
                    }
                    // A 2xx that is not Sovereign Notes' JSON (a captive portal's page)
                    // is a failed call where it is decoded, not an exception
                    // on the caller's coroutine (#651).
                    else -> return Result.success(read(response))
                }
            }
        }
    }

    // The version-not-served error (#404): this version's routes are gone.
    // The status is looked at first, so no other response's body is read here.
    private fun refusesVersion(response: Response): Boolean =
        response.code == VERSION_NOT_SERVED_STATUS &&
            isVersionNotServed(response.code, response.peekBody(ERROR_BODY_PEEK_BYTES).string())

    // The token to repeat a refused call with, or null when a sign-in is the
    // only way to get one.
    private suspend fun refreshedToken(): String? = if (refreshAfterUnauthorized()) tokenStore.accessToken() else null

    // No token is stored, or the provider refused to refresh it: the one case
    // only a sign-in fixes (#651).
    private fun <T> noToken(): Result<T> = Result.failure(SessionExpiredException())

    // The server refused the token: refresh it. True when a fresh one is
    // stored; false when the provider refused the refresh, which leaves no
    // token. A provider out of reach fails the call as unreachable (#159). A
    // 401 that is still a 401 with the fresh token is not handled here at
    // all: it is an HTTP failure like any other status, retried (#651).
    private suspend fun refreshAfterUnauthorized(): Boolean {
        if (authRepository.refreshAccessTokenIfNeeded(force = true)) return true
        if (authRepository.lastRefreshOutcome == RefreshOutcome.Unavailable) {
            throw AuthUnavailableException(authRepository.providerHost)
        }
        return false
    }

    private fun httpFailure(
        prefix: String,
        response: Response,
    ): HttpStatusException = HttpStatusException(response.code, requestFailureMessage(prefix, response), response.requestId())

    // Where and why a socket failed, for the sync diagnostics (#159).
    private fun connectionFailure(
        webSocket: WebSocket,
        failure: Throwable,
        response: Response?,
        fallback: String,
    ): ConnectionFailure =
        ConnectionFailure(
            message = socketFailureMessage(failure, response, fallback),
            host = hostOf(baseUrl),
            errorClass =
                when {
                    response != null -> ErrorClass.http(response.code)
                    // The handshake a socket's first dial ran (#404).
                    failure is IncompatibleVersionException -> ErrorClass.INCOMPATIBLE_VERSION
                    failure is HttpStatusException -> ErrorClass.http(failure.code)
                    failure is java.net.SocketTimeoutException -> ErrorClass.TIMEOUT
                    else -> ErrorClass.OFFLINE
                },
            correlationId = response?.requestId() ?: webSocket.request().header(REQUEST_ID_HEADER),
        )

    // [route] is the URL template the request's span is named by — see
    // [link.desync.sovereignnotes.telemetry.TraceTag]. Its parent is the current screen,
    // captured now rather than when the call runs.
    private fun authorizedRequest(
        transport: VersionedTransport,
        route: ApiRoute,
        token: String,
    ): Request.Builder = authorizedRequest(transport.url(route), route, token)

    private fun authorizedRequest(
        url: String,
        route: ApiRoute,
        token: String,
    ): Request.Builder =
        Request
            .Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header(REQUEST_ID_HEADER, requestId())
            .traced(route.template)

    // Why a socket failed, in the same words as a REST call that could not
    // reach the server (#150): with no HTTP response there was no server to
    // answer — airplane mode, no route, refused — and the banner says so.
    private fun socketFailureMessage(
        failure: Throwable,
        response: Response?,
        fallback: String,
    ): String =
        if (response == null && failure is IOException) {
            ServerUnreachableException(failure).message.orEmpty()
        } else {
            requestFailureMessage(failure.message ?: fallback, response)
        }

    private fun requestFailureMessage(
        prefix: String,
        response: Response?,
    ): String {
        val status = response?.code?.let { ": HTTP $it" }.orEmpty()
        val requestId = response?.requestId()?.let { " request_id=$it" }.orEmpty()
        return "$prefix$status$requestId"
    }

    private fun logHttpFailure(
        context: String,
        response: Response,
    ) {
        // `response.request` is the request as sent, so it carries the
        // `traceparent` the interceptor added: the log line lands on that span.
        AppLog.w(
            LOG_TAG,
            "$context failed: HTTP ${response.code} request_id=${response.requestId().orEmpty()}",
            context = parseTraceparent(response.request.header(TRACEPARENT_HEADER)),
        )
    }

    private fun logWebSocketFailure(
        context: String,
        response: Response?,
        throwable: Throwable,
    ) {
        AppLog.w(
            LOG_TAG,
            "$context failed request_id=${response?.requestId().orEmpty()}",
            throwable,
            context = parseTraceparent(response?.request?.header(TRACEPARENT_HEADER)),
        )
    }

    private fun Response.requestId(): String? =
        header(REQUEST_ID_HEADER)
            ?: header(CORRELATION_ID_HEADER)

    private fun requestId(): String = "android_${UUID.randomUUID()}"

    private companion object {
        val API_CALL = Call("API request", "API request failed")
    }
}
