package link.desync.vnote

import android.os.SystemClock
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import link.desync.vnote.api.ApiClient
import link.desync.vnote.api.OkHttpApiClient
import link.desync.vnote.auth.TokenStore
import link.desync.vnote.model.MeProfile
import link.desync.vnote.model.PageSummary
import link.desync.vnote.store.LocalStore
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * #671: a sign-in's tokens are held outside the store until `/me` has said
 * whose they are and the app has decided what that does to this install.
 * These are the paths from a completed sign-in that no dialog is part of;
 * the identity-switch dialog's are IdentitySwitchWhileSyncingInstrumentedTest.
 *
 * The sign-in is delivered as AppAuth delivers it ([completeSignIn]), as
 * [NEXT]. A request carrying its token is recorded.
 */
@RunWith(AndroidJUnit4::class)
class SignInIdentityInstrumentedTest {
    private lateinit var server: MockWebServer
    private lateinit var tokenStore: TokenStore
    private var apiClient: ApiClient? = null
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = LocalStore.shared(context)

    // Whether `/me` fails for the sign-in's token, and how late it answers.
    @Volatile
    private var meFails = false

    @Volatile
    private var meDelayMillis = 0L

    // When `/me` was first asked with the sign-in's token, or 0 before that.
    private val meAskedAt = AtomicLong()
    private val meAsks = AtomicInteger()
    private val tokenRequests = AtomicInteger()

    // Everything but `/me` that carried the sign-in's token, and when.
    private val usesOfTheNewToken = ConcurrentLinkedQueue<Pair<String, Long>>()

    // Seeds the device before the activity starts. A test whose name says
    // the device holds an identity gets [PREVIOUS], signed in, with a page
    // and nothing owed; the others start signed out with nothing stored.
    private val environmentRule =
        TestRule { base, description ->
            object : Statement() {
                override fun evaluate() {
                    server = MockWebServer()
                    server.dispatcher = dispatcher()
                    server.start(InetAddress.getByName("127.0.0.1"), 0)
                    val serverUrl = server.url("/").toString().removeSuffix("/")
                    tokenStore = TokenStore(context)
                    tokenStore.clear()
                    if (description.methodName.startsWith("aDifferentIdentity")) {
                        store.identity.save(PREVIOUS)
                        store.library.write(listOf(PAGE))
                        tokenStore.saveTokens(OLD_TOKEN, "old-refresh", System.currentTimeMillis() / 1000 + 3600)
                    }
                    MainActivity.apiClientFactory = { tokens, authRepository ->
                        OkHttpApiClient(serverUrl, tokens, authRepository).also { apiClient = it }
                    }
                    try {
                        base.evaluate()
                    } finally {
                        MainActivity.apiClientFactory = null
                        apiClient?.shutdown()
                        tokenStore.clear()
                        server.close()
                    }
                }
            }
        }

    private val composeRule = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(SnapshotThreadGuard()).around(environmentRule).around(composeRule)

    // Signed out, and `/me` fails after the sign-in: nothing is stored, and
    // Retry asks `/me` again with the tokens it was given — no second trip
    // through the browser.
    @Test
    fun signedOutAFailedProfileCheckKeepsTheSignInForRetry() {
        awaitText("Sign in to continue")
        meFails = true

        completeSignIn()

        awaitText("HTTP 500", substring = true)
        assertNull("an unidentified sign-in is not stored", tokenStore.accessToken())
        assertNull(store.identity.current())

        meFails = false
        composeRule.onNodeWithText("Retry").performClick()

        awaitTag("create-page-button")
        assertEquals(NEW_TOKEN, tokenStore.accessToken())
        assertEquals("new-refresh", tokenStore.refreshToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)
        assertEquals("/me was asked again", 2, meAsks.get())
        assertEquals("the code was exchanged once: no second sign-in", 1, tokenRequests.get())
    }

