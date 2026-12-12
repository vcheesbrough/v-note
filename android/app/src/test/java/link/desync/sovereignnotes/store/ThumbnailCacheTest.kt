package link.desync.sovereignnotes.store

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #659: fetched thumbnails are kept on disk, one per page — the newest
 * revision seen — under a size cap, so tiles are drawn after a restart and
 * offline.
 */
class ThumbnailCacheTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var now = 1_000_000L
    private val directory: File by lazy { File(folder.root, "thumbnails") }

    private fun cache(maxBytes: Long = Long.MAX_VALUE) = ThumbnailCache(directory, maxBytes) { now }

    @Test
    fun aStoredImageIsReadBackByPageAndRevision() {
        val cache = cache()

        cache.write("page_a", 3, bytes(1))

        assertArrayEquals(bytes(1), cache.read("page_a", 3))
        assertNull("another revision is not this one", cache.read("page_a", 4))
        assertNull("another page is not this one", cache.read("page_b", 3))
    }

    @Test
    fun aStoredImageSurvivesARestart() {
        cache().write("page_a", 3, bytes(1))

        // A new process: nothing but the directory is shared.
        assertArrayEquals(bytes(1), cache().read("page_a", 3))
    }

    @Test
    fun aNewerRevisionEvictsTheOlderOne() {
        val cache = cache()
        cache.write("page_a", 3, bytes(1))
        cache.write("page_b", 3, bytes(2))

        cache.write("page_a", 5, bytes(3))

        assertNull(cache.read("page_a", 3))
        assertArrayEquals(bytes(3), cache.read("page_a", 5))
        assertArrayEquals("another page's image is untouched", bytes(2), cache.read("page_b", 3))
        assertEquals("one image per page", 2, storedFiles().size)
    }

    @Test
    fun aLateOlderRevisionNeverReplacesANewerOne() {
        val cache = cache()
        cache.write("page_a", 5, bytes(3))

        cache.write("page_a", 3, bytes(1))

        assertNull(cache.read("page_a", 3))
        assertArrayEquals(bytes(3), cache.read("page_a", 5))
    }

    @Test
    fun anyRevisionHeldIsReadForAPageWhoseCurrentOneIsNotHeld() {
        val cache = cache()
        assertNull("nothing held", cache.readAny("page_a"))

        cache.write("page_a", 3, bytes(1))

        assertArrayEquals(bytes(1), cache.readAny("page_a"))
        assertNull("another page's image is never shown for this one", cache.readAny("page_b"))
    }

    @Test
    fun aPageIdThatPrefixesAnotherDoesNotReadItsImage() {
        val cache = cache()
        cache.write("page_ab", 3, bytes(1))

        assertNull(cache.readAny("page_a"))
        cache.forget("page_a")
        assertArrayEquals(bytes(1), cache.read("page_ab", 3))
    }

    @Test
    fun forgettingAPageRemovesItsImageOnly() {
        val cache = cache()
        cache.write("page_a", 3, bytes(1))
        cache.write("page_b", 3, bytes(2))

        cache.forget("page_a")

        assertNull(cache.readAny("page_a"))
        assertArrayEquals(bytes(2), cache.read("page_b", 3))
    }

    @Test
    fun clearingRemovesEveryImage() {
        val cache = cache()
        cache.write("page_a", 3, bytes(1))
        cache.write("page_b", 3, bytes(2))

        cache.clear()

        assertNull(cache.readAny("page_a"))
        assertNull(cache.readAny("page_b"))
        assertEquals(0, storedFiles().size)
    }

    @Test
    fun pastTheCapTheImageShownLongestAgoGoesFirst() {
        // Room for two images of [IMAGE_BYTES].
        val cache = cache(maxBytes = 2L * IMAGE_BYTES)
        cache.write("page_a", 1, bytes(1))
        now += MINUTE
        cache.write("page_b", 1, bytes(2))
        now += MINUTE
        // Shown again: "page_a" is now the more recently used of the two.
        cache.read("page_a", 1)
        now += MINUTE

        cache.write("page_c", 1, bytes(3))

        assertNull("the least recently shown is evicted", cache.read("page_b", 1))
        assertArrayEquals(bytes(1), cache.read("page_a", 1))
        assertArrayEquals(bytes(3), cache.read("page_c", 1))
    }

    @Test
    fun anImageLargerThanTheCapIsStillKeptAsTheOneJustStored() {
        val cache = cache(maxBytes = 1)
        cache.write("page_a", 1, bytes(1))
        now += MINUTE

        cache.write("page_b", 1, bytes(2))

        assertNull(cache.read("page_a", 1))
        assertArrayEquals(bytes(2), cache.read("page_b", 1))
    }

    @Test
    fun aPageIdIsNeverUsedAsAPath() {
        val cache = cache()
        val hostile = "../../outside/page"

        cache.write(hostile, 1, bytes(1))

        assertArrayEquals(bytes(1), cache.read(hostile, 1))
        assertEquals("stored inside the cache's own directory", 1, storedFiles().size)
        val beside = folder.root.list().orEmpty()
        assertEquals("nothing is written outside it", listOf("thumbnails"), beside.toList())
    }

    /** A kill between writing an image and renaming it must not leak the partial file for good. */
    @Test
    fun aPartialFileLeftByAKillMidWriteIsRemovedByTheNextWrite() {
        val cache = cache()
        cache.write("page_a", 1, bytes(1))
        val leftover = File(directory, storedFiles().single().name.replace(".1.png", ".2.png.part"))
        leftover.writeBytes(bytes(9))

        cache.write("page_b", 1, bytes(2))

        assertEquals(false, leftover.exists())
        assertNull("and was never an image", cache.read("page_a", 2))
        assertArrayEquals(bytes(1), cache.read("page_a", 1))
        assertEquals(2, storedFiles().size)
    }

    @Test
    fun aDirectoryThatCannotBeWrittenIsAMissNotAFailure() {
        // A file where the directory should be: nothing can be stored.
        directory.writeText("in the way")
        val cache = cache()

        cache.write("page_a", 1, bytes(1))

        assertNull(cache.read("page_a", 1))
        assertNull(cache.readAny("page_a"))
        cache.forget("page_a")
        cache.clear()
    }

    private fun storedFiles(): List<File> = directory.listFiles().orEmpty().toList()

    private fun bytes(fill: Int): ByteArray = ByteArray(IMAGE_BYTES) { fill.toByte() }

    private companion object {
        const val IMAGE_BYTES = 64
        const val MINUTE = 60_000L
    }
}
