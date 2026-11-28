package link.desync.vnote

import link.desync.vnote.model.PageSummary
import link.desync.vnote.ui.displayBinnedAge
import link.desync.vnote.ui.displayTitle
import link.desync.vnote.ui.openPageTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.Duration
import java.time.Instant

class PageLabelsTest {
    @Test
    fun untitledPageWithOffsetTimestampUsesRelativeUpdatedLabel() {
        val page =
            PageSummary(
                id = "page-1",
                title = "",
                createdAt = "2026-07-06T21:45:00+00:00",
                updatedAt = "2026-07-06T21:45:00+00:00",
            )

        assertFalse(page.displayTitle().startsWith("2026-07-06 21:45"))
    }

    @Test
    fun binnedPageSaysWhenItWentToTheBin() {
        val page =
            PageSummary(
                id = "page-1",
                title = "",
                createdAt = "2026-07-06T21:45:00+00:00",
                updatedAt = "2026-07-06T21:45:00+00:00",
                binnedAt =
                    java.time.Instant
                        .now()
                        .toString(),
            )

        assertEquals("Moved to the bin just now", page.displayBinnedAge())
    }

    // #669: an open untitled page is named by its age, which follows the page.
    @Test
    fun anEditMadeHereMakesAnOpenUntitledPageJustNow() {
        val page = untitled(updatedAt = "2026-07-06T21:45:00+00:00")
        val now = Instant.parse("2026-07-09T21:45:00Z")

        assertEquals("3 days ago", page.openPageTitle(editedHereAt = null, now = now))
        assertEquals("just now", page.openPageTitle(editedHereAt = now, now = now))
    }

    @Test
    fun anOpenUntitledPageAgesAsTimePasses() {
        val editedAt = Instant.parse("2026-07-06T21:45:00Z")
        val page = untitled(updatedAt = "2026-07-01T00:00:00Z")

        assertEquals("just now", page.openPageTitle(editedAt, editedAt.plusSeconds(60)))
        assertEquals("10 minutes ago", page.openPageTitle(editedAt, editedAt + Duration.ofMinutes(10)))
        assertEquals("2 hours ago", page.openPageTitle(editedAt, editedAt + Duration.ofHours(2)))
    }

    // Another device's later edit (the library's `page-updated`) wins over an
    // older one made here, whichever format the server writes.
    @Test
    fun theLaterOfTheListedTimeAndTheEditMadeHereNamesThePage() {
        val editedHere = Instant.parse("2026-07-06T21:00:00Z")
        val page = untitled(updatedAt = "2026-07-06T21:40:00+00:00")

        assertEquals("5 minutes ago", page.openPageTitle(editedHere, Instant.parse("2026-07-06T21:45:00Z")))
    }

    @Test
    fun anOpenTitledPageKeepsItsTitle() {
        val page = untitled(updatedAt = "2026-07-06T21:45:00+00:00").copy(title = "Groceries")

        assertEquals("Groceries", page.openPageTitle(Instant.parse("2026-07-06T21:45:00Z"), Instant.parse("2026-09-06T21:45:00Z")))
    }

    @Test
    fun anUnreadableListedTimeStillTakesTheEditMadeHere() {
        val now = Instant.parse("2026-07-06T21:45:00Z")

        assertEquals("just now", untitled(updatedAt = "not a time").openPageTitle(now, now))
        assertEquals("not a time", untitled(updatedAt = "not a time").openPageTitle(null, now))
    }

    private fun untitled(updatedAt: String) = PageSummary(id = "page-1", title = "", createdAt = updatedAt, updatedAt = updatedAt)
}
