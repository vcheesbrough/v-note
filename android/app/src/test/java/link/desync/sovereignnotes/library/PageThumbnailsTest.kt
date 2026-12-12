package link.desync.sovereignnotes.library

import kotlinx.coroutines.runBlocking
import link.desync.sovereignnotes.api.ServerUnreachableException
import link.desync.sovereignnotes.model.ThumbnailMetadata
import link.desync.sovereignnotes.store.ThumbnailCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/**
 * #659: a tile's image comes from the device's copy first, so it is drawn
 * after a restart and offline; the server is asked only for a revision not
 * held yet, and an older image stands in while the current one cannot be had.
 */
class PageThumbnailsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val fetched = mutableListOf<String>()
    private var online = true

    private fun thumbnails() =
        PageThumbnails(
            fetch = { url ->
                fetched += url
                if (online) Result.success(imageAt(url)) else Result.failure(ServerUnreachableException(IOException("offline")))
            },
            cache = ThumbnailCache(folder.root),
        )

    @Test
    fun aRevisionNotHeldIsFetchedOnceThenServedFromTheDevice() {
        val thumbnails = thumbnails()

        val first = load(thumbnails, available(3))
        val second = load(thumbnails, available(3))

        assertArrayEquals(imageAt(urlOf(3)), first)
        assertArrayEquals(imageAt(urlOf(3)), second)
        assertEquals(listOf(urlOf(3)), fetched)
    }

    @Test
    fun afterARestartOfflineTheStoredImageIsShownWithoutTheServer() {
        load(thumbnails(), available(3))
        fetched.clear()
        online = false

        // A new process: the in-memory state is gone, the directory is not.
        val shown = load(thumbnails(), available(3))

        assertArrayEquals(imageAt(urlOf(3)), shown)
        assertEquals("the server is not asked for an image the device holds", emptyList<String>(), fetched)
    }

    @Test
    fun offlineAnOlderImageStandsInForARevisionThatCannotBeFetched() {
        val thumbnails = thumbnails()
        load(thumbnails, available(3))
        online = false

        val shown = load(thumbnails, available(5))

        assertArrayEquals(imageAt(urlOf(3)), shown)
    }

    @Test
    fun backOnlineTheNewRevisionReplacesTheOlderImage() {
        val thumbnails = thumbnails()
        load(thumbnails, available(3))
        online = false
        load(thumbnails, available(5))
        online = true

        val shown = load(thumbnails, available(5))

        assertArrayEquals(imageAt(urlOf(5)), shown)
        online = false
        assertArrayEquals("and is the one kept", imageAt(urlOf(5)), load(thumbnails, ThumbnailMetadata.Generating(6)))
    }

    @Test
    fun whileTheServerRendersTheOlderImageStaysWithoutAFetch() {
        val thumbnails = thumbnails()
        load(thumbnails, available(3))
        fetched.clear()

        val shown = load(thumbnails, ThumbnailMetadata.Generating(4))

        assertArrayEquals(imageAt(urlOf(3)), shown)
        assertEquals(emptyList<String>(), fetched)
    }

    @Test
    fun offlineWithNothingStoredThereIsNoImage() {
        online = false

        assertNull(load(thumbnails(), available(3)))
        assertNull(load(thumbnails(), ThumbnailMetadata.Generating(3)))
    }

    @Test
    fun anEmptyOrFailedThumbnailShowsNoImageEvenWhenOneIsStored() {
        val thumbnails = thumbnails()
        load(thumbnails, available(3))
        fetched.clear()

        assertNull(load(thumbnails, ThumbnailMetadata.Empty))
        assertNull(load(thumbnails, ThumbnailMetadata.Failed(4)))
        assertEquals(emptyList<String>(), fetched)
    }

    @Test
    fun onePagesImageIsNeverShownForAnother() {
        val thumbnails = thumbnails()
        load(thumbnails, available(3))
        online = false

        assertNull(runBlocking { thumbnails.load("page_other", available(3)) })
    }

    private fun load(
        thumbnails: PageThumbnails,
        thumbnail: ThumbnailMetadata,
    ): ByteArray? = runBlocking { thumbnails.load(PAGE_ID, thumbnail) }

    private fun available(sourceSeq: Long) = ThumbnailMetadata.Available(sourceSeq, urlOf(sourceSeq))

    private fun urlOf(sourceSeq: Long) = "/api/pages/$PAGE_ID/thumbnails/$sourceSeq"

    // Stands in for a PNG: distinct per URL, which is all these tests compare.
    private fun imageAt(url: String): ByteArray = url.toByteArray()

    private companion object {
        const val PAGE_ID = "page_a"
    }
}
