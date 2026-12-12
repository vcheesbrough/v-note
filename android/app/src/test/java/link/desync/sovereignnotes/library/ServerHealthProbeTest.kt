package link.desync.sovereignnotes.library

import kotlinx.coroutines.runBlocking
import link.desync.sovereignnotes.sync.ConnectionProblem
import link.desync.sovereignnotes.sync.ErrorClass
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.UnknownHostException

/**
 * The menu's `/health` verdict (#186): a transient failure — a dev redeploy's
 * 404/502 window, a phone without a route yet — is retried rather than
 * reported, and only a failure that outlasts every retry is shown.
 */
class ServerHealthProbeTest {
    private val sleeps = mutableListOf<Long>()

    private fun probe(results: List<Result<Unit>>): Pair<ServerHealthProbe, () -> Int> {
        var calls = 0
        val probe =
            ServerHealthProbe(
                baseUrl = BASE_URL,
                check = { results[minOf(calls++, results.lastIndex)] },
                retryDelaysMillis = listOf(1L, 2L, 4L),
                sleep = { sleeps += it },
            )
        return probe to { calls }
    }

    @Test
    fun aHealthyServerIsReportedWithoutRetrying() {
        val (probe, calls) = probe(listOf(Result.success(Unit)))

        assertEquals(ServerHealth.Healthy(BASE_URL), runBlocking { probe.probe() })
        assertEquals(1, calls())
        assertEquals(emptyList<Long>(), sleeps)
    }

    @Test
    fun aDeployWindowFailureIsRetriedAndNotReported() {
        val (probe, calls) = probe(listOf(httpFailure(404), httpFailure(502), Result.success(Unit)))

        assertEquals(ServerHealth.Healthy(BASE_URL), runBlocking { probe.probe() })
        assertEquals(3, calls())
        assertEquals(listOf(1L, 2L), sleeps)
    }

    @Test
    fun aFailureThatOutlastsEveryRetryIsReportedWithItsLastReason() {
        val (probe, calls) = probe(listOf(httpFailure(502), httpFailure(503)))

        assertEquals(ServerHealth.Unhealthy("HTTP 503"), runBlocking { probe.probe() })
        assertEquals(4, calls())
        assertEquals(listOf(1L, 2L, 4L), sleeps)
    }

    @Test
    fun aTransportErrorIsReportedByItsMessage() {
        val (probe, _) = probe(listOf(Result.failure(UnknownHostException("Unable to resolve host"))))

        assertEquals(ServerHealth.Unhealthy("Unable to resolve host"), runBlocking { probe.probe() })
    }

    @Test
    fun aTransportErrorWithoutAMessageIsReportedByItsType() {
        val (probe, _) = probe(listOf(Result.failure(UnknownHostException())))

        assertEquals(ServerHealth.Unhealthy("UnknownHostException"), runBlocking { probe.probe() })
    }

    @Test
    fun labelsMatchWhatTheMenuHasAlwaysShown() {
        assertEquals("Checking server health…", ServerHealth.Checking.label)
        assertEquals("Server healthy at $BASE_URL", ServerHealth.Healthy(BASE_URL).label)
        assertEquals("Health check failed: HTTP 502", ServerHealth.Unhealthy("HTTP 502").label)
    }

    @Test
    fun onlineTheLineIsTheVerdict() {
        for (health in listOf(ServerHealth.Checking, ServerHealth.Healthy(BASE_URL), ServerHealth.Unhealthy("HTTP 502"))) {
            assertEquals(health.label, health.lineGiven(offline = null))
        }
    }

    /**
     * #657: while the last attempt to sync failed, a healthy verdict — kept
     * up through a re-probe, and perhaps from before the failure — is not
     * shown. A check under way and a failed one still say what they are.
     */
    @Test
    fun offlineTheLineNeverClaimsHealthy() {
        val offline = ConnectionProblem("sovereign-notes-dev.example", ErrorClass.OFFLINE, correlationId = null, atMillis = 0)

        assertEquals("Can't sync with sovereign-notes-dev.example: offline", ServerHealth.Healthy(BASE_URL).lineGiven(offline))
        assertEquals("Checking server health…", ServerHealth.Checking.lineGiven(offline))
        assertEquals("Health check failed: HTTP 502", ServerHealth.Unhealthy("HTTP 502").lineGiven(offline))
    }

    /**
     * #657 review: a failure in which the server answered — an HTTP status,
     * a page channel's error code — is said as what it was, not as the host
     * being out of reach.
     */
    @Test
    fun aFailureTheServerAnsweredIsNotCalledUnreachable() {
        val answered = ConnectionProblem("sovereign-notes-dev.example", ErrorClass.http(503), correlationId = "req-1", atMillis = 0)
        val pageGone = ConnectionProblem("sovereign-notes-dev.example", ErrorClass.PAGE_DELETED, correlationId = null, atMillis = 0)

        assertEquals("Can't sync with sovereign-notes-dev.example: HTTP 503", ServerHealth.Healthy(BASE_URL).lineGiven(answered))
        assertEquals("Can't sync with sovereign-notes-dev.example: page_deleted", ServerHealth.Healthy(BASE_URL).lineGiven(pageGone))
    }

    private fun httpFailure(code: Int): Result<Unit> = Result.failure(IllegalStateException("HTTP $code"))

    private companion object {
        const val BASE_URL = "https://sovereign-notes-dev.example"
    }
}
