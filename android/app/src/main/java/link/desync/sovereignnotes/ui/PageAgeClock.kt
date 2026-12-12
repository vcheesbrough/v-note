package link.desync.sovereignnotes.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import java.time.Instant

// How often a page age on screen re-reads the clock (#669, #672). An age moves
// in whole minutes at the finest ("just now" lasts 89 s), so a tick a few
// times a minute keeps it within seconds of right.
internal const val PAGE_AGE_TICK_MILLIS = 15_000L

// The time a screen's page ages are measured against: [clock] read now and
// again every [tickMillis] while [ticks]. One per screen, not one per page
// (#672): the screen holds it and hands its pages a read of it, so a tick
// recomposes only the text that shows an age.
@Composable
internal fun rememberTickingNow(
    clock: () -> Instant = Instant::now,
    tickMillis: Long = PAGE_AGE_TICK_MILLIS,
    ticks: Boolean = true,
): State<Instant> {
    val initial = remember { clock() }
    return produceState(initial, ticks, tickMillis) {
        // Read again on every (re)start: ticking that resumes after a pause
        // must not show the time it paused at until the next tick.
        if (ticks) value = clock()
        while (ticks) {
            delay(tickMillis)
            value = clock()
        }
    }
}
