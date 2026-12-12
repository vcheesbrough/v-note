package link.desync.sovereignnotes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import link.desync.sovereignnotes.library.PageThumbnails
import link.desync.sovereignnotes.library.PageTile
import link.desync.sovereignnotes.library.ServerHealthMonitor
import link.desync.sovereignnotes.library.ServerHealthProbe
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.telemetry.AppLog
import link.desync.sovereignnotes.ui.LocalSyncUi
import link.desync.sovereignnotes.ui.PAGE_AGE_TICK_MILLIS
import link.desync.sovereignnotes.ui.SovereignNotesTopBar
import link.desync.sovereignnotes.ui.StatePanel
import link.desync.sovereignnotes.ui.StatusBanner
import link.desync.sovereignnotes.ui.displayTitle
import link.desync.sovereignnotes.ui.rememberTickingNow
import java.time.Instant

// The library screen: one top bar (menu, brand, create/sign-in) over a body that
// holds the page grid or the state panel standing in for it. Signed out it is the
// same screen with no pages, not a separate auth screen (#317).

@Composable
internal fun AppScreen(
    thumbnails: PageThumbnails,
    healthProbe: ServerHealthProbe,
    sessionState: SessionState,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onReload: () -> Unit,
    pages: List<PageSummary>,
    libraryError: String?,
    onCreatePage: () -> Unit,
    onOpenPage: (PageSummary) -> Unit,
    onDeletePage: (PageSummary) -> Unit,
    onOpenBin: () -> Unit = {},
    clock: () -> Instant = Instant::now,
    ageTickMillis: Long = PAGE_AGE_TICK_MILLIS,
) {
    var pendingDelete by remember { mutableStateOf<PageSummary?>(null) }
    // The one clock every page age on this screen is measured against (#672).
    // Read only where an age is shown, so a tick never recomposes the screen.
    val now = rememberTickingNow(clock, ageTickMillis)

    pendingDelete?.let { page ->
        DeletePageDialog(
            page = page,
            now = now::value,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                onDeletePage(page)
            },
        )
    }

    val health = rememberServerHealth(healthProbe)
    val healthState by health.state.collectAsState()
    // What the offline icon knows, so the menu never contradicts it (#657).
    val syncStatus = LocalSyncUi.current?.status
    val offline = syncStatus?.problem

    Column(modifier = Modifier.fillMaxSize()) {
        LibraryTopBar(
            sessionState = sessionState,
            health = healthState.lineGiven(offline),
            onMenuOpened = health::check,
            onSignIn = onSignIn,
            onSignOut = onSignOut,
            onCreatePage = onCreatePage,
            onOpenBin = onOpenBin,
        )
        LibraryBody(
            thumbnails = thumbnails,
            sessionState = sessionState,
            pages = pages,
            pendingPages = syncStatus?.pendingPages.orEmpty(),
            libraryError = libraryError,
            onReload = onReload,
            onOpenPage = onOpenPage,
            onRequestDelete = { pendingDelete = it },
            now = now::value,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun LibraryTopBar(
    sessionState: SessionState,
    health: String,
    onMenuOpened: () -> Unit,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onCreatePage: () -> Unit,
    onOpenBin: () -> Unit,
) {
    SovereignNotesTopBar {
        LibraryMenu(
            sessionState = sessionState,
            health = health,
            onMenuOpened = onMenuOpened,
            onSignOut = onSignOut,
            onOpenBin = onOpenBin,
        )
        Text(
            "Sovereign Notes",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        when (sessionState) {
            is SessionState.SignedIn ->
                IconButton(
                    modifier =
                        Modifier
                            .testTag("create-page-button")
                            .semantics { contentDescription = "New page" },
                    onClick = onCreatePage,
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null)
                }
            SessionState.Loading -> Unit
            // The library is reachable signed out; this is the way back in.
            SessionState.SignedOut, is SessionState.Error ->
                TextButton(onClick = onSignIn) { Text("Sign in") }
        }
    }
}

@Composable
private fun LibraryMenu(
    sessionState: SessionState,
    health: String,
    onMenuOpened: () -> Unit,
    onSignOut: () -> Unit,
    onOpenBin: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            modifier =
                Modifier
                    .testTag("main-menu-button")
                    .semantics { contentDescription = "Open main menu" },
            onClick = {
                expanded = true
                onMenuOpened()
            },
        ) {
            Icon(Icons.Outlined.Menu, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            if (sessionState is SessionState.SignedIn) {
                MenuNote(sessionState.profile.email ?: sessionState.profile.sub)
            }
            MenuNote(health, Modifier.testTag("server-health"))
            if (sessionState is SessionState.SignedIn) {
                DropdownMenuItem(
                    text = { Text("Bin") },
                    modifier = Modifier.testTag("open-bin"),
                    onClick = {
                        expanded = false
                        onOpenBin()
                    },
                )
                DropdownMenuItem(
                    text = { Text("Sign out") },
                    onClick = {
                        expanded = false
                        onSignOut()
                    },
                )
            }
        }
    }
}

// A read-only line in the menu — identity, server health.
@Composable
private fun MenuNote(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text,
        modifier =
            modifier
                .widthIn(max = 280.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.secondary,
    )
}

@Composable
private fun LibraryBody(
    thumbnails: PageThumbnails,
    sessionState: SessionState,
    pages: List<PageSummary>,
    pendingPages: Set<String>,
    libraryError: String?,
    onReload: () -> Unit,
    onOpenPage: (PageSummary) -> Unit,
    onRequestDelete: (PageSummary) -> Unit,
    now: () -> Instant,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        libraryError?.let { StatusBanner(it, isError = true) }
        when (sessionState) {
            SessionState.Loading ->
                StatePanel(
                    eyebrow = "Session",
                    title = "Checking access",
                    body = "Loading your private Sovereign Notes session.",
                )
            SessionState.SignedOut ->
                StatePanel(
                    eyebrow = "Private notes",
                    title = "Sign in to continue",
                    body = "Use Authentik to access your page library and ink canvas.",
                )
            is SessionState.Error -> {
                StatusBanner(sessionState.message, isError = true)
                Button(onClick = onReload) { Text("Retry") }
            }
            is SessionState.SignedIn ->
                if (pages.isEmpty()) {
                    StatePanel(
                        eyebrow = "No pages",
                        title = "Start with a blank ink page",
                        body = "Tap + to create a page, then write on it with the S Pen.",
                    )
                } else {
                    PageGrid(
                        thumbnails = thumbnails,
                        pages = pages,
                        pendingPages = pendingPages,
                        thumbnailUnavailable = libraryError != null,
                        onOpenPage = onOpenPage,
                        onRequestDelete = onRequestDelete,
                        now = now,
                        modifier = Modifier.weight(1f),
                    )
                }
        }
    }
}

