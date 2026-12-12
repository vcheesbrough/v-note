package link.desync.sovereignnotes

import android.os.SystemClock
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
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The device and the server for a sign-in that an activity is recreated in
 * the middle of (#676): what the device holds before the activity starts,
 * and a server that exchanges the code, says who signed in — late, or not at
 * all — and records everything that carried the sign-in's token.
 *
 * Put it outside the rule that launches the activity.
 */
internal class SignInEnvironment(
    // What the device holds when the named test starts.
    private val holds: (methodName: String) -> Held,
) : TestRule {
    enum class Held {
        // Signed out, nothing stored.
        Nothing,

        // [PREVIOUS], signed in, with a page and nothing owed.
        AnIdentity,

        // [PREVIOUS], signed in, with a change to its page still owed: a
        // different identity signing in is warned about it.
        AnIdentityOwing,
    }

    private val server = MockWebServer()
    private var apiClient: ApiClient? = null
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    val store: LocalStore get() = LocalStore.shared(context)
    lateinit var tokenStore: TokenStore
        private set

    // Who `/me` says the sign-in's token belongs to; null fails the call.
    @Volatile
    var signsInAs: MeProfile? = NEXT

    // How late `/me` answers the sign-in's token, and the token endpoint
    // the code.
    @Volatile
    var meDelayMillis = 0L

    @Volatile
    var tokenDelayMillis = 0L

    // The token endpoint refuses the code's exchange.
    @Volatile
    var tokenFails = false

    // When `/me` was asked with the sign-in's token, each time.
    val meAskedAt = CopyOnWriteArrayList<Long>()
    val tokenRequests = AtomicInteger()

    // Attempts at the owed page's channel: the device's own sync at work.
    val pageUpgrades = AtomicInteger()

    // Everything but `/me` that carried the sign-in's token, and when.
    val usesOfTheNewToken = ConcurrentLinkedQueue<Pair<String, Long>>()

    val tokenEndpoint: String get() = server.url("/token").toString()

    fun usedTheNewToken(): List<String> = usesOfTheNewToken.map { it.first }

    // What carried the sign-in's token before [elapsedRealtime].
    fun usedTheNewTokenBefore(elapsedRealtime: Long): List<String> =
        usesOfTheNewToken.filter { (_, at) -> at < elapsedRealtime }.map { it.first }

    override fun apply(
        base: Statement,
        description: Description,
    ): Statement =
        object : Statement() {
            override fun evaluate() {
                server.dispatcher = dispatcher()
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                val serverUrl = server.url("/").toString().removeSuffix("/")
                tokenStore = TokenStore(context)
                tokenStore.clear()
                // No sign-in is out with the browser until a test starts one.
                pendingAuthorization().clear()
                seed(holds(description.methodName))
                MainActivity.apiClientFactory = { tokens, authRepository ->
                    // The identity provider cannot be reached from a test.
                    object : ApiClient by OkHttpApiClient(serverUrl, tokens, authRepository) {
                        override suspend fun refreshSession(): Boolean = false
                    }.also { apiClient = it }
                }
                try {
                    base.evaluate()
                } finally {
                    MainActivity.apiClientFactory = null
                    apiClient?.shutdown()
                    tokenStore.clear()
                    pendingAuthorization().clear()
                    server.close()
                }
            }
        }

    private fun seed(held: Held) {
        if (held == Held.Nothing) return
        store.identity.save(PREVIOUS)
        store.library.write(listOf(PAGE))
        tokenStore.saveTokens(OLD_TOKEN, "old-refresh", System.currentTimeMillis() / 1000 + 3600)
        if (held == Held.AnIdentityOwing) {
            store.outbox.enqueue(
                PAGE.id,
                Edit.Batch("batch_owed", listOf(Stroke(points = listOf(StrokePoint(1.0, 2.0, 0))))),
            )
        }
    }

    private fun dispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val withTheNewToken = request.headers["Authorization"] == "Bearer $NEW_TOKEN"
                if (withTheNewToken && path == "/api/v10/me") {
                    meAskedAt += SystemClock.elapsedRealtime()
                    return whoSignedIn()
                }
                if (withTheNewToken) usesOfTheNewToken += path to SystemClock.elapsedRealtime()
                return when (path) {
                    "/token" -> {
                        tokenRequests.incrementAndGet()
                        val answer =
                            if (tokenFails) {
                                MockResponse.Builder().code(500)
                            } else {
                                json("""{"access_token":"$NEW_TOKEN","refresh_token":"$NEW_REFRESH","expires_in":3600}""")
                            }
                        answer
                            .headersDelay(tokenDelayMillis, TimeUnit.MILLISECONDS)
                            .build()
                    }
                    "/api/v10/me" -> json("""{"sub":"${PREVIOUS.sub}","email":"${PREVIOUS.email}"}""").build()
                    // The page is the previous identity's: another's library is empty.
                    "/api/v10/pages" -> {
                        val pages = if (withTheNewToken && signsInAs != PREVIOUS) JSONArray() else JSONArray().put(pageJson())
                        json(JSONObject().put("pages", pages).toString()).build()
                    }
                    "/api/v10/realtime" -> MockResponse.Builder().webSocketUpgrade(answeringCloses()).build()
                    // Cannot be reached, so the device keeps retrying it.
                    PAGE_CHANNEL -> {
                        pageUpgrades.incrementAndGet()
                        MockResponse(code = 503)
                    }
                    else -> MockResponse(code = 404)
                }
            }
        }

    // `/me` for the sign-in's token.
    private fun whoSignedIn(): MockResponse {
        val profile = signsInAs
        val answer =
            if (profile == null) {
                MockResponse.Builder().code(500)
            } else {
                json("""{"sub":"${profile.sub}","email":"${profile.email}"}""")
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

    companion object {
        const val OLD_TOKEN = "old-access"
        const val NEW_TOKEN = "new-access"
        const val NEW_REFRESH = "new-refresh"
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
