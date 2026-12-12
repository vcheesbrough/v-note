package link.desync.sovereignnotes

import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.sovereignnotes.api.ApiClient
import link.desync.sovereignnotes.api.OkHttpApiClient
import link.desync.sovereignnotes.auth.TokenStore
import link.desync.sovereignnotes.model.MeProfile
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.Stroke
import link.desync.sovereignnotes.model.StrokePoint
import link.desync.sovereignnotes.store.Edit
import link.desync.sovereignnotes.store.LocalStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * #159 review, #671: someone signs in while sync is running for the identity
 * the device holds. Until `/me` has said who signed in and the app has
 * decided what that does to this install, the sign-in's token must reach
 * nothing but `/me` itself — anything still syncing would open the device's
 * pages with it, and Cancel would no longer change nothing. So the token is
 * not stored until then, and the device's own sync carries on with its own.
 *
 * The sign-in is delivered as AppAuth delivers it — the completed-
 * authorization intent, whose code the app exchanges at the token endpoint —
 * so the whole path from the redirect to the decision runs as shipped. `/me`
 * answers the sign-in's token late: the window in which, before #671, a
 * retrying page reconnected with the token just stored.
 *
 * The device's page cannot be reached (503, so it keeps retrying with
 * backoff); a request carrying the sign-in's token is recorded.
 */
