package link.desync.sovereignnotes.api.version

import link.desync.sovereignnotes.api.HttpStatusException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import java.io.IOException

private const val HTTP_NOT_FOUND = 404
private const val HTTP_METHOD_NOT_ALLOWED = 405
private val JSON = "application/json".toMediaType()

// What negotiation says where whoever runs the app will see it.
fun interface VersionLog {
    fun warn(message: String)
}

// A connection to the server that can do one thing: negotiate. Everything
// else is done on the [VersionedTransport] it hands out, so nothing reaches
// the API before a version is agreed.
//
// The handshake runs on the first call and its result is kept for the life of
// the process, or until the server stops serving that version. A failed
// handshake is not kept: the next call asks again.
//
// Blocking: call from an IO thread.
class ApiConnection(
    private val http: OkHttpClient,
    private val baseUrl: String,
    // Adds what the app's own requests carry (request id, trace tag).
    private val decorate: (Request.Builder, ApiRoute) -> Request.Builder = { builder, _ -> builder },
    private val log: VersionLog,
) {
    @Volatile
    private var negotiated: VersionedTransport? = null

    // The transport already negotiated, if any — for a caller that must not
    // block (a socket opened from the main thread).
    fun negotiatedOrNull(): VersionedTransport? = negotiated

    // The transport every call is made on, negotiating it first if this is
    // the first call.
    //
    // Throws [IOException] when the server cannot be reached,
    // [HttpStatusException] when it answers the handshake with an error, and
    // [IncompatibleVersionException] when it serves nothing this build speaks.
    @Synchronized
    @Throws(IOException::class)
    fun transport(): VersionedTransport = negotiated ?: handshake().also { negotiated = it }

    // The server answered a call on [refused] with version-not-served:
    // handshake again and select again (§1.6). The refused call was not
    // executed, so the caller repeats it on what this returns — once.
    @Synchronized
    @Throws(IOException::class)
    fun renegotiate(refused: VersionedTransport): VersionedTransport {
        // A call that ran alongside may already have negotiated another.
        negotiated?.let { current -> if (current !== refused) return current }
        negotiated = null
        val fresh = handshake()
        negotiated = fresh
        log.warn("the server stopped serving protocol ${refused.version.wireName}; now using ${fresh.version.wireName}")
        return fresh
    }

    // The retry on a renegotiated version was refused too: the server lists
    // a version it does not serve, and nothing this build can select works.
    @Synchronized
    fun refusedAgain(refused: VersionedTransport): IncompatibleVersionException {
        if (negotiated === refused) negotiated = null
        log.warn("the server lists protocol ${refused.version.wireName} but does not serve it")
        return IncompatibleVersionException(
            ApiVersion.wireNames,
            emptyList(),
            "the server lists ${refused.version.wireName} but does not serve it",
        )
    }

    private fun handshake(): VersionedTransport {
        val route = ApiRoute.fixed(HANDSHAKE_PATH)
        val request =
            decorate(Request.Builder().url(baseUrl.trimEnd('/') + route.path), route)
                .post(encodeVersionsRequest().toRequestBody(JSON))
                .build()
        return http.newCall(request).execute().use { response -> VersionedTransport.bind(selected(response), baseUrl) }
    }

    // The version this build uses, out of the handshake's answer.
    private fun selected(response: Response): ApiVersion {
        val failure =
            when {
                // A server from before the handshake existed. It has no such
                // route: 405 where it serves the SPA (its static fallback
                // answers only GET), 404 where it does not.
                response.code == HTTP_NOT_FOUND || response.code == HTTP_METHOD_NOT_ALLOWED ->
                    noHandshake().also { log.warn(it.message.orEmpty()) }
                !response.isSuccessful ->
                    HttpStatusException(response.code, "Version handshake failed: HTTP ${response.code}", response.header("X-Request-Id"))
                else -> null
            }
        if (failure != null) throw failure
        val selected =
            try {
                selectVersion(served(response.body.string()))
            } catch (incompatible: IncompatibleVersionException) {
                log.warn(incompatible.message.orEmpty())
                throw incompatible
            }
        selected.deprecatedAt?.let { deprecatedAt ->
            log.warn(
                "protocol ${selected.version.wireName} is deprecated: the server may stop serving it after $deprecatedAt. Update the app.",
            )
        }
        return selected.version
    }

    // A 2xx that is not Sovereign Notes' JSON (a captive portal's page) fails the call
    // like any other unusable answer; it is not kept.
    private fun served(body: String): List<ServedVersion> =
        try {
            decodeVersionsResponse(body)
        } catch (malformed: JSONException) {
            throw IOException("Version handshake answer was not a version list", malformed)
        }
}
