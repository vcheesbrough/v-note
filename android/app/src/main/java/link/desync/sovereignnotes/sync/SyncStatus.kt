package link.desync.sovereignnotes.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import link.desync.sovereignnotes.api.AuthUnavailableException
import link.desync.sovereignnotes.api.HttpStatusException
import link.desync.sovereignnotes.api.SessionExpiredException
import link.desync.sovereignnotes.api.version.IncompatibleVersionException
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.store.OpKind

// Why the last attempt to reach a host failed (#159): which host, what
// failed, and the request's correlation id for support. Never content.
data class ConnectionProblem(
    val host: String,
    val errorClass: String,
    val correlationId: String?,
    val atMillis: Long,
)

// What the top-bar icon shows. Quiet means online. Offline and sign-in needed
// wear the same icon (#651); they differ only in what the details offer.
enum class SyncIndicator(
    // The icon's test tag suffix.
    val tag: String,
) {
    Synced("synced"),
    Offline("offline"),
    SignInNeeded("sign-in"),
}

// A page the server says was permanently deleted (410, or `page_deleted` on
// its channel) while this device still owes it edits (#651). They stay owed
// and are retried like everything else; the details also offer to keep them
// as a new page, since on that page they can never land.
data class GonePage(
    val pageId: String,
    val strokeCount: Int,
)

