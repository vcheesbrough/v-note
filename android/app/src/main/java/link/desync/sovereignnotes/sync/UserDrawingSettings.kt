package link.desync.sovereignnotes.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.HttpStatusException
import link.desync.sovereignnotes.api.SessionExpiredException
import link.desync.sovereignnotes.api.hostOf
import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.store.DrawingSettingsCache
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.telemetry.AppLog

// The user's drawing settings as the app uses them (#260): the pen, and the
// paper new pages start with. They belong to the user, not the device — the
// server holds them — but they work like ink does offline (#159): a change is
// applied here at once and kept on the device, sent when the server can be
// reached, and never waited for. Nothing that draws depends on a call made
// here.
//
// The server is asked for the settings when sync starts and whenever it may
// be back ([refresh]); in between, another device's change arrives on the
// library channel ([onServerSettings]). Whatever arrives is kept only when it
// is newer than what is held ([DrawingSettingsCache.accept]).
//
// Compose state, written on the main thread only.
class UserDrawingSettings internal constructor(
    private val api: ApiClient,
    private val cache: DrawingSettingsCache,
    private val scope: CoroutineScope,
    private val reports: SettingsReports,
    backoff: Backoff = Backoff(),
) {
    constructor(
        api: ApiClient,
        store: LocalStore,
        status: SyncStatus,
        scope: CoroutineScope,
    ) : this(
        api = api,
        cache = store.drawingSettings,
        scope = scope,
        reports =
            SettingsReports(
                reached = { status.reportReachable() },
                failed = { failure ->
                    AppLog.d(TAG, "drawing settings did not sync; retried: ${failure?.javaClass?.simpleName}")
                    status.reportFailure(failure, hostOf(api.baseUrl), api.signInHost)
                },
                refused = { AppLog.w(TAG, "the server refused a drawing-settings change; it is dropped") },
            ),
    )

    // What the app draws with and creates pages on, now.
    var current by mutableStateOf(cache.current())
        private set

    private var running = false

    // The server's copy is to be read: sync started, or the server may be
    // back and the library channel may have missed a change while it was away.
    private var fetchOwed = false
    private var syncing: Job? = null
    private val retry = RetryTimer(scope, backoff)

    // Signed in: the device's copy is this identity's, and sync may run.
    fun start() {
        running = true
        current = cache.current()
    }

    fun stop() {
        running = false
        retry.cancel()
        syncing?.cancel()
        syncing = null
    }

    // The server may be reachable (again): read its copy and send what is
    // owed now, instead of waiting out the backoff, which starts over.
    fun refresh() {
        if (!running) return
        fetchOwed = true
        retry.startOver()
        sync()
    }

    fun setPen(style: StrokeStyle) {
        if (style == current.pen) return
        cache.change(pen = style)
        changed()
    }

    fun setNewPagePaper(paper: Paper) {
        if (paper == current.newPagePaper) return
        cache.change(newPagePaper = paper)
        changed()
    }

    // The settings as the server now has them, from the library channel.
    fun onServerSettings(settings: DrawingSettings) {
        if (cache.accept(settings)) current = cache.current()
    }

    private fun changed() {
        current = cache.current()
        sync()
    }

    private fun sync() {
        if (!running || syncing?.isActive == true) return
        syncing =
            scope.launch {
                var more = step()
                while (more) more = step()
            }
    }

    // One call to the server: the owed update if there is one, else the read
    // that is owed. True when it was answered and there may be more to do.
    private suspend fun step(): Boolean {
        val owed = cache.pending()
        if (owed == null && !fetchOwed) return false
        val result =
            if (owed != null) {
                api.updateDrawingSettings(owed)
            } else {
                fetchOwed = false
                api.fetchDrawingSettings()
            }
        val failure = result.exceptionOrNull()
        when {
            failure == null -> {
                // Applied or not (the server drops an update it has already
                // seen), the answer is the settings as they stand.
                cache.accept(result.getOrThrow())
                owed?.let { cache.settle(it.clientSeq) }
            }
            owed != null && failure is HttpStatusException && failure.code == HTTP_UNPROCESSABLE -> {
                // The server refuses the values: the change is dropped, and
                // the device goes back to what the server has.
                reports.refused()
                cache.settle(owed.clientSeq)
                fetchOwed = true
            }
            else -> return failed(owed == null, failure)
        }
        current = cache.current()
        reports.reached()
        retry.startOver()
        return true
    }

    // Whatever failed stays owed and is tried again on the backoff — except
    // with no token, which only a sign-in fixes: that ends in [refresh].
    private fun failed(
        wasFetch: Boolean,
        failure: Throwable?,
    ): Boolean {
        if (wasFetch) fetchOwed = true
        reports.failed(failure)
        if (failure !is SessionExpiredException) retry.schedule(::sync)
        return false
    }

    private companion object {
        const val TAG = "SovereignNotesSync"
        const val HTTP_UNPROCESSABLE = 422
    }
}

// What [UserDrawingSettings] tells the rest of the app about its calls to
// the server: the sync status and the log on a device, counters in a test.
internal class SettingsReports(
    // The server answered.
    val reached: () -> Unit,
    // A call failed; it stays owed and is retried.
    val failed: (Throwable?) -> Unit,
    // The server refused a change's values, and the change was dropped.
    val refused: () -> Unit = {},
)
