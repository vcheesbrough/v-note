package link.desync.sovereignnotes.library

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Which thread the health verdict is written on (#465).
 *
 * The monitor runs in a composition's scope and the real probe hops to
 * `Dispatchers.IO`. Under the Compose test harness that scope resumes a
 * coroutine wherever it was woken, so the verdict — and the `collectAsState`
 * that reads it — landed on an IO worker, and the instrumented suite failed
 * with "Detected multithreaded access to SnapshotStateObserver". Here a
 * single named thread stands in for the main thread, the scope is
 * `Unconfined` as the harness's is, and the collector is `Unconfined` as
 * `collectAsState`'s effectively was, so it runs on whichever thread wrote
 * the value.
 *
 * The probe's IO work is held until [ServerHealthMonitor.check] has returned
 * on the "UI" thread and that thread has run what it queued (#677). Without that hold the IO block could finish
 * before the caller reached its suspension point, and `withContext` then
 * returns on the calling thread without ever resuming from the IO worker —
 * so the unpinned control sometimes saw the verdict on the "UI" thread. A
 * real request is far slower than that window; the hold makes every run take
 * the resume-from-IO path the pinned context exists to undo.
 */
class ServerHealthMonitorThreadTest {
    private val uiExecutor = Executors.newSingleThreadExecutor { Thread(it, UI_THREAD) }
    private val ui = uiExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
        ui.close()
    }

    @Test
    fun theVerdictIsWrittenOnTheStateContextAfterAnIoProbe() {
        val writes = verdictThreads(stateContext = ui, result = Result.success(Unit))

        assertEquals(listOf(UI_THREAD), writes)
    }

    @Test
    fun aFailureIsReportedAndWrittenOnTheStateContext() {
        val givenUpOn = Collections.synchronizedList(mutableListOf<String>())

        val writes =
            verdictThreads(
                stateContext = ui,
                result = Result.failure(IllegalStateException("HTTP 404")),
                onGiveUp = { givenUpOn += currentThreadName() },
            )

        assertEquals(listOf(UI_THREAD), writes)
        assertEquals(listOf(UI_THREAD), givenUpOn)
    }

    // The path #465 removed: without a pinned context the verdict is written on
    // the IO worker the probe resumed on. Kept so the test above is known to be
    // able to fail.
    @Test
    fun withoutAPinnedContextTheVerdictLandsOnTheIoWorker() {
        val writes = verdictThreads(stateContext = EmptyCoroutineContext, result = Result.success(Unit))

        assertTrue("written on $writes", writes.single().startsWith("DefaultDispatcher-worker"))
    }

    // Coroutine debug mode, on under Gradle, appends " @coroutine#N" to the name.
    private fun currentThreadName(): String = Thread.currentThread().name.substringBefore(" @")

    // Runs one check whose probe answers [result] from an IO worker, and
    // returns the threads the verdict (anything past Checking) was delivered on.
    private fun verdictThreads(
        stateContext: CoroutineContext,
        result: Result<Unit>,
        onGiveUp: (String) -> Unit = {},
    ): List<String> {
        val checkReturned = CountDownLatch(1)
        val ioCheck: suspend () -> Result<Unit> = {
            withContext(Dispatchers.IO) {
                // Blocks only this IO worker; the timeout keeps a broken run
                // failing on the verdict assertion below rather than hanging.
                checkReturned.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                result
            }
        }
        val monitor =
            ServerHealthMonitor(
                probe = ServerHealthProbe(BASE_URL, ioCheck, retryDelaysMillis = emptyList()),
                scope = scope,
                onGiveUp = onGiveUp,
                stateContext = stateContext,
            )
        val threads = Collections.synchronizedList(mutableListOf<String>())
        val verdict = CountDownLatch(1)
        scope.launch(Dispatchers.Unconfined) {
            monitor.state.collect { health ->
                if (health !is ServerHealth.Checking) {
                    threads += currentThreadName()
                    verdict.countDown()
                }
            }
        }

        // Started from the "UI" thread, as the menu and LaunchedEffect do.
        uiExecutor.submit { monitor.check() }.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        // Unpinned, check() returns only once the probe has suspended in
        // withContext (Unconfined runs it inline up to there). Pinned, check()
        // only queued the probe on the "UI" thread; this empty task runs after
        // it, by which point the probe has suspended in withContext too.
        // Either way the IO block now finishes after its caller stopped
        // waiting, so it resumes the probe from the IO worker and the
        // stateContext alone decides where the verdict lands.
        uiExecutor.submit {}.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        checkReturned.countDown()

        assertTrue("no verdict within $TIMEOUT_SECONDS s", verdict.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        return threads.toList()
    }

    private companion object {
        const val BASE_URL = "https://sovereign-notes-dev.example"
        const val UI_THREAD = "fake-main"
        const val TIMEOUT_SECONDS = 10L
    }
}
