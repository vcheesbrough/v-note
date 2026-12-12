package link.desync.sovereignnotes.library

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import link.desync.sovereignnotes.model.ThumbnailMetadata
import link.desync.sovereignnotes.store.ThumbnailCache

// Where a tile's image comes from (#659): the device's copy first, the server
// only for a revision not held yet, and what it answers is kept. The server
// stays the only renderer; this only decides which of its images to show.
internal class PageThumbnails(
    // `GET` of a thumbnail URL as the server gave it ([ApiClient.fetchThumbnail]).
    private val fetch: suspend (url: String) -> Result<ByteArray>,
    private val cache: ThumbnailCache,
) {
    // The image to show for [pageId] in thumbnail state [thumbnail], or null
    // for none. An older revision's image is shown rather than nothing while
    // the current one cannot be had: the server is out of reach, or is still
    // rendering it.
    suspend fun load(
        pageId: String,
        thumbnail: ThumbnailMetadata,
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            when (thumbnail) {
                is ThumbnailMetadata.Available ->
                    cache.read(pageId, thumbnail.sourceSeq)
                        ?: fetch(thumbnail.url)
                            .onSuccess { bytes -> cache.write(pageId, thumbnail.sourceSeq, bytes) }
                            .getOrNull()
                        ?: cache.readAny(pageId)
                is ThumbnailMetadata.Generating -> cache.readAny(pageId)
                // No ink to draw, or a render the server gave up on: the tile
                // says so itself.
                ThumbnailMetadata.Empty, is ThumbnailMetadata.Failed -> null
            }
        }
}
