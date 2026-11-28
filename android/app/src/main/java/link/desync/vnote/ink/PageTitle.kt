package link.desync.vnote.ink

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import link.desync.vnote.model.PageSummary
import link.desync.vnote.ui.hasDisplayTitle
import link.desync.vnote.ui.openPageTitle
import java.time.Instant

// How often an open untitled page's name re-reads the clock. Its age moves in
// whole minutes at the finest ("just now" lasts 89 s), so a tick a few times a
// minute keeps it within seconds of right.
internal const val PAGE_TITLE_TICK_MILLIS = 15_000L

// The open page's name in the top bar (#669). A titled page shows its title.
// An untitled page is named by its age, so the name follows the page while it
// is open: this device's edit ([editedHereAt]) makes it "just now", another
// device's (the library's `page-updated`, in [page]) moves it too, and it
// ages as the minutes pass.
//
// [editedHereAt] is read here and nowhere else, so a stroke recomposes only
// this text — never the canvas or the rest of the top bar (#665).
@Composable
internal fun PageTitle(
    page: PageSummary,
    editedHereAt: () -> Instant?,
    modifier: Modifier = Modifier,
    clock: () -> Instant = Instant::now,
    tickMillis: Long = PAGE_TITLE_TICK_MILLIS,
) {
    // A titled page's name never ages, so only an untitled one ticks.
    val ages = !page.hasDisplayTitle()
    val now by produceState(clock(), ages, tickMillis) {
        while (ages) {
            delay(tickMillis)
            value = clock()
        }
    }
    Text(
        page.openPageTitle(editedHereAt(), now),
        modifier = modifier,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.titleMedium,
    )
}