    // A different identity signs in and the device owes nothing: the install
    // starts over without asking, and the new tokens are stored only then —
    // nothing carries them while `/me` is out.
    @Test
    fun aDifferentIdentityWithNothingOwedTakesOverOnlyOnceIdentified() {
        awaitTag("create-page-button")
        meDelayMillis = ME_DELAY_MILLIS

        completeSignIn()

        // The tokens are the last thing the takeover stores.
        composeRule.waitUntil(timeoutMillis = 15_000) { tokenStore.accessToken() == NEW_TOKEN }
        assertEquals("new-refresh", tokenStore.refreshToken())
        assertEquals(NEXT.sub, store.identity.current()?.sub)
        assertTrue("the previous identity's library is gone", store.library.pages().none { it.id == PAGE.id })
        // The new identity's library loads with its token: sync is running.
        composeRule.waitUntil(timeoutMillis = 10_000) { usesOfTheNewToken.any { it.first == "/api/pages" } }
        // `/me` answers no sooner than its delay after it was asked.
        val decidedNoSoonerThan = meAskedAt.get() + ME_DELAY_MILLIS
        assertEquals(
            "nothing used the sign-in's token before /me answered",
            emptyList<String>(),
            usesOfTheNewToken.filter { (_, at) -> at < decidedNoSoonerThan }.map { it.first },
        )
    }

    // The activity is recreated (a rotation) while `/me` is out. The
    // instance that asked is gone, and so are its sync and library: it must
    // not store the tokens or sign anyone in. The sign-in is dropped, which
    // changes nothing.
    @Test
    fun anActivityThatWentAwayDoesNotAdoptTheSignIn() {
        awaitText("Sign in to continue")
        meDelayMillis = ME_DELAY_MILLIS
        completeSignIn()
        composeRule.waitUntil(timeoutMillis = 10_000) { meAskedAt.get() != 0L }

        composeRule.activityRule.scenario.recreate()

        SystemClock.sleep(ME_DELAY_MILLIS + SETTLE_MILLIS)
        assertNull("nothing was stored", tokenStore.accessToken())
        assertNull(store.identity.current())
        assertEquals(emptyList<String>(), usesOfTheNewToken.map { it.first })
        awaitText("Sign in to continue")
    }

    private fun completeSignIn() {
        val tokenEndpoint = server.url("/token").toString()
        composeRule.runOnUiThread { composeRule.activity.completeSignIn(tokenEndpoint) }
    }

    private fun awaitTag(tag: String) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitText(
        text: String,
        substring: Boolean = false,
    ) {
        composeRule.waitUntil(timeoutMillis = 10_000) {
            composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val withTheNewToken = request.headers["Authorization"] == "Bearer $NEW_TOKEN"
                if (withTheNewToken && path == "/api/me") {
                    meAskedAt.compareAndSet(0L, SystemClock.elapsedRealtime())
                    meAsks.incrementAndGet()
                    return whoSignedIn()
                }
                if (withTheNewToken) usesOfTheNewToken += path to SystemClock.elapsedRealtime()
                return when (path) {
                    "/token" -> {
                        tokenRequests.incrementAndGet()
                        json("""{"access_token":"$NEW_TOKEN","refresh_token":"new-refresh","expires_in":3600}""").build()
                    }
                    "/api/me" -> json("""{"sub":"${PREVIOUS.sub}","email":"${PREVIOUS.email}"}""").build()
                    // The page is the previous identity's.
                    "/api/pages" -> {
                        val pages = if (withTheNewToken) JSONArray() else JSONArray().put(pageJson())
                        json(JSONObject().put("pages", pages).toString()).build()
                    }
                    "/api/realtime" -> MockResponse.Builder().webSocketUpgrade(answeringCloses()).build()
                    else -> MockResponse(code = 404)
                }
            }
        }

    // `/me` for the sign-in's token.
    private fun whoSignedIn(): MockResponse {
        val answer =
            if (meFails) {
                MockResponse.Builder().code(500)
            } else {
                json("""{"sub":"${NEXT.sub}","email":"${NEXT.email}"}""")
            }
        return answer.headersDelay(meDelayMillis, TimeUnit.MILLISECONDS).build()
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

    private fun json(body: String): MockResponse.Builder =
        MockResponse
            .Builder()
            .code(200)
            .body(body)
            .addHeader("Content-Type", "application/json")

    private companion object {
        const val OLD_TOKEN = "old-access"
        const val NEW_TOKEN = "new-access"

        // Long enough for anything that would use a stored token to do so.
        const val ME_DELAY_MILLIS = 3_000L

        // For a late answer to be acted on.
        const val SETTLE_MILLIS = 1_000L
        val PREVIOUS = MeProfile(sub = "previous-user", email = "previous@example.com")
        val NEXT = MeProfile(sub = "next-user", email = "next@example.com")
        val PAGE =
            PageSummary(
                id = "page_held",
                title = "Held",
                createdAt = "2026-11-28T00:00:00Z",
                updatedAt = "2026-11-28T00:00:00Z",
            )
    }
}
