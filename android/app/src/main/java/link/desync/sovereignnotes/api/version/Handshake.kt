package link.desync.sovereignnotes.api.version

import org.json.JSONArray
import org.json.JSONObject

// The handshake, `POST /api/versions`: the one operation that belongs to no
// version. Its shape is frozen — the request is the versions this build
// speaks, the response the versions the server serves, most preferred first.
internal const val HANDSHAKE_PATH = "/api/versions"

// The version-not-served error: the route named a version the server does not
// serve — retired, or never served. The request was not executed.
internal const val VERSION_NOT_SERVED_STATUS = 426
private const val VERSION_NOT_SERVED_ERROR = "version_not_served"

// One version the server serves. [deprecatedAt] (RFC 3339) is when the server
// expects to stop: intent, not a guarantee, and null when nothing is planned.
data class ServedVersion(
    val name: String,
    val deprecatedAt: String?,
)

// What a handshake came to.
data class Negotiated(
    val version: ApiVersion,
    // Set when the selected version is on its way out: the app still works,
    // and says so where whoever runs it will see it.
    val deprecatedAt: String?,
)

// The app and the server have no protocol version in common. Names both
// lists, each most preferred first. Not retryable into working: only a newer
// app (or an older server) fixes it.
class IncompatibleVersionException(
    val client: List<String>,
    val server: List<String>,
    // What the server did, when "serves [server]" would not say it: it lists
    // a version and then refuses it.
    serverDid: String = "the server serves ${server.listed()}",
) : IllegalStateException(
        // Shown as it is where a failed call is shown, so it says what to do.
        "This app and the server have no protocol version in common — update the app. " +
            "The app speaks ${client.listed()}; $serverDid.",
    )

private fun List<String>.listed(): String = if (isEmpty()) "none" else joinToString(", ")

internal fun encodeVersionsRequest(versions: List<String> = ApiVersion.wireNames): String =
    JSONObject().put("versions", JSONArray(versions)).toString()

internal fun decodeVersionsResponse(body: String): List<ServedVersion> {
    val versions = JSONObject(body).getJSONArray("versions")
    return (0 until versions.length()).map { index ->
        val served = versions.getJSONObject(index)
        ServedVersion(
            name = served.getString("version"),
            deprecatedAt = if (served.isNull("deprecated_at")) null else served.getString("deprecated_at"),
        )
    }
}

// Selects from the server's list (§1.4 of the contract): its most preferred
// version this build speaks, passing over one that carries a deprecation date
// when another that does not is spoken too. A version that is not in the list
// is never selected.
internal fun selectVersion(served: List<ServedVersion>): Negotiated {
    val common = served.mapNotNull { version -> ApiVersion.named(version.name)?.let { Negotiated(it, version.deprecatedAt) } }
    return common.firstOrNull { it.deprecatedAt == null }
        ?: common.firstOrNull()
        ?: throw IncompatibleVersionException(ApiVersion.wireNames, served.map { it.name })
}

// A server with no handshake predates versions: it serves exactly the one
// unversioned protocol, which is not one this build speaks.
internal fun noHandshake(): IncompatibleVersionException = IncompatibleVersionException(ApiVersion.wireNames, emptyList())

// Whether an answer is the version-not-served error. Status and body both:
// the status alone could be something in between answering. A null [body] is
// an upgrade's, which cannot be read — there the status has to do.
internal fun isVersionNotServed(
    status: Int,
    body: String?,
): Boolean {
    if (status != VERSION_NOT_SERVED_STATUS) return false
    if (body == null) return true
    return runCatching { JSONObject(body).optString("error") == VERSION_NOT_SERVED_ERROR }.getOrDefault(false)
}
