package link.desync.sovereignnotes.store

import java.io.File
import java.io.IOException
import java.util.Base64

// Fetched thumbnail images on disk (#659), so the library's tiles are drawn
// after a restart and with no network. The server is the only renderer and its
// output is immutable per page and `source_seq`, so an image, once stored,
// never needs checking against the server again.
//
// One image per page, the newest revision seen: storing a newer one drops the
// older, and a late answer for an older one is not stored at all. On top of
// that the whole cache is capped ([maxBytes]); past the cap the images shown
// longest ago go first. A page permanently deleted elsewhere while this device
// was away is not noticed here, so its image leaves that way, or with the
// install ([LocalStore.resetAll]).
//
// Files, not rows in [LocalStore]'s database: that database commits every
// stroke on the main thread with a full sync to storage, and image writes must
// never queue in front of one. Everything here is best effort — a failed read
// is a miss and a failed write is nothing stored. Reads, writes and [forget]
// are called off the main thread. [clear] alone is not: see there.
class ThumbnailCache internal constructor(
    private val directory: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // The image of exactly this revision, or null.
    fun read(
        pageId: String,
        sourceSeq: Long,
    ): ByteArray? = readFile(File(directory, fileName(pageId, sourceSeq)))

    // Whichever revision of the page is held: what a tile shows while the
    // current one cannot be had (offline, or still being rendered).
    fun readAny(pageId: String): ByteArray? = entriesOf(pageId).maxByOrNull { it.sourceSeq }?.let { readFile(it.file) }

    @Synchronized
    fun write(
        pageId: String,
        sourceSeq: Long,
        bytes: ByteArray,
    ) {
        val held = entriesOf(pageId)
        if (held.any { it.sourceSeq > sourceSeq }) return
        val target = File(directory, fileName(pageId, sourceSeq))
        val stored =
            try {
                directory.mkdirs()
                // Written whole, then renamed: a reader never sees half an image,
                // and neither does the next start after a kill mid-write.
                val partial = File(directory, target.name + PARTIAL_SUFFIX)
                partial.writeBytes(bytes)
                partial.renameTo(target).also { renamed -> if (!renamed) partial.delete() }
            } catch (_: IOException) {
                false
            }
        if (!stored) return
        target.setLastModified(clock())
        held.filter { it.sourceSeq < sourceSeq }.forEach { it.file.delete() }
        sweepPartials()
        trim(keep = target)
    }

    // The page is gone for good: so is its image.
    @Synchronized
    fun forget(pageId: String) {
        entriesOf(pageId).forEach { it.file.delete() }
    }

    // Synchronous, and so on the caller's thread — the main one, when the
    // install starts over for another identity ([LocalStore.resetAll]). That
    // is deliberate: it must be complete before the next identity's library
    // loads, so that none of the previous identity's images can be read and
    // none of the next one's is swept away by a deletion still running. It is
    // rare, user-confirmed, and beside a reset that already rewrites the whole
    // database on that thread.
    @Synchronized
    fun clear() {
        directory.listFiles()?.forEach { it.delete() }
    }

    private fun readFile(file: File): ByteArray? =
        try {
            if (file.isFile) file.readBytes().also { file.setLastModified(clock()) } else null
        } catch (_: IOException) {
            null
        }

    // A kill between writing an image and renaming it leaves the partial file
    // behind, which no revision or cap would ever remove. Writes are one at a
    // time, so any partial file here now is such a leftover.
    private fun sweepPartials() {
        directory.listFiles { file -> file.name.endsWith(PARTIAL_SUFFIX) }?.forEach { it.delete() }
    }

    // Past the cap, the images read or written longest ago go first; the one
    // just stored always stays.
    private fun trim(keep: File) {
        val files = directory.listFiles { file -> file.name.endsWith(IMAGE_SUFFIX) }.orEmpty()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        files
            .filter { it != keep }
            .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            .forEach { file ->
                if (total > maxBytes) {
                    total -= file.length()
                    file.delete()
                }
            }
    }

    private fun entriesOf(pageId: String): List<Entry> {
        val prefix = keyOf(pageId) + SEPARATOR
        return directory
            .listFiles { file -> file.name.startsWith(prefix) && file.name.endsWith(IMAGE_SUFFIX) }
            .orEmpty()
            .mapNotNull { file ->
                file.name
                    .removePrefix(prefix)
                    .removeSuffix(IMAGE_SUFFIX)
                    .toLongOrNull()
                    ?.let { Entry(file, it) }
            }
    }

    private class Entry(
        val file: File,
        val sourceSeq: Long,
    )

    private companion object {
        // A thumbnail is a 240×160 PNG, a few kilobytes: room for thousands.
        const val DEFAULT_MAX_BYTES = 32L * 1024 * 1024
        const val SEPARATOR = "."
        const val IMAGE_SUFFIX = ".png"
        const val PARTIAL_SUFFIX = ".part"

        fun fileName(
            pageId: String,
            sourceSeq: Long,
        ): String = keyOf(pageId) + SEPARATOR + sourceSeq + IMAGE_SUFFIX

        // The page id comes from the server, so it is never used as a path
        // itself: encoded, it holds no separator and no dot, whatever it was.
        fun keyOf(pageId: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(pageId.toByteArray())
    }
}
