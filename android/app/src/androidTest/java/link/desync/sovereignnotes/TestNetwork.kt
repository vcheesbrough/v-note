package link.desync.sovereignnotes

import android.util.Log
import link.desync.sovereignnotes.net.Endpoints
import link.desync.sovereignnotes.net.HttpClients
import link.desync.sovereignnotes.net.LoopbackOnlyGuard
import link.desync.sovereignnotes.net.NonLoopbackHostException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import java.util.Collections

/**
 * Keeps instrumented tests off the network (#464). Installed by [SovereignNotesTestRunner]
 * before the Application starts:
 *
 * - **The app's own defaults are pointed at loopback.** [Endpoints.serverBaseUrl]
 *   is what client telemetry fetches its config from and what an activity
 *   launched without an injected `apiClientFactory` talks to. Nothing listens on
 *   [SERVER_BASE_URL], so those calls fail at once, on the device, instead of
 *   polling the real dev deployment with a test's fake token.
 * - **Everything else is refused, loudly.** Every client built through
 *   [HttpClients] — REST, both WebSockets, `/health`, thumbnails, telemetry, the
 *   token endpoint and AppAuth's discovery — carries [guard], which rejects any
 *   host that is not loopback before it resolves or connects. A refusal is
 *   logged and then crashes the test process from a fresh thread, so the
 *   runner reports the running test as failed with the refused URL: an
 *   `IOException` alone would be swallowed by code that treats network failure
 *   as normal (telemetry does, by design).
 *
 * - **The version handshake is answered here** (#404), as a server serving
 *   v10, so a test's `MockWebServer` is asked only what the test scripts. See
 *   [answersHandshake]. So are the user's drawing settings (#260): see
 *   [answersDrawingSettings].
 *
 * A test that wants to see a refusal without the crash wraps it in
 * [collectViolations]. The `DensePageSeeder` measurement fixture, which targets
 * a real environment on purpose, calls [allowRealNetworkForMeasurement].
 */
object TestNetwork {
    // Loopback, and the discard port: nothing in an emulator listens there.
    const val SERVER_BASE_URL = "http://127.0.0.1:9"

    private const val TAG = "SovereignNotesTestNetwork"

    private const val DEFAULT_DRAWING_SETTINGS =
        """{"revision":0,"tools":[{"id":"pen","style":{"tool_kind":"solid_round","style_version":2,""" +
            """"parameters":{"color":"#006400","width":4.0,"cap_style":"round","join_style":"round"}}}],"new_page_paper":"none"}"""

    val guard = LoopbackOnlyGuard(::onViolation)

    @Volatile
    private var collected: MutableList<NonLoopbackHostException>? = null

    fun install() {
        Endpoints.serverBaseUrl = SERVER_BASE_URL
        HttpClients.hostGuard = guard
        HttpClients.localAnswer = { request -> answerHandshake(request) ?: answerDrawingSettings(request) }
    }

    /**
     * Whether the version handshake (`POST /api/versions`, #404) is answered
     * here — "the server serves v10" — instead of reaching a test's server.
     * True for every test but the ones about negotiation: their scripted
     * servers then see only the calls they script, on v10's routes.
     */
    @Volatile
    var answersHandshake = true

    /** Runs [block] with the handshake reaching the server under test. */
    fun <T> withRealHandshake(block: () -> T): T {
        answersHandshake = false
        try {
            return block()
        } finally {
            answersHandshake = true
        }
    }

    private fun answerHandshake(request: Request): Response? {
        if (!answersHandshake || request.url.encodedPath != "/api/versions") return null
        return ok(request, """{"versions":[{"version":"v10"}]}""")
    }

    /**
     * Whether the user's drawing settings (`/api/v10/settings/drawing`, #260)
     * are answered here instead of reaching a test's server. True for every
     * test but the ones about the settings: the app reads them whenever it
     * comes online, and a scripted server that does not know the route would
     * answer 404 and turn every test's sync status to a failure.
     *
     * What answers is a server in miniature: a new user's defaults, and each
     * update applied on top, so a pen a test picks stays picked. Started over
     * for every test ([resetDrawingSettings]).
     */
    @Volatile
    var answersDrawingSettings = true

    // Guarded by [settingsLock], never by this object's own monitor:
    // [collectViolations] holds that one for as long as its block runs, and
    // every request of every client passes through here on its way to the
    // guard — one that waited for it would never be refused in time.
    private val settingsLock = Any()
    private var drawingSettings = JSONObject(DEFAULT_DRAWING_SETTINGS)

    fun resetDrawingSettings() {
        synchronized(settingsLock) { drawingSettings = JSONObject(DEFAULT_DRAWING_SETTINGS) }
        answersDrawingSettings = true
    }

    private fun answerDrawingSettings(request: Request): Response? {
        if (!answersDrawingSettings || request.url.encodedPath != "/api/v10/settings/drawing") return null
        val answer =
            synchronized(settingsLock) {
                if (request.method == "PATCH") {
                    val update = JSONObject(Buffer().also { request.body?.writeTo(it) }.readUtf8())
                    update.optJSONArray("tools")?.let { drawingSettings.put("tools", it) }
                    if (update.has("new_page_paper")) drawingSettings.put("new_page_paper", update.getString("new_page_paper"))
                    drawingSettings.put("revision", drawingSettings.getLong("revision") + 1)
                }
                drawingSettings.toString()
            }
        return ok(request, answer)
    }

    private fun ok(
        request: Request,
        json: String,
    ): Response =
        Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(json.toResponseBody("application/json".toMediaType()))
            .build()

    /** Runs [block], returning the refusals it caused instead of crashing on them. */
    @Synchronized
    fun collectViolations(block: () -> Unit): List<NonLoopbackHostException> {
        val violations = Collections.synchronizedList(mutableListOf<NonLoopbackHostException>())
        collected = violations
        try {
            block()
        } finally {
            collected = null
        }
        return synchronized(violations) { violations.toList() }
    }

    /**
     * Lifts the guard for the rest of this process. Only for a measurement
     * fixture run by hand against a real environment, never for a test.
     */
    fun allowRealNetworkForMeasurement() {
        Log.w(TAG, "network guard lifted for a measurement fixture: requests may leave the device")
        guard.allowAnyHost = true
    }

    private fun onViolation(refusal: NonLoopbackHostException) {
        Log.e(TAG, refusal.message, refusal)
        collected?.let { violations ->
            violations += refusal
            return
        }
        val failure =
            AssertionError(
                "${refusal.message} — an instrumented test must talk to a MockWebServer on loopback, " +
                    "not a real host. The cause's stack trace shows the caller.",
                refusal,
            )
        Thread({ throw failure }, "sovereign-notes-network-guard").start()
    }
}
