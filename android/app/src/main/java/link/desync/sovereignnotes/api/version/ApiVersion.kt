package link.desync.sovereignnotes.api.version

// Protocol version negotiation (#404, agent-shared `api-versioning`): the app
// is installed separately from the server and is expected to lag it, so the
// server serves several protocol versions and the app asks which.
//
// - [ApiVersion] is every version this build can speak.
// - [ApiConnection] can do one thing: the handshake, which selects one.
// - A [VersionedTransport] is bound to that one, and is the only way to an
//   API URL — a request cannot travel on a version that was not negotiated.
// - Each version has a dialer ([V10Dialer]) holding its routes.

// Every protocol version this build speaks, **most preferred first**:
// declaration order is preference order, and a new version is declared above
// the ones it supersedes.
enum class ApiVersion(
    // As the handshake lists it and routes are prefixed with it.
    val wireName: String,
) {
    V10("v10"),
    ;

    companion object {
        fun named(wireName: String): ApiVersion? = entries.firstOrNull { it.wireName == wireName }

        // What this build sends in the handshake.
        val wireNames: List<String> get() = entries.map { it.wireName }
    }
}
