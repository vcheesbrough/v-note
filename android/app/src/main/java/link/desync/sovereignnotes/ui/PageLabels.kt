package link.desync.sovereignnotes.ui

import link.desync.sovereignnotes.model.PageSummary
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

private const val UNTITLED_PAGE = "Untitled page"

fun PageSummary.hasDisplayTitle(): Boolean = title.trim().isNotEmpty() && title.trim() != UNTITLED_PAGE

// A page's name as the library and the bin show it: an untitled page is named
// by its age at [now], which the screen moves on as time passes (#672).
fun PageSummary.displayTitle(now: Instant): String =
    if (hasDisplayTitle()) {
        title
    } else {
        updatedAt.approximateRelativeTimestamp(now)
    }

// The open page's name (#669). An untitled page is named by its age, which
// is the newer of the page's last-updated time — the listing's, moved on by
// the library channel's `page-updated` — and this device's last edit to it
// ([editedHereAt]), so drawing on it makes it "just now" at once, offline too.
fun PageSummary.openPageTitle(
    editedHereAt: Instant?,
    now: Instant,
): String {
    if (hasDisplayTitle()) return title
    val latest = listOfNotNull(updatedAt.parseInstant(), editedHereAt).maxOrNull() ?: return updatedAt.compactTimestamp()
    return latest.relativeTo(now)
}

fun PageSummary.displayUpdatedAge(now: Instant): String = updatedAt.approximateRelativeTimestamp(now)

// When a binned page went to the bin (#631), as the bin lists it.
fun PageSummary.displayBinnedAge(now: Instant): String =
    binnedAt?.let { "Moved to the bin ${it.approximateRelativeTimestamp(now)}" } ?: "In the bin"

private fun String.compactTimestamp(): String =
    trim()
        .removeSuffix("Z")
        .replace('T', ' ')
        .take(16)

private fun String.approximateRelativeTimestamp(now: Instant): String = parseInstant()?.relativeTo(now) ?: compactTimestamp()

private fun Instant.relativeTo(now: Instant): String {
    val elapsedSeconds = Duration.between(this, now).seconds.coerceAtLeast(0)
    val amountAndUnit =
        when (elapsedSeconds) {
            in 0..89 -> return "just now"
            in 90..5_399 -> Pair((elapsedSeconds + 30) / 60, "minute")
            in 5_400..129_599 -> Pair((elapsedSeconds + 1_800) / 3_600, "hour")
            in 129_600..3_887_999 -> Pair((elapsedSeconds + 43_200) / 86_400, "day")
            else -> Pair((elapsedSeconds + 1_296_000) / 2_592_000, "month")
        }
    val (amount, unit) = amountAndUnit
    val suffix = if (amount == 1L) "" else "s"
    return "$amount $unit$suffix ago"
}

private fun String.parseInstant(): Instant? =
    runCatching { Instant.parse(trim()) }
        .recoverCatching { OffsetDateTime.parse(trim()).toInstant() }
        .getOrNull()