@Composable
private fun PageGrid(
    thumbnails: PageThumbnails,
    pages: List<PageSummary>,
    pendingPages: Set<String>,
    thumbnailUnavailable: Boolean,
    onOpenPage: (PageSummary) -> Unit,
    onRequestDelete: (PageSummary) -> Unit,
    now: () -> Instant,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 210.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier,
    ) {
        items(pages, key = { it.id }) { page ->
            PageTile(
                thumbnails = thumbnails,
                page = page,
                editPending = page.id in pendingPages,
                thumbnailUnavailable = thumbnailUnavailable,
                now = now,
                onOpen = { onOpenPage(page) },
                onDelete = { onRequestDelete(page) },
            )
        }
    }
}

@Composable
private fun DeletePageDialog(
    page: PageSummary,
    now: () -> Instant,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move to the bin?") },
        text = { Text("${page.displayTitle(now())} moves to the bin. You can restore it from there.") },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.testTag("confirm-move-to-bin")) { Text("Move to bin") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// The `/health` line the menu reports (#186) — see [ServerHealthMonitor].
// Probed on first composition; the menu re-checks on every open. The probe
// runs in this composition's scope, so it stops when the library leaves.
@Composable
private fun rememberServerHealth(probe: ServerHealthProbe): ServerHealthMonitor {
    val scope = rememberCoroutineScope()
    val monitor =
        remember(probe) {
            ServerHealthMonitor(probe, scope) { reason ->
                AppLog.w(HEALTH_LOG_TAG, "server health check failed after retries: $reason")
            }
        }
    LaunchedEffect(monitor) { monitor.check() }
    return monitor
}

private const val HEALTH_LOG_TAG = "SovereignNotesHealth"
