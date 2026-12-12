package link.desync.sovereignnotes.ink

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.ui.PAGE_AGE_TICK_MILLIS
import link.desync.sovereignnotes.ui.hasDisplayTitle
import link.desync.sovereignnotes.ui.openPageTitle
import link.desync.sovereignnotes.ui.rememberTickingNow
import java.time.Instant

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
    tickMillis: Long = PAGE_AGE_TICK_MILLIS,
) {
    // A titled page's name never ages, so only an untitled one ticks.
    val now by rememberTickingNow(clock, tickMillis, ticks = !page.hasDisplayTitle())
    Text(
        page.openPageTitle(editedHereAt(), now),
        modifier = modifier,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        style = MaterialTheme.typography.titleMedium,
    )
}
