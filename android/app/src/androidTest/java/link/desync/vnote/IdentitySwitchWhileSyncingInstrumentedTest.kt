package link.desync.vnote

import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.vnote.api.ApiClient
import link.desync.vnote.api.OkHttpApiClient
import link.desync.vnote.auth.TokenStore
import link.desync.vnote.model.MeProfile
import link.desync.vnote.model.PageSummary
import link.desync.vnote.model.Stroke
import link.desync.vnote.model.StrokePoint
import link.desync.vnote.store.Edit
import link.desync.vnote.store.LocalStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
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

    // When `/me` was first asked with the sign-in's token, or 0 before that.
    private val meAskedAt = AtomicLong()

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

    // `/me` fails after the sign-in: nobody knows whose the tokens are, so
    // they are dropped, and the device's identity syncs on as it was.
    @Test
    fun aSignInThatCannotBeIdentifiedLeavesTheDeviceAsItWas() {
        awaitSyncing()

        completeSignIn(null)

        composeRule.waitUntil(timeoutMillis = 10_000) { meAskedAt.get() != 0L }
        SystemClock.sleep(ME_DELAY_MILLIS)
        val upgradesAfterTheFailure = pageUpgrades.get()
        composeRule.waitUntil(timeoutMillis = 20_000) { pageUpgrades.get() > upgradesAfterTheFailure }
        assertEquals(OLD_TOKEN, tokenStore.accessToken())
        assertEquals("old-refresh", tokenStore.refreshToken())
        assertEquals(PREVIOUS.sub, store.identity.current()?.sub)
        assertEquals("the sign-in's token was never used", emptyList<String>(), usedTheNewToken())
    }

    // Signed in from the device, with the owed page being retried.
    private fun awaitSyncing() {
        composeRule.waitUntil(timeoutMillis = 10_000) { pageUpgrades.get() >= 1 }
    }

    // A browser sign-in as [profile] completes: the redirect AppAuth hands
    // the activity, carrying a code for the token endpoint.
    private fun completeSignIn(profile: MeProfile?) {
        signsInAs = profile
        val provider =
            AuthorizationServiceConfiguration(
                Uri.parse("https://auth.example.test/authorize"),
                Uri.parse(server.url("/token").toString()),
            )
        val request =
            AuthorizationRequest
                .Builder(provider, "v-note-dev", ResponseTypeValues.CODE, Uri.parse("https://v-notes-dev.desync.link/auth/mobile/callback"))
                .build()
        val completed =
            AuthorizationResponse
                .Builder(request)
                .setState(request.state)
                .setAuthorizationCode("auth-code")
                .build()
                .toIntent()
                .setAction(MainActivity.AUTH_COMPLETED_ACTION)
        composeRule.runOnUiThread {
            val activity = composeRule.activity
            val launchedWith = activity.intent
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, completed)
            // The activity keeps the redirect as its intent, and the test
            // rule only follows an activity that still has the intent it was
            // launched with: without this it never sees the activity close.
            activity.intent = launchedWith
        }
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
                if (withTheNewToken && path == "/api/me") {
                    meAskedAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    return whoSignedIn()
                }
                if (withTheNewToken) usesOfTheNewToken += path to SystemClock.elapsedRealtime()
                return when (path) {
                    "/token" ->
                        json("""{"access_token":"$NEW_TOKEN","refresh_token":"new-refresh","expires_in":3600}""")
                    "/api/me" -> json("""{"sub":"${PREVIOUS.sub}","email":"${PREVIOUS.email}"}""")
                    "/api/pages" -> json(JSONObject().put("pages", JSONArray().put(pageJson())).toString())
                    "/api/realtime" -> MockResponse.Builder().webSocketUpgrade(answeringCloses()).build()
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
                MockResponse.Builder().code(500)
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
        val PREVIOUS = MeProfile(sub = "previous-user", email = "previous@example.com")
        val NEXT = MeProfile(sub = "next-user", email = "next@example.com")
        val PAGE =
            PageSummary(
                id = "page_owed",
                title = "Owed",
                createdAt = "2026-11-28T00:00:00Z",
                updatedAt = "2026-11-28T00:00:00Z",
            )
        val PAGE_CHANNEL = "/api/pages/${PAGE.id}/realtime"
    }
}
