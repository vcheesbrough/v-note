package link.desync.sovereignnotes.api.version

// One operation's address on one version: its path on the server, and the
// template its span is named by (never the concrete path — see
// [link.desync.sovereignnotes.telemetry.TraceTag]).
data class ApiRoute(
    val path: String,
    val template: String,
) {
    companion object {
        fun fixed(path: String) = ApiRoute(path, path)
    }
}

// One protocol version's routes. There is one implementation per
// [ApiVersion] and no default: a version's dialer never falls back to
// another's, or a session would report one version while its traffic
// travelled on another's routes.
interface Dialer {
    val version: ApiVersion

    fun me(): ApiRoute

    fun pages(): ApiRoute

    fun page(pageId: String): ApiRoute

    fun restorePage(pageId: String): ApiRoute

    fun bin(): ApiRoute

    fun binnedPage(pageId: String): ApiRoute

    // [sourceSeq] is the revision as the server wrote it: see [thumbnailParts].
    fun thumbnail(
        pageId: String,
        sourceSeq: String,
    ): ApiRoute

    fun telemetryConfig(): ApiRoute

    // The user's drawing settings (#260).
    val drawingSettings: ApiRoute

    fun libraryChannel(): ApiRoute

    fun pageChannel(pageId: String): ApiRoute
}

// `…/pages/{page_id}/thumbnails/{source_seq}`, under any prefix.
private val THUMBNAIL_URL = Regex("""/pages/([^/?#]+)/thumbnails/(\d+)$""")

// The page id and revision a server-given thumbnail URL names, whichever
// version's routes it was written for. The URL is kept on the device with the
// library, so one stored before the app or the server moved to another
// version is still read here — and then fetched on the negotiated version's
// own route ([Dialer.thumbnail]), never followed as it stands. Null when
// [url] is not a thumbnail's.
fun thumbnailParts(url: String): Pair<String, String>? =
    THUMBNAIL_URL.find(url)?.destructured?.let { (pageId, sourceSeq) ->
        pageId to
            sourceSeq
    }

// Protocol 10, under `/api/v10`.
internal object V10Dialer : Dialer {
    private const val ROOT = "/api/v10"

    override val version = ApiVersion.V10

    override fun me() = ApiRoute.fixed("$ROOT/me")

    override fun pages() = ApiRoute.fixed("$ROOT/pages")

    override fun page(pageId: String) = ApiRoute("$ROOT/pages/$pageId", "$ROOT/pages/{page_id}")

    override fun restorePage(pageId: String) = ApiRoute("$ROOT/pages/$pageId/restore", "$ROOT/pages/{page_id}/restore")

    override fun bin() = ApiRoute.fixed("$ROOT/bin")

    override fun binnedPage(pageId: String) = ApiRoute("$ROOT/bin/$pageId", "$ROOT/bin/{page_id}")

    override fun thumbnail(
        pageId: String,
        sourceSeq: String,
    ) = ApiRoute("$ROOT/pages/$pageId/thumbnails/$sourceSeq", "$ROOT/pages/{page_id}/thumbnails/{source_seq}")

    override fun telemetryConfig() = ApiRoute.fixed("$ROOT/telemetry/config")

    override val drawingSettings = ApiRoute.fixed("$ROOT/settings/drawing")

    // The app asks for the user's drawing-settings events (#260); a client
    // that does not ask — the web app — is never sent them.
    override fun libraryChannel() = ApiRoute("$ROOT/realtime?drawing_settings=true", "$ROOT/realtime")

    override fun pageChannel(pageId: String) = ApiRoute("$ROOT/pages/$pageId/realtime", "$ROOT/pages/{page_id}/realtime")
}

// The server's API as one negotiated version addresses it. Obtainable only by
// naming the version; a re-handshake makes a new transport and never rebinds
// an existing one.
class VersionedTransport private constructor(
    val version: ApiVersion,
    private val baseUrl: String,
    // The version's routes.
    val routes: Dialer,
) {
    // [route] as an `http(s)` URL on the server.
    fun url(route: ApiRoute): String = baseUrl + route.path

    // [route] as a `ws(s)` URL on the server.
    fun socketUrl(route: ApiRoute): String =
        when {
            baseUrl.startsWith("https://") -> baseUrl.replaceFirst("https://", "wss://")
            baseUrl.startsWith("http://") -> baseUrl.replaceFirst("http://", "ws://")
            else -> baseUrl
        } + route.path

    companion object {
        // Exhaustive, with no `else`: declaring a version without writing its
        // dialer does not compile.
        fun bind(
            version: ApiVersion,
            baseUrl: String,
        ): VersionedTransport =
            VersionedTransport(
                version,
                baseUrl.trimEnd('/'),
                when (version) {
                    ApiVersion.V10 -> V10Dialer
                },
            )
    }
}