// The app's one sync status (#159), shown on every screen: whether the last
// attempt to sync failed and how, whether there is a token to sync with, and
// how many edits are waiting. Fed by the library channel, every page session
// and the sync engine; read by the status icon. Compose state, written on
// the main thread only.
class SyncStatus(
    private val store: LocalStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // What the last REST call, page channel or push reported failing, until
    // any of them next reaches the server.
    private var reportedProblem by mutableStateOf<ConnectionProblem?>(null)

    // Why the library channel is down (#688): its own source, set and
    // cleared by that channel alone. A page opening or a push landing says
    // nothing about whether the library is live, so while it stays down
    // their success cannot show Synced.
    var libraryChannelProblem by mutableStateOf<ConnectionProblem?>(null)
        private set

    // The failure the status shows: the newer of the two, so the details
    // name what failed last; once the other clears, what still stands.
    val problem: ConnectionProblem?
        get() {
            val reported = reportedProblem
            val channel = libraryChannelProblem
            return when {
                reported == null -> channel
                channel == null || reported.atMillis >= channel.atMillis -> reported
                else -> channel
            }
        }

    // There is no token to sync with (#651): the identity provider refused
    // the refresh (`invalid_grant`), or the user signed out. Editing carries
    // on; sync waits for a sign-in. Nothing else sets it.
    var signInNeeded by mutableStateOf(false)
        private set

    var pendingCount by mutableStateOf(0)
        private set

    // The pages with an edit made here the server has not acknowledged
    // (#659): their thumbnails are behind their ink, since only the server
    // renders one, and their tiles say so.
    var pendingPages by mutableStateOf<Set<String>>(emptySet())
        private set

    var gonePages by mutableStateOf<List<GonePage>>(emptyList())
        private set

    var lastSyncAt by mutableStateOf<Long?>(null)
        private set

    // Pages last answered with 410; [gonePages] is those that still owe edits.
    private val goneIds = linkedSetOf<String>()

    // Shown only when the last attempt failed or there is no token — never
    // just because edits are pending (#651): while online they are on their
    // way, and an icon per stroke is noise. A permanently deleted page keeps
    // it up, so the offer to keep its edits stays within reach.
    val indicator: SyncIndicator
        get() =
            when {
                signInNeeded -> SyncIndicator.SignInNeeded
                problem != null || gonePages.isNotEmpty() -> SyncIndicator.Offline
                else -> SyncIndicator.Synced
            }

    // Re-reads the counts after the store changed.
    fun refresh() {
        pendingCount = store.outbox.read.unsyncedCount()
        val pending =
            store.outbox.read
                .pagesWithWork()
                .toSet()
        if (pending != pendingPages) pendingPages = pending
        lastSyncAt = store.identity.lastSyncAt()
        refreshGone()
    }

    // [libraryChannel]: the library channel failed or was refused. That
    // problem stands, whatever else succeeds, until the channel opens (#688).
    fun reportFailure(
        host: String,
        errorClass: String,
        correlationId: String?,
        libraryChannel: Boolean = false,
    ) {
        val problem = ConnectionProblem(host, errorClass, correlationId, clock())
        if (libraryChannel) libraryChannelProblem = problem else reportedProblem = problem
    }

    // A failed REST call, whatever it was (#651). Every failure is reported
    // alike and retried by its caller; the one exception is having no token,
    // which only a sign-in fixes.
    fun reportFailure(
        failure: Throwable?,
        serverHost: String,
        signInHost: String,
    ) {
        when (failure) {
            is SessionExpiredException -> requireSignIn()
            is AuthUnavailableException -> reportFailure(signInHost, ErrorClass.OFFLINE, null)
            is HttpStatusException -> reportFailure(serverHost, ErrorClass.http(failure.code), failure.requestId)
            is IncompatibleVersionException -> reportFailure(serverHost, ErrorClass.INCOMPATIBLE_VERSION, null)
            is java.io.IOException -> reportFailure(serverHost, ErrorClass.OFFLINE, null)
            // A 2xx whose body is not what Sovereign Notes sends (a captive portal's
            // page, a proxy's), or anything unforeseen: named by its class.
            else -> reportFailure(serverHost, failure?.javaClass?.simpleName ?: ErrorClass.UNKNOWN, null)
        }
    }

    // Sync worked — the server answered with the token in hand — so nothing
    // stands in its way now: a provider out of reach does not matter while
    // the access token is valid (#159). The library channel's own problem
    // stands (#688) unless [libraryChannelOpen]: only the library channel
    // opening says the library is live.
    fun reportReachable(libraryChannelOpen: Boolean = false) {
        reportedProblem = null
        if (libraryChannelOpen) libraryChannelProblem = null
    }

    // The server's last answer for [pageId] was "permanently deleted".
    fun reportGone(pageId: String) {
        if (goneIds.add(pageId)) refreshGone()
    }

    // The server answered for [pageId] as a page it holds.
    fun reportPresent(pageId: String) {
        if (goneIds.remove(pageId)) refreshGone()
    }

    fun requireSignIn() {
        signInNeeded = true
    }

    fun signedIn() {
        signInNeeded = false
    }

    // The server acknowledged an edit or served a fresh snapshot.
    fun markSynced() {
        val now = clock()
        store.identity.markSynced(now)
        lastSyncAt = now
    }

    private fun refreshGone() {
        val owing =
            goneIds.mapNotNull { pageId ->
                val owed =
                    store.outbox.read
                        .forPage(pageId)
                        .filter { it.kind != OpKind.CreatePage }
                if (owed.isEmpty()) null else GonePage(pageId, owed.filter { it.kind == OpKind.CommitBatch }.sumOf { it.strokes.size })
            }
        // Nothing owed any more — kept as a new page, or settled: forgotten.
        goneIds.retainAll(owing.map { it.pageId }.toSet())
        if (owing != gonePages) gonePages = owing
    }
}

// What the diagnostics name a failure by (#159): an HTTP status, the page
// channel's own error code, an exception's class, or one of these words.
object ErrorClass {
    const val OFFLINE = "offline"
    const val TIMEOUT = "timeout"
    const val UNKNOWN = "unknown"

    // The app and the server have no protocol version in common (#404): the
    // app is too old for the server, and only updating it fixes that.
    const val INCOMPATIBLE_VERSION = "app out of date"

    // A 2xx whose page id is not the one this device chose.
    const val ID_MISMATCH = "id_mismatch"

    // The page channel's error code for a permanently deleted page (#631).
    const val PAGE_DELETED = "page_deleted"

    private const val HTTP_GONE = 410

    fun http(code: Int): String = "HTTP $code"

    // Whether [errorClass] is the server saying the page is permanently
    // deleted: a 410 on its upgrade, or `page_deleted` on its open channel.
    fun isGone(errorClass: String): Boolean = errorClass == PAGE_DELETED || errorClass == http(HTTP_GONE)
}