@RunWith(AndroidJUnit4::class)
class IdentitySwitchWhileSyncingInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private var apiClient: ApiClient? = null
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = LocalStore.shared(context)
    private val pageUpgrades = AtomicInteger()

    // Who `/me` says the sign-in's token belongs to; null fails the call.
    @Volatile
    private var signsInAs: MeProfile? = NEXT

    // The status `/me` fails with when [signsInAs] is null.
    @Volatile
    private var meFailsWith = 500

    // When `/me` was first asked with the sign-in's token, or 0 before that.
    private val meAskedAt = AtomicLong()
    private val meAsks = AtomicInteger()
    private val tokenRequests = AtomicInteger()

    // Everything but `/me` that carried the sign-in's token, and when.
    private val usesOfTheNewToken = ConcurrentLinkedQueue<Pair<String, Long>>()

    private val environmentRule =
        object : ExternalResource() {
            override fun before() {
                server = MockWebServer()
                server.dispatcher = dispatcher()
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val serverUrl = server.url("/").toString().removeSuffix("/")
                store.identity.save(PREVIOUS)
                store.library.write(listOf(PAGE))
                store.outbox.enqueue(
                    PAGE.id,
                    Edit.Batch("batch_owed", listOf(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))))),
                )
                tokenStore = TokenStore(context)
                tokenStore.clear()
                tokenStore.saveTokens(OLD_TOKEN, "old-refresh", System.currentTimeMillis() / 1000 + 3600)
                MainActivity.apiClientFactory = { tokens, authRepository ->
                    object : ApiClient by OkHttpApiClient(serverUrl, tokens, authRepository) {
                        override suspend fun refreshSession(): Boolean = false
                    }.also { apiClient = it }
                }
            }

            override fun after() {
                MainActivity.apiClientFactory = null
                apiClient?.shutdown()
                if (::tokenStore.isInitialized) tokenStore.clear()
                if (::server.isInitialized) server.close()
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environmentRule).around(composeRule)

    @Test
    fun syncStopsWhileTheSwitchIsDecidedAndCancelChangesNothing() {
        awaitSyncing()
        val upgradesBeforeTheSignIn = pageUpgrades.get()

        completeSignIn(NEXT)
        awaitTag("identity-switch-dialog")

        assertTrue(
            "the device's own sync retried while /me was out",
            pageUpgrades.get() > upgradesBeforeTheSignIn,
        )
        assertEquals("the sign-in's tokens are not stored while the user decides", OLD_TOKEN, tokenStore.accessToken())
        // Longer than the page's next backoff step: a session still running
        // would have reconnected by now.
        Thread.sleep(RETRY_WINDOW_MILLIS)
        assertEquals("nothing synced with the new identity's token", emptyList<String>(), usedTheNewToken())

        val upgradesBeforeCancel = pageUpgrades.get()
        composeRule.onNodeWithTag("identity-switch-cancel").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag("identity-switch-dialog").fetchSemanticsNodes().isEmpty()
        }
        assertEquals("the previous sign-in is still there", OLD_TOKEN, tokenStore.accessToken())
        assertEquals("old-refresh", tokenStore.refreshToken())
        assertEquals(PREVIOUS.sub, store.identity.current()?.sub)
        assertEquals("the owed change is still owed", 1, store.outbox.read.unsyncedCount())
        // Sync is running again for the identity the device holds.
        composeRule.waitUntil(timeoutMillis = 10_000) { pageUpgrades.get() > upgradesBeforeCancel }
        assertEquals("the new identity's token was never used", emptyList<String>(), usedTheNewToken())
    }

    // The same identity signs in again: its new tokens are stored once `/me`
    // has said so, and sync carries on with them — not before.
    @Test
    fun aSameIdentitySignInSyncsWithItsTokensOnlyOnceItIsIdentified() {
        awaitSyncing()

        completeSignIn(PREVIOUS)

        composeRule.waitUntil(timeoutMillis = 20_000) { usedTheNewToken().contains(PAGE_CHANNEL) }
        assertEquals(NEW_TOKEN, tokenStore.accessToken())
        assertEquals("new-refresh", tokenStore.refreshToken())
        assertEquals("the owed change is still owed", 1, store.outbox.read.unsyncedCount())
        // `/me` answers no sooner than its delay after it was asked, so
        // anything earlier was sent before the identity was known.
        val decidedNoSoonerThan = meAskedAt.get() + ME_DELAY_MILLIS
        assertEquals(
            "nothing used the sign-in's token before /me answered",
            emptyList<String>(),
            usesOfTheNewToken.filter { (_, at) -> at < decidedNoSoonerThan }.map { it.first },
        )
    }

    // `/me` fails after the sign-in. Nobody knows whose the tokens are yet,
    // so the device's identity syncs on as it was, with its own — and the
    // sign-in is not lost: `/me` is asked again until it answers, with no
    // second trip through the browser.
    @Test
    fun aSignInThatCannotBeIdentifiedYetIsAskedAgainWhileTheDeviceCarriesOn() {
        awaitSyncing()

        completeSignIn(null)

        composeRule.waitUntil(timeoutMillis = 10_000) { meAskedAt.get() != 0L }
        SystemClock.sleep(ME_DELAY_MILLIS + SETTLE_MILLIS)
        assertEquals("the device's own tokens are untouched", OLD_TOKEN, tokenStore.accessToken())
        assertEquals("old-refresh", tokenStore.refreshToken())
        assertEquals(PREVIOUS.sub, store.identity.current()?.sub)
        assertEquals("the sign-in's token was not used", emptyList<String>(), usedTheNewToken())

        // The server is back. Any answer it now gives was asked for no
        // earlier than this, and comes no sooner than its delay.
        val identifiedNoSoonerThan = SystemClock.elapsedRealtime() + ME_DELAY_MILLIS
        signsInAs = PREVIOUS

        composeRule.waitUntil(timeoutMillis = 30_000) { tokenStore.accessToken() == NEW_TOKEN }
        assertEquals("new-refresh", tokenStore.refreshToken())
        assertTrue("/me was asked again", meAsks.get() >= 2)
        assertEquals("the code was exchanged once: no second sign-in", 1, tokenRequests.get())
        composeRule.waitUntil(timeoutMillis = 20_000) { usedTheNewToken().contains(PAGE_CHANNEL) }
        assertEquals(
            "nothing used the sign-in's token before /me answered",
            emptyList<String>(),
            usesOfTheNewToken.filter { (_, at) -> at < identifiedNoSoonerThan }.map { it.first },
        )
    }

    // The server refuses the sign-in's token itself (401). Asking again
    // cannot help, so the sign-in is dropped instead of its dead token being
    // sent on the backoff schedule for as long as the activity lives.
    @Test
    fun aSignInWhoseTokenIsRefusedIsDroppedAndNotAskedAgain() {
        awaitSyncing()
        meFailsWith = 401

        completeSignIn(null)

        composeRule.waitUntil(timeoutMillis = 10_000) { meAskedAt.get() != 0L }
        // Past the answer and the first two backoff steps (1 s, 2 s): a
        // sign-in still held would have asked again by now.
        SystemClock.sleep(ME_DELAY_MILLIS + REFUSED_WINDOW_MILLIS)
        assertEquals("/me was asked once", 1, meAsks.get())
        assertEquals("the device's own tokens are untouched", OLD_TOKEN, tokenStore.accessToken())
        assertEquals("old-refresh", tokenStore.refreshToken())
        assertEquals(PREVIOUS.sub, store.identity.current()?.sub)
        assertEquals("the sign-in's token was never used", emptyList<String>(), usedTheNewToken())
    }

    // Delete and continue after a real sign-in: the new identity's tokens
    // are stored only once the previous identity's data is gone, so they
    // never reach its page.
    @Test
    fun deleteAndContinueStoresTheNewIdentitysTokensOnlyAfterTheReset() {
        awaitSyncing()
        completeSignIn(NEXT)
        awaitTag("identity-switch-dialog")
        assertEquals(emptyList<String>(), usedTheNewToken())

        val confirmedAt = SystemClock.elapsedRealtime()
        composeRule.onNodeWithTag("identity-switch-delete").performClick()

        // The tokens are the last thing the takeover stores.
        composeRule.waitUntil(timeoutMillis = 10_000) { tokenStore.accessToken() == NEW_TOKEN }
        assertEquals("new-refresh", tokenStore.refreshToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)
        assertEquals("the previous identity's changes are gone", 0, store.outbox.read.unsyncedCount())
        awaitTag("create-page-button")
        // The new identity's library loads with its token: sync is running.
        composeRule.waitUntil(timeoutMillis = 10_000) { usedTheNewToken().contains("/api/v10/pages") }
        assertEquals(
            "nothing used the new token before the user confirmed",
            emptyList<String>(),
            usesOfTheNewToken.filter { (_, at) -> at < confirmedAt }.map { it.first },
        )
        assertTrue("the previous identity's page never saw the new token", PAGE_CHANNEL !in usedTheNewToken())
    }

    // Signed in from the device, with the owed page being retried.
    private fun awaitSyncing() {
        composeRule.waitUntil(timeoutMillis = 10_000) { pageUpgrades.get() >= 1 }
    }

    // A browser sign-in as [profile] completes; null and `/me` fails.
    private fun completeSignIn(profile: MeProfile?) {
        signsInAs = profile
        val tokenEndpoint = server.url("/token").toString()
        composeRule.runOnUiThread { composeRule.activity.completeSignIn(tokenEndpoint) }
    }

    private fun usedTheNewToken(): List<String> = usesOfTheNewToken.map { it.first }

    private fun awaitTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val withTheNewToken = request.headers["Authorization"] == "Bearer $NEW_TOKEN"
                if (withTheNewToken && path == "/api/v10/me") {
                    meAskedAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    meAsks.incrementAndGet()
                    return whoSignedIn()
                }
                if (withTheNewToken) usesOfTheNewToken += path to SystemClock.elapsedRealtime()
                return when (path) {
                    "/token" -> {
                        tokenRequests.incrementAndGet()
                        json("""{"access_token":"$NEW_TOKEN","refresh_token":"new-refresh","expires_in":3600}""")
                    }
                    "/api/v10/me" -> json("""{"sub":"${PREVIOUS.sub}","email":"${PREVIOUS.email}"}""")
                    // The page is the previous identity's: another's library is empty.
                    "/api/v10/pages" -> {
                        val pages = if (withTheNewToken && signsInAs != PREVIOUS) JSONArray() else JSONArray().put(pageJson())
                        json(JSONObject().put("pages", pages).toString())
                    }
                    "/api/v10/realtime" -> MockResponse.Builder().webSocketUpgrade(answeringCloses()).build()
                    PAGE_CHANNEL -> {
                        pageUpgrades.incrementAndGet()
                        MockResponse(code = 503)
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }

    // `/me` for the sign-in's token, answered late.
    private fun whoSignedIn(): MockResponse {
        val profile = signsInAs
        val answer =
            if (profile == null) {
                MockResponse.Builder().code(meFailsWith)
            } else {
                MockResponse
                    .Builder()
                    .code(200)
                    .body("""{"sub":"${profile.sub}","email":"${profile.email}"}""")
                    .addHeader("Content-Type", "application/json")
            }
        return answer.headersDelay(ME_DELAY_MILLIS, TimeUnit.MILLISECONDS).build()
    }

    private fun pageJson(): JSONObject =
        JSONObject()
            .put("id", PAGE.id)
            .put("title", PAGE.title)
            .put("created_at", PAGE.createdAt)
            .put("updated_at", PAGE.updatedAt)
            .put("paper", "none")

    private fun answeringCloses() =
        object : WebSocketListener() {
            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(code, reason)
            }
        }

    private fun json(body: String): MockResponse =
        MockResponse
            .Builder()
            .code(200)
            .body(body)
            .addHeader("Content-Type", "application/json")
            .build()

    private companion object {
        const val OLD_TOKEN = "old-access"
        const val NEW_TOKEN = "new-access"
        const val RETRY_WINDOW_MILLIS = 9_000L

        // Longer than the page's first two backoff steps, so the device's
        // own sync retries while `/me` is out.
        const val ME_DELAY_MILLIS = 4_000L

        // Longer than the first two backoff steps after a failed `/me`.
        const val REFUSED_WINDOW_MILLIS = 5_000L

        // For a late answer to be acted on.
        const val SETTLE_MILLIS = 1_000L
        val PREVIOUS = MeProfile(sub = "previous-user", email = "previous@example.com")
        val NEXT = MeProfile(sub = "next-user", email = "next@example.com")
        val PAGE =
            PageSummary(
                id = "page_owed",
                title = "Owed",
                createdAt = "2026-11-28T00:00:00Z",
                updatedAt = "2026-11-28T00:00:00Z",
            )
        val PAGE_CHANNEL = "/api/v10/pages/${PAGE.id}/realtime"
    }
}
