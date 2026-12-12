package link.desync.sovereignnotes

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.HttpStatusException
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.api.SessionExpiredException
import link.desync.sovereignnotes.api.hostOf
import link.desync.sovereignnotes.auth.AuthConfig
import link.desync.sovereignnotes.auth.AuthRepository
import link.desync.sovereignnotes.auth.SignInRedirect
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.ink.LocalPageSync
import link.desync.sovereignnotes.ink.PageCanvasScreen
import link.desync.sovereignnotes.ink.PageSyncHost
import link.desync.sovereignnotes.ink.normalizedSamsungSpenAction
import link.desync.sovereignnotes.library.LibraryLocal
import link.desync.sovereignnotes.library.LibraryStateHolder
import link.desync.sovereignnotes.library.PageThumbnails
import link.desync.sovereignnotes.library.ServerHealthProbe
import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.MeProfile
import link.desync.sovereignnotes.net.Endpoints
import link.desync.sovereignnotes.net.NetworkWatcher
import link.desync.sovereignnotes.store.LocalStore
import link.desync.sovereignnotes.sync.Backoff
import link.desync.sovereignnotes.sync.IdentityDecision
import link.desync.sovereignnotes.sync.SyncEngine
import link.desync.sovereignnotes.sync.SyncStatus
import link.desync.sovereignnotes.sync.UserDrawingSettings
import link.desync.sovereignnotes.sync.decideIdentity
import link.desync.sovereignnotes.sync.resetInstallFor
import link.desync.sovereignnotes.telemetry.AppLog
import link.desync.sovereignnotes.ui.LocalSyncUi
import link.desync.sovereignnotes.ui.SyncActions
import link.desync.sovereignnotes.ui.SyncUi
import link.desync.sovereignnotes.ui.theme.SovereignNotesTheme
import net.openid.appauth.AuthorizationRequest

class MainActivity : ComponentActivity() {
    companion object {
        // Internal so a test can deliver these as AppAuth does.
        internal const val AUTH_COMPLETED_ACTION = "link.desync.sovereignnotes.AUTH_COMPLETED"
        internal const val AUTH_CANCELED_ACTION = "link.desync.sovereignnotes.AUTH_CANCELED"

        // Marks a sign-in intent the activity has handled (#188). Shows it,
        // and nothing more: the app never reads it.
        internal const val EXTRA_SIGN_IN_SPENT = "link.desync.sovereignnotes.SIGN_IN_SPENT"
        private const val AUTH_COMPLETED_REQUEST_CODE = 100
        private const val AUTH_CANCELED_REQUEST_CODE = 101
        private const val TAG = "SovereignNotesSession"
        private const val HTTP_UNAUTHORIZED = 401

        @Volatile
        internal var apiClientFactory: ((TokenStore, AuthRepository) -> ApiClient)? = null

        // Tests stand in for the identity provider and the browser (#679);
        // null is the shipped repository.
        @Volatile
        internal var authRepositoryFactory: ((Context, TokenStore) -> AuthRepository)? = null

        // Tests shorten the `/health` retry backoff; null is the production one.
        @Volatile
        internal var healthRetryDelaysMillis: List<Long>? = null
    }

    private lateinit var tokenStore: TokenStore
    private lateinit var authRepository: AuthRepository
    private lateinit var apiClient: ApiClient
    private lateinit var library: LibraryStateHolder
    private lateinit var healthProbe: ServerHealthProbe

    // Local-first sync (#159): the device's copy, what the status icon shows,
    // and the engine that catches the device up with the server.
    private lateinit var store: LocalStore
    private lateinit var syncStatus: SyncStatus
    private lateinit var syncEngine: SyncEngine

    // The user's drawing settings (#260). Readable so tests can set them the
    // way the page's controls do.
    internal val drawingSettings: UserDrawingSettings get() = syncEngine.settings

    // The tiles' images (#659): the device's copy first, then the server.
    private val thumbnails by lazy { PageThumbnails(apiClient::fetchThumbnail, store.thumbnails) }

