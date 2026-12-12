package link.desync.sovereignnotes.library

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import link.desync.sovereignnotes.model.PageSummary
import link.desync.sovereignnotes.model.ThumbnailMetadata
import link.desync.sovereignnotes.ui.LocalSyncUi
import link.desync.sovereignnotes.ui.displayUpdatedAge
import link.desync.sovereignnotes.ui.hasDisplayTitle
import java.time.Instant

// One page in the library grid: the thumbnail that opens it, its age, and
// delete. The SPA counterpart is `.page-tile`.

private val PagePreviewRuleColor = Color(0xFFEAE5DA)
private val PagePreviewEdgeColor = Color(0xFFE0DBCD)

@Composable
internal fun PageTile(
    thumbnails: PageThumbnails,
    page: PageSummary,
    // An edit made here has not reached the server (#659): the image is the
    // server's, so it is behind the page's ink until that edit is rendered.
    editPending: Boolean,
    thumbnailUnavailable: Boolean,
    // The library's ticking clock (#672): read only by the age, so a tick
    // recomposes the footer and never the thumbnail.
    now: () -> Instant,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1.5f)
                        .testTag("page-tile-${page.id}")
                        .clickable(onClick = onOpen),
            ) {
                PagePreview(
                    thumbnails = thumbnails,
                    pageId = page.id,
                    thumbnail = page.thumbnail,
                    unavailable = thumbnailUnavailable,
                    modifier = Modifier.fillMaxSize(),
                )
                if (page.hasDisplayTitle()) {
                    PageTitleChip(title = page.title, modifier = Modifier.align(Alignment.TopStart))
                }
                if (editPending) {
                    PendingEditChip(modifier = Modifier.align(Alignment.BottomEnd).testTag("page-pending-${page.id}"))
                }
            }
            PageTileFooter(page = page, now = now, onDelete = onDelete)
        }
    }
}

@Composable
private fun PageTitleChip(
    title: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color.White.copy(alpha = 0.92f),
        shape = RoundedCornerShape(4.dp),
        modifier = modifier.padding(8.dp).widthIn(max = 180.dp),
    ) {
        Text(
            title,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// Marks a tile whose image is older than the page: the old image stays, and
// the server's render of the edit replaces it once the edit has synced.
@Composable
private fun PendingEditChip(modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f),
        shape = RoundedCornerShape(4.dp),
        modifier = modifier.padding(8.dp).semantics { contentDescription = "Edited, not synced yet" },
    ) {
        Text(
            "Edited · pending",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            maxLines = 1,
        )
    }
}

@Composable
private fun PageTileFooter(
    page: PageSummary,
    now: () -> Instant,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            page.displayUpdatedAge(now()),
            modifier = Modifier.weight(1f).testTag("page-updated-${page.id}"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.secondary,
        )
        IconButton(
            modifier =
                Modifier
                    .size(32.dp)
                    .semantics {
                        contentDescription = if (page.hasDisplayTitle()) "Delete ${page.title}" else "Delete page"
                    },
            onClick = onDelete,
        ) {
            Text(
                "×",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

// How many times the server has come back within reach while a tile has been
// on screen: the one change of reachability a tile reloads its image for.
internal class ServerReturns(
    private var reachable: Boolean,
) {
    private var count = 0

    fun countGiven(reachableNow: Boolean): Int {
        if (reachableNow && !reachable) count += 1
        reachable = reachableNow
        return count
    }
}

// The page's thumbnail on ruled card stock; shared with the bin's rows.
@Composable
internal fun PagePreview(
    thumbnails: PageThumbnails,
    pageId: String,
    thumbnail: ThumbnailMetadata,
    unavailable: Boolean,
    modifier: Modifier = Modifier,
) {
    // Pinned to the main thread (#465): the load hops to IO, and in the
    // Compose test harness this composition-scoped coroutine would otherwise
    // resume — and write the bitmap state — on that IO worker.
    //
    // Loaded whatever the library's state (#659): the device's copy needs no
    // server, so [unavailable] only colours a tile that has no image to show.
    // The image on screen stays until the next one is loaded, so a tile does
    // not blank between one revision and the next.
    //
    // Loaded again when the server comes back within reach: offline, a tile
    // may be showing an older image, or none, for a revision it could not
    // fetch, and the thumbnail's state is the same once back, so nothing else
    // would ask again. Only the return reloads: losing the server never
    // does, so a tile keeps the image it has when the connection drops.
    val reachable = LocalSyncUi.current?.status?.problem == null
    val serverReturns = remember { ServerReturns(reachable) }.countGiven(reachable)
    val bitmap by produceState<android.graphics.Bitmap?>(
        initialValue = null,
        key1 = pageId,
        key2 = thumbnail,
        key3 = serverReturns,
    ) {
        withContext(Dispatchers.Main.immediate) {
            value =
                thumbnails.load(pageId, thumbnail)?.let { bytes ->
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
        }
    }
    val failedColor = MaterialTheme.colorScheme.errorContainer
    val failed = bitmap == null && (unavailable || thumbnail is ThumbnailMetadata.Failed)
    Box(
        modifier =
            modifier
                .drawBehind {
                    drawRect(if (failed) failedColor else Color.White)
                    val step = 8.dp.toPx()
                    var y = step
                    while (y < size.height) {
                        drawLine(
                            color = PagePreviewRuleColor,
                            start = Offset(6.dp.toPx(), y),
                            end = Offset(size.width - 6.dp.toPx(), y),
                            strokeWidth = 1.dp.toPx(),
                        )
                        y += step
                    }
                    drawLine(
                        color = PagePreviewEdgeColor,
                        start = Offset(0f, size.height),
                        end = Offset(size.width, size.height),
                        strokeWidth = 1.dp.toPx(),
                    )
                },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(bitmap = bitmap!!.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize())
        } else if (thumbnail is ThumbnailMetadata.Generating) {
            Text("...", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
        }
    }
}
