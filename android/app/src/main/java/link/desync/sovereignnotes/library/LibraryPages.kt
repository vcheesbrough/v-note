package link.desync.sovereignnotes.library

import link.desync.sovereignnotes.model.LibraryEvent
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.ThumbnailMetadata

// The page library's list rules, pure over an immutable list so they are
// JVM-tested (LibraryPagesTest): recent-first order, create-or-replace,
// removal, and the library channel's events. Mirrors
// `apply_library_event_to_pages` in the SPA — two clients, one set of rules.

// Adds [page], or replaces the page with its id, keeping the list recent-first.
internal fun List<PageSummary>.upsert(page: PageSummary): List<PageSummary> =
    (filterNot { it.id == page.id } + page)
        .sortedByDescending { it.updatedAt }

internal fun List<PageSummary>.without(pageId: String): List<PageSummary> = filterNot { it.id == pageId }

// Applies one library-channel event. Page selection is not the list's concern;
// the caller clears it when the open page is deleted.
internal fun List<PageSummary>.applying(event: LibraryEvent): List<PageSummary> =
    when (event) {
        is LibraryEvent.PageCreated -> upsert(event.page)
        is LibraryEvent.PageDeleted -> without(event.pageId)
        // The bin (#631): a binned page leaves the library; a restored one
        // rejoins it at its old place, by its unchanged `updatedAt`.
        is LibraryEvent.PageBinned -> without(event.page.id)
        is LibraryEvent.PageRestored -> upsert(event.page)
        is LibraryEvent.PageThumbnailUpdated ->
            map { page ->
                // A late update for an older revision never replaces a newer thumbnail.
                if (page.id == event.pageId && event.thumbnail.sourceSeq() >= page.thumbnail.sourceSeq()) {
                    page.copy(thumbnail = event.thumbnail)
                } else {
                    page
                }
            }
        is LibraryEvent.PageUpdated -> {
            val current = firstOrNull { it.id == event.pageId }
            // Ignore a stale/duplicate timestamp so re-sort stays idempotent.
            if (current != null && event.updatedAt > current.updatedAt) {
                map { page -> if (page.id == event.pageId) page.copy(updatedAt = event.updatedAt) else page }
                    .sortedByDescending { it.updatedAt }
            } else {
                this
            }
        }
        is LibraryEvent.DrawingSettingsChanged -> this
    }

// The server's time for a page whose time in the list is this device's own,
// from an edit made here (#657): taken as it is, earlier or not, so the
// server's wins over a device clock that runs ahead. [applying] would drop it.
internal fun List<PageSummary>.withServerTime(event: LibraryEvent.PageUpdated): List<PageSummary> =
    map { page -> if (page.id == event.pageId) page.copy(updatedAt = event.updatedAt) else page }
        .sortedByDescending { it.updatedAt }

// The bin's list rules (#631): most recently binned first; a binned page joins,
// a restored or permanently deleted one leaves, and its thumbnail keeps
// updating like the library's. Every other event concerns live pages only.
internal fun List<PageSummary>.binApplying(event: LibraryEvent): List<PageSummary> =
    when (event) {
        is LibraryEvent.PageBinned ->
            (filterNot { it.id == event.page.id } + event.page).sortedByDescending { it.binnedAt }
        is LibraryEvent.PageRestored -> without(event.page.id)
        is LibraryEvent.PageDeleted -> without(event.pageId)
        is LibraryEvent.PageThumbnailUpdated ->
            map { page ->
                if (page.id == event.pageId && event.thumbnail.sourceSeq() >= page.thumbnail.sourceSeq()) {
                    page.copy(thumbnail = event.thumbnail)
                } else {
                    page
                }
            }
        is LibraryEvent.PageCreated, is LibraryEvent.PageUpdated, is LibraryEvent.DrawingSettingsChanged -> this
    }

internal fun ThumbnailMetadata.sourceSeq(): Long =
    when (this) {
        ThumbnailMetadata.Empty -> 0
        is ThumbnailMetadata.Generating -> sourceSeq
        is ThumbnailMetadata.Available -> sourceSeq
        is ThumbnailMetadata.Failed -> sourceSeq
    }
