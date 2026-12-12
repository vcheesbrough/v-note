package link.desync.sovereignnotes.library

import link.desync.sovereignnotes.api.ConnectionFailure
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.sync.ErrorClass
import link.desync.sovereignnotes.sync.SyncStatus

// What the library holder needs of local-first sync (#159): the device's
// copy of the library, the sync status its failures go to, and a way to tell
// the sync engine there is work, or that the server is back. [None] — no store, no status — is the
// library as it was before #159, which the JVM unit tests drive.
internal class LibraryLocal(
    val store: LocalStore?,
    val status: SyncStatus?,
    val serverHost: String,
    private val signInHost: String = serverHost,
    private val kick: () -> Unit = {},
    private val retryNow: () -> Unit = kick,
) {
    // The user's drawing settings changed on some device (#260): told by the
    // library channel, which carries them, to whoever keeps them.
    var onDrawingSettings: (DrawingSettings) -> Unit = {}

    fun onLocalEdit() {
        status?.refresh()
        kick()
    }

    // The library channel opened: the library is live again (#688).
    fun onChannelOpen() {
        status?.reportReachable(libraryChannelOpen = true)
    }

    // The library channel opened and its list was fetched: the server is
    // reachable, so whatever was waiting out a backoff is tried now. Leaves
    // the channel's own problem alone, since it may have failed again since.
    fun onOnline() {
        status?.reportReachable()
        retryNow()
    }

    // A fresh list from the server. While the library channel is down
    // (#638) the list synced, but the channel's problem is its own (#688)
    // and stands until a channel opens.
    fun onSnapshot() {
        status?.reportReachable()
        status?.markSynced()
    }

    // The library channel failed; it reconnects on its own.
    fun onChannelFailure(
        status: SyncStatus,
        failure: ConnectionFailure,
    ) = status.reportFailure(failure.host, failure.errorClass, failure.correlationId, libraryChannel = true)

    // Whatever the failure, the library stays the device's copy and the
    // channel keeps reconnecting (#651).
    fun onFailure(
        status: SyncStatus,
        failure: Throwable,
    ) = status.reportFailure(failure, serverHost, signInHost)

    fun failure(message: String): ConnectionFailure = ConnectionFailure(message, serverHost, ErrorClass.OFFLINE, null)

    companion object {
        val None = LibraryLocal(store = null, status = null, serverHost = "")
    }
}