    // Cuts every retry backoff short when the network returns (#651).
    private lateinit var networkWatcher: NetworkWatcher

    private val sessionState =
        androidx.compose.runtime.mutableStateOf<SessionState>(SessionState.Loading)

    // A sign-in under way (#671, #676): the code being exchanged, the tokens
    // `/me` has not identified yet, the identity-switch dialog. Not stored,
    // and not this instance's either: a recreated activity carries on with it.
    private val pending: PendingSignIn by viewModels()

    // This instance asking `/me` whose [PendingSignIn.unidentified] is.
    private var identifying: Job? = null

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val normalizedAction = normalizedSamsungSpenAction(event.actionMasked)
        if (normalizedAction == event.actionMasked || !event.isFromSource(InputDevice.SOURCE_STYLUS)) {
            return super.dispatchTouchEvent(event)
        }

        val normalizedEvent = MotionEvent.obtain(event)
        normalizedEvent.action = normalizedAction
        return try {
            super.dispatchTouchEvent(normalizedEvent)
        } finally {
            normalizedEvent.recycle()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        drawEdgeToEdge()
        super.onCreate(savedInstanceState)

        tokenStore = TokenStore(applicationContext)
        authRepository = newAuthRepository()
        apiClient =
            apiClientFactory?.invoke(tokenStore, authRepository)
                ?: OkHttpApiClient(Endpoints.serverBaseUrl, tokenStore, authRepository)
        healthProbe = serverHealthProbe(apiClient)
        store = LocalStore.shared(applicationContext)
        syncStatus = SyncStatus(store)
        syncEngine = SyncEngine(apiClient, store, syncStatus, lifecycleScope)
        library =
            LibraryStateHolder(
                apiClient = apiClient,
                local =
                    LibraryLocal(
                        store = store,
                        status = syncStatus,
                        serverHost = hostOf(apiClient.baseUrl),
                        signInHost = apiClient.signInHost,
                        kick = syncEngine::kick,
                        retryNow = syncEngine::retryNow,
                    ).apply { onDrawingSettings = syncEngine.settings::onServerSettings },
                reconnectScope = lifecycleScope,
                isSignedIn = { sessionState.value is SessionState.SignedIn },
                runOnUiThread = { block -> runOnUiThread { block() } },
            )
        // A page the server now holds after a create made here: as if its own
        // `page-created` had arrived.
        syncEngine.onPageCreated = { page -> library.applyLibraryEvent(LibraryEvent.PageCreated(page)) }
        // The status icon recounts whenever the store changes.
        lifecycleScope.launch { store.changes.collect { syncStatus.refresh() } }
        networkWatcher =
            NetworkWatcher(applicationContext) {
                library.retryNow()
                syncEngine.retryNow()
            }
        networkWatcher.register()

        val syncUi =
            SyncUi(
                syncStatus,
                SyncActions(onSignIn = ::signIn, onKeepAsNewPage = ::keepAsNewPage),
            )
        val pageSync = PageSyncHost(store, syncStatus, syncEngine)
        setContent {
            SovereignNotesTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    CompositionLocalProvider(LocalSyncUi provides syncUi, LocalPageSync provides pageSync) {
                        AppRoot { CurrentScreen() }
                        pending.identitySwitch?.let { IdentitySwitchDialog(it) }
                    }
                }
            }
        }

        // Only the instance a redirect started handles it (#676). One that
        // follows picks up what came of it. One that was refused (#678)
        // starts the activity like any launch.
        if (savedInstanceState == null && tookLaunchRedirect()) return
        reloadSession()
        carryOnSignIn()
    }

    // Edge to edge on every Android version, not only from 15 where the
    // system imposes it (SDK 36): one layout, inset by [AppRoot] and the top
    // bar, on every device (#395). The app is light only, so the bars' icons
    // are dark: left to the theme, they were white over the white top bar
    // and could not be seen.
    private fun drawEdgeToEdge() {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, NAVIGATION_BAR_DARK_SCRIM),
        )
    }

    // The shipped repository, or a test's stand-in for the identity
    // provider and the browser.
    private fun newAuthRepository(): AuthRepository =
        authRepositoryFactory?.invoke(applicationContext, tokenStore)
            ?: AuthRepository(applicationContext, AuthConfig.fromBuildConfig(), tokenStore)

    // A sign-in an earlier instance left under way: the browser still to be
    // opened (#679), or a code still being exchanged (#676).
    private fun carryOnSignIn() {
        pending.starting?.let(::awaitStarted)
        pending.redeeming?.let(::awaitRedeemed)
    }

    // The redirect that started the activity, handled once and then spent
    // (#188). A recreated instance (a rotation) is handed the activity's
    // intent as it last stood, so a redirect left there would be handed to
    // it with a code that has already been exchanged. That holds within the
    // process only: one restored after the process died is handed the
    // original intent again, and only the `savedInstanceState` check (#676)
    // and the repository's refusal (#678) keep it from being handled. True
    // when this instance took the redirect, so what comes of the sign-in is
    // [awaitRedeemed]'s.
    private fun tookLaunchRedirect(): Boolean {
        val redirect = handleAuthorizationIntent(intent)
        if (redirect != Redirect.NotOne) spend(intent)
        return redirect == Redirect.Taken
    }

    // Spent in place, not replaced. Its action, data and address are what
    // identify it, to the system and to anything that matches the activity
    // against the intent that started it (ActivityScenario does), so they
    // stay. What AppAuth put in its extras, the response and its code, goes.
    // The mark left only shows it was spent here. Nothing acts on it: the
    // only instance handed a spent intent is a recreated one, which skips it
    // in [onCreate], and on [onNewIntent] the mark would be the sender's word.
    // Replacing the extras reads none of the sender's.
    private fun spend(intent: Intent) {
        intent.replaceExtras(Bundle().apply { putBoolean(EXTRA_SIGN_IN_SPENT, true) })
    }

    // Which screen fills the surface: an open page, the bin (#631), or the
    // library (which is also the signed-out screen).
    @Composable
    private fun CurrentScreen() {
        val session = sessionState.value
        val selectedPage = library.selectedPage
        if (session is SessionState.SignedIn && selectedPage != null) {
            // An open page takes over the whole surface — the infinite ink canvas.
            PageCanvasScreen(
                apiClient = apiClient,
                page = selectedPage,
                onBack = { library.closePage() },
            )
        } else if (session is SessionState.SignedIn && library.bin.showing) {
            BinScreen(
                thumbnails = thumbnails,
                pages = library.bin.pages,
                error = library.error,
                onBack = library.bin::close,
                onRestore = library.bin::restore,
                onDeletePermanently = library.bin::deletePermanently,
                onEmptyBin = library.bin::empty,
            )
        } else {
            AppScreen(
                thumbnails = thumbnails,
                healthProbe = healthProbe,
                sessionState = session,
                onSignIn = { signIn() },
                onSignOut = { signOut() },
                onReload = { reloadSession() },
                pages = library.pages,
                libraryError = library.error,
                onCreatePage = { createPage() },
                onOpenPage = { library.openPage(it) },
                onDeletePage = { library.deletePage(it) },
                onOpenBin = library.bin::open,
            )
        }
    }

    private fun serverHealthProbe(client: ApiClient): ServerHealthProbe =
        ServerHealthProbe(
            baseUrl = client.baseUrl,
            check = client::checkHealth,
            retryDelaysMillis = healthRetryDelaysMillis ?: ServerHealthProbe.DEFAULT_RETRY_DELAYS_MILLIS,
        )

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A redirect is not kept as the activity's intent (#676): it is
        // handled here, once, or refused (#678).
        if (handleAuthorizationIntent(intent) == Redirect.NotOne) setIntent(intent)
    }

    override fun onDestroy() {
        networkWatcher.unregister()
        syncEngine.stop()
        library.clear()
        authRepository.shutdown()
        super.onDestroy()
    }

    // The session's coroutines belong to this instance (#676): one that has
    // gone away signs nobody in. Posted, as they always were, so that
    // `onCreate` has returned before the first of them runs.
    private fun launchOnMain(block: suspend CoroutineScope.() -> Unit): Job = lifecycleScope.launch(Dispatchers.Main, block = block)

    // Discovery runs on [pending]'s scope, not this instance's (#679): a
    // recreation while it is out loses nothing, and the instance then alive
    // opens the browser.
    private fun signIn() {
        val repository = authRepository
        awaitStarted(pending.start { repository.startAuthorization() })
    }

    // Opens the browser on [start]'s request once discovery answers, from
    // this instance only if it is still alive then and nobody else has: an
    // instance that went away stops waiting, so it never reaches its
    // disposed `AuthorizationService`, and reports nothing.
    private fun awaitStarted(start: Deferred<Result<AuthorizationRequest>>) {
        launchOnMain {
            // Signed in from the device with sync paused (#159): the library
            // stays on screen while the browser signs in again.
            if (sessionState.value !is SessionState.SignedIn) sessionState.value = SessionState.Loading
            val started = start.await()
            if (!pending.takeStarted(start)) return@launchOnMain
            started
                .mapCatching { request ->
                    authRepository.launchAuthorization(
                        request,
                        completedIntent = authPendingIntent(AUTH_COMPLETED_ACTION, AUTH_COMPLETED_REQUEST_CODE),
                        canceledIntent = authPendingIntent(AUTH_CANCELED_ACTION, AUTH_CANCELED_REQUEST_CODE),
                    )
                }.onFailure { error ->
                    AppLog.w(TAG, "sign in could not start", error)
                    if (sessionState.value !is SessionState.SignedIn) {
                        sessionState.value = SessionState.Error(error.message ?: "Unable to start sign in")
                    }
                }
        }
    }

    private fun authPendingIntent(
        action: String,
        requestCode: Int,
    ): PendingIntent {
        val intent =
            Intent(this, MainActivity::class.java)
                .setAction(action)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            authPendingIntentFlags(),
        )
    }

    private fun authPendingIntentFlags(): Int {
        val mutabilityFlag =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
        return PendingIntent.FLAG_UPDATE_CURRENT or mutabilityFlag
    }

    // What an intent delivered to the activity was, as far as a sign-in goes.
    private enum class Redirect {
        // Not about a sign-in at all.
        NotOne,

        // About a sign-in this app does not have out (#678): nothing changed.
        Refused,

        // The answer to the sign-in that was out.
        Taken,
    }

    // The activity is exported, so these intents come from AppAuth or from
    // anything else on the device (#678). [AuthRepository] says which: only
    // an answer to the request the app itself sent to the browser is acted
    // on, and a refused one leaves the session, and the screen, as they were.
    private fun handleAuthorizationIntent(intent: Intent?): Redirect {
        val action = intent?.action
        if (action != AUTH_COMPLETED_ACTION && action != AUTH_CANCELED_ACTION) {
            return Redirect.NotOne
        }
        if (action == AUTH_CANCELED_ACTION) {
            if (!authRepository.cancelLogin()) return refused("cancellation")
            AppLog.i(TAG, "sign in canceled")
            if (sessionState.value !is SessionState.SignedIn) sessionState.value = SessionState.Error("Sign in was canceled")
            return Redirect.Taken
        }

        // Exchanged on [pending]'s scope, not this instance's (#676): the
        // code can be spent once, so the exchange has to finish whatever
        // happens to the activity, and the instance then alive takes it.
        val repository = authRepository
        when (val redirect = repository.receiveRedirect(intent)) {
            SignInRedirect.Refused -> return refused("redirect")
            is SignInRedirect.Failed -> awaitRedeemed(pending.redeem { Result.failure(redirect.error) })
            is SignInRedirect.Accepted -> awaitRedeemed(pending.redeem { repository.redeem(redirect) })
        }
        return Redirect.Taken
    }

    private fun refused(what: String): Redirect {
        AppLog.w(TAG, "ignored a sign-in $what that answers no sign-in this app started")
        return Redirect.Refused
    }

    // The tokens a redirect's code was exchanged for, when they arrive.
    private fun awaitRedeemed(exchange: Deferred<Result<TokenStore.Tokens>>) {
        launchOnMain {
            val result = exchange.await()
            if (!pending.take(exchange)) return@launchOnMain
            result.fold(
                onSuccess = ::identify,
                onFailure = { error ->
                    AppLog.w(TAG, "sign in failed", error)
                    if (sessionState.value !is SessionState.SignedIn) {
                        sessionState.value = SessionState.Error(error.message ?: "Sign in failed")
                    }
                },
            )
        }
    }

    // An explicit sign-out keeps every local record (#159): signing in again
    // as the same identity carries on where it left off. Only the sign-in
    // screen comes back, and sync stops until then.
    private fun signOut() {
        AppLog.i(TAG, "signed out")
        val endSessionIntent = authRepository.createEndSessionIntent()
        syncEngine.stop()
        library.clear()
        store.identity.markSignedOut()
        pending.drop()
        authRepository.signOutLocal()
        syncStatus.requireSignIn()
        sessionState.value = SessionState.SignedOut
        endSessionIntent?.data?.let { uri ->
            CustomTabsIntent.Builder().build().launchUrl(this, uri)
        }
    }

    // Start signed in from the device (#159): the stored identity opens the
    // library straight away, online or not, and `/me` runs in the background
    // as one more sync step. The sign-in screen is only for first use and
    // after an explicit sign-out.
    //
    // A sign-in an earlier instance of this activity left under way (#676)
    // is carried on with rather than started over.
    private fun reloadSession() {
        launchOnMain {
            val stored = store.identity.current()
            // The identity-switch dialog is open: nothing syncs while the
            // user decides, in this instance as in the one that opened it.
            val deciding = pending.identitySwitch != null
            if (stored != null && !store.identity.signedOut()) {
                if (deciding) {
                    sessionState.value = SessionState.SignedIn(stored)
                    return@launchOnMain
                }
                enterSignedIn(stored)
                // A sign-in nobody is asking about: this instance asks.
                if (identifying?.isActive != true) pending.unidentified?.let(::identify)
                checkProfileInBackground(stored)
                return@launchOnMain
            }
            sessionState.value = SessionState.Loading
            // The dialog decides, or the exchange or the browser is awaited.
            if (deciding || pending.redeeming != null || pending.starting != null) return@launchOnMain
            // A sign-in whose `/me` failed, or was out when the activity was
            // recreated: Retry, or the new instance, asks again.
            pending.unidentified?.let { tokens ->
                identify(tokens)
                return@launchOnMain
            }
            if (!tokenStore.hasSession()) {
                sessionState.value = SessionState.SignedOut
                return@launchOnMain
            }
            // Stored tokens and no identity in use: an install from before
            // #159, or one whose sign-in was stored before `/me` answered
            // (before #671). The server says who this is.
            apiClient.fetchMe().fold(
                onSuccess = { profile -> adoptIdentity(profile, signedIn = null) },
                onFailure = { error ->
                    // A failed `/me` never signs the user out (#651),
                    // whatever the failure: the stored tokens are kept, so
                    // Retry picks up where the user was. Only a refused
                    // refresh clears them, and that is [AuthRepository]'s.
                    AppLog.w(TAG, "session check failed; keeping the session", error)
                    sessionState.value = SessionState.Error(error.message ?: "Session check failed")
                },
            )
        }
    }

    // A sign-in completed: who is it? Asked with the sign-in's own token,
    // which is not stored until [adoptIdentity] has decided (#671): until
    // then everything that syncs carries on with the tokens of the identity
    // the device holds, or with none, and never with these.
    //
    // A `/me` that fails does not cost the user the sign-in. Signed out,
    // the error screen's Retry asks again ([reloadSession]). With the
    // device's identity on screen there is no Retry, so `/me` is asked again
    // on the [Backoff] schedule until it answers, like everything else that
    // fails (#651); only the server refusing the token itself drops it.
    //
    // The tokens are held in [pending], and asked about by one instance at
    // a time (#676): the one recreated while `/me` is out stops, and the
    // next asks again.
    private fun identify(tokens: TokenStore.Tokens) {
        pending.unidentified = tokens
        identifying?.cancel()
        identifying = launchOnMain { adoptSignIn(tokens) }
    }

    private suspend fun adoptSignIn(tokens: TokenStore.Tokens) {
        val backoff = Backoff()
        var asking = true
        while (asking) {
            val answer = apiClient.fetchMe(tokens.accessToken)
            // An asking that was replaced, or whose activity went away, acts
            // on no answer.
            currentCoroutineContext().ensureActive()
            asking = stillHeld(tokens) && !signInSettled(tokens, answer)
            if (asking) {
                delay(backoff.next())
                asking = stillHeld(tokens)
            }
        }
    }

    // False once the user signed out, or signed in again, while `/me` was
    // out — and for an activity that has gone away, which is not to adopt
    // anything: its sync and library are closed.
    private fun stillHeld(tokens: TokenStore.Tokens): Boolean = !isDestroyed && pending.unidentified === tokens

    // What `/me` said about a sign-in. True when there is nothing more to
    // ask: it was adopted, it is left to Retry, or its token was refused.
    private fun signInSettled(
        tokens: TokenStore.Tokens,
        answer: Result<MeProfile>,
    ): Boolean {
        val profile = answer.getOrNull()
        val error = answer.exceptionOrNull()
        if (profile != null) {
            pending.unidentified = null
            adoptIdentity(profile, tokens)
            return true
        }
        AppLog.w(TAG, "profile check after sign in failed", error)
        return when {
            sessionState.value !is SessionState.SignedIn -> {
                sessionState.value = SessionState.Error(error?.message ?: "Session check failed")
                true
            }
            error is HttpStatusException && error.code == HTTP_UNAUTHORIZED -> {
                pending.unidentified = null
                true
            }
            else -> false
        }
    }

    // One identity per install (#159). The same identity carries on with
    // everything kept; a different one resets the install — silently when
    // nothing is owed to the server, after a warning when something is.
    //
    // [signedIn] is the sign-in's tokens, stored here and only here (#671):
    // for the same identity at once, for a different one only after the
    // previous identity's sync has stopped and its data is gone. Null when
    // the store already holds them.
    private fun adoptIdentity(
        profile: MeProfile,
        signedIn: TokenStore.Tokens?,
    ) {
        when (val decision = decideIdentity(store, profile)) {
            IdentityDecision.Continue -> {
                signedIn?.let(tokenStore::save)
                store.identity.save(profile)
                enterSignedIn(profile)
            }
            IdentityDecision.Reset -> switchIdentity(profile, signedIn)
            is IdentityDecision.Warn -> {
                AppLog.w(TAG, "a different identity signed in with unsynced changes on the device: count=${decision.unsynced}")
                // Nothing syncs while the user decides, so the count shown
                // stays true. Cancel's reload starts everything again.
                syncEngine.stop()
                library.clear()
                pending.identitySwitch = IdentitySwitch(profile, decision.unsynced, signedIn)
            }
        }
    }

    // The library, signed in as [profile], with sync running if there is a
    // token to sync with and paused for a sign-in if not.
    private fun enterSignedIn(profile: MeProfile) {
        sessionState.value = SessionState.SignedIn(profile)
        if (tokenStore.hasSession()) syncStatus.signedIn() else syncStatus.requireSignIn()
        library.start()
        syncEngine.start()
    }

    // `/me` as a sync step: refreshes the email shown, and learns that no
    // token is left (the only thing [SessionExpiredException] means, #651).
    // Never signs out and never blocks the library. Any other failure is
    // left to the channels, which report it and retry.
    private suspend fun checkProfileInBackground(stored: MeProfile) {
        if (!tokenStore.hasSession()) return
        apiClient.fetchMe().fold(
            onSuccess = { profile -> if (profile.sub == stored.sub) store.identity.save(profile) },
            onFailure = { error -> if (error is SessionExpiredException) syncStatus.requireSignIn() },
        )
    }

    private fun switchIdentity(
        profile: MeProfile,
        signedIn: TokenStore.Tokens?,
    ) {
        AppLog.i(TAG, "a different identity signed in; resetting the install")
        pending.identitySwitch = null
        syncEngine.stop()
        library.clear()
        resetInstallFor(store, profile)
        // Only now, with nothing of the previous identity left to sync.
        signedIn?.let(tokenStore::save)
        enterSignedIn(profile)
    }

    // Cancel changes nothing: the new sign-in's tokens were never stored and
    // are dropped, so the previous account's tokens and data are as they
    // were. Tokens the store already held when the identity was checked
    // (`signedIn` null) are the new identity's, and are cleared.
    private fun cancelIdentitySwitch(switch: IdentitySwitch) {
        AppLog.i(TAG, "identity switch canceled; keeping the device's data")
        pending.identitySwitch = null
        if (switch.signedIn == null) authRepository.signOutLocal()
        reloadSession()
    }

    @Composable
    private fun IdentitySwitchDialog(switch: IdentitySwitch) {
        AlertDialog(
            onDismissRequest = { cancelIdentitySwitch(switch) },
            modifier = Modifier.testTag("identity-switch-dialog"),
            title = { Text("Different account") },
            text = {
                val what = if (switch.unsynced == 1) "1 unsynced change" else "${switch.unsynced} unsynced changes"
                Text("$what from another account will be deleted.")
            },
            confirmButton = {
                TextButton(
                    onClick = { switchIdentity(switch.profile, switch.signedIn) },
                    modifier = Modifier.testTag("identity-switch-delete"),
                ) { Text("Delete and continue") }
            },
            dismissButton = {
                TextButton(
                    onClick = { cancelIdentitySwitch(switch) },
                    modifier = Modifier.testTag("identity-switch-cancel"),
                ) { Text("Cancel") }
            },
        )
    }

    // The strokes owed to a permanently deleted page, kept as a new page and
    // opened (#651).
    private fun keepAsNewPage(pageId: String) {
        val madeHere = store.library.isLocalOnly(pageId)
        val page = syncEngine.recovery.keepAsNewPage(pageId)
        // A page that only ever existed here goes with what it owed.
        if (madeHere) library.applyLibraryEvent(LibraryEvent.PageDeleted(pageId))
        library.applyLibraryEvent(LibraryEvent.PageCreated(page))
        library.openPage(page)
        syncStatus.refresh()
        syncEngine.kick()
    }

    private fun createPage() {
        // A new page starts with the paper the user last picked, on any of
        // their devices (#260).
        library.createPage(drawingSettings.current.newPagePaper)
    }
}

@Composable
private fun AppRoot(content: @Composable () -> Unit) {
    // The window runs edge to edge, so the navigation bar (a tablet's
    // taskbar) lies over its bottom, and in landscape a phone's navigation
    // bar or display cutout over a side. Every screen stops short of them
    // (#395): the page grid's last row, the canvas and the version watermark
    // (#210) all lay half under the bar. Only the top is left to the screens:
    // the top bar's ground runs up behind the status bar and only its
    // controls move down (#390). The inset comes before the tag so the
    // tagged node is the area the screens get, not the strip of bar beneath.
    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                ).testTag("app-content"),
    ) {
        content()
        Text(
            text = "v${BuildConfig.VERSION_NAME} · ${BuildConfig.FLAVOR}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .testTag("version-watermark")
                    .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

// The dark scrim a light style needs for API 23–25, which cannot draw dark
// navigation buttons. Below this app's minSdk (26), so it is never applied;
// AndroidX's own default, as the argument has no "none".
private val NAVIGATION_BAR_DARK_SCRIM = Color.argb(0x80, 0x1b, 0x1b, 0x1b)
