package link.desync.sovereignnotes.store

import link.desync.sovereignnotes.ink.Paper
import link.desync.sovereignnotes.model.DrawingSettings
import link.desync.sovereignnotes.model.PEN_TOOL_ID
import link.desync.sovereignnotes.model.SolidRoundParameters
import link.desync.sovereignnotes.model.StrokeStyle
import link.desync.sovereignnotes.model.ToolPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// [KeyValues] in a map, for the JVM tests of what is kept on the device.
internal class MapKeyValues : KeyValues {
    val map = mutableMapOf<String, String>()

    override fun read(key: String): String? = map[key]

    override fun write(
        key: String,
        value: String?,
    ) {
        if (value == null) map.remove(key) else map[key] = value
    }

    override fun <T> transaction(block: () -> T): T = block()
}

/**
 * The device's copy of the user's drawing settings (#260): the server's last
 * snapshot, the one change owed to it, and the rule that nothing older ever
 * replaces something newer.
 */
class DrawingSettingsCacheTest {
    private val values = MapKeyValues()
    private val cache = DrawingSettingsCache(values) { "client-under-test" }

    @Test
    fun anEmptyDeviceHasTheDefaultsAndOwesNothing() {
        assertEquals(DrawingSettings(), cache.current())
        assertEquals(StrokeStyle(), cache.current().pen)
        assertEquals(Paper.None, cache.current().newPagePaper)
        assertNull(cache.pending())
    }

    @Test
    fun aChangeAppliesAtOnceAndIsOwedUnderThisInstallsIdAndCounter() {
        cache.change(pen = RED)

        assertEquals(RED, cache.current().pen)
        val owed = cache.pending()!!
        assertEquals("client-under-test", owed.clientId)
        assertEquals(1L, owed.clientSeq)
        assertEquals(listOf(ToolPreset(PEN_TOOL_ID, RED)), owed.tools)
        assertNull("the paper was not changed, so it is not sent", owed.newPagePaper)
    }

    /** However many changes are made before the server answers, one update is owed: what changed, at its latest. */
    @Test
    fun changesMadeBeforeTheServerAnswersAreOneUpdateWithAHigherCounter() {
        cache.change(pen = RED)
        cache.change(newPagePaper = Paper.RuledWide)
        cache.change(pen = BLUE)

        val owed = cache.pending()!!
        assertEquals(3L, owed.clientSeq)
        assertEquals(listOf(ToolPreset(PEN_TOOL_ID, BLUE)), owed.tools)
        assertEquals(Paper.RuledWide, owed.newPagePaper)
        assertEquals(BLUE, cache.current().pen)
        assertEquals(Paper.RuledWide, cache.current().newPagePaper)
    }

    @Test
    fun theInstallsIdIsMintedOnceAndTheCounterNeverGoesBack() {
        var minted = 0
        val cache =
            DrawingSettingsCache(values) {
                minted += 1
                "client-minted-$minted"
            }
        cache.change(pen = RED)
        cache.settle(1)
        cache.change(pen = BLUE)

        // A new process over the same store carries both on.
        val restarted = DrawingSettingsCache(values) { error("already minted") }
        restarted.change(newPagePaper = Paper.SquaredSmall)

        val owed = restarted.pending()!!
        assertEquals("client-minted-1", owed.clientId)
        assertEquals(3L, owed.clientSeq)
        assertEquals(1, minted)
    }

    @Test
    fun aNewerSnapshotIsKeptAndAnOlderOrRepeatedOneIsNot() {
        assertTrue(cache.accept(server(revision = 5, pen = RED)))
        assertFalse("a late, older snapshot", cache.accept(server(revision = 4, pen = BLUE)))
        assertFalse("the same one again", cache.accept(server(revision = 5, pen = BLUE)))

        assertEquals(RED, cache.current().pen)
        assertEquals(5L, cache.current().revision)
    }

    /** A user who never changed anything is at revision 0, and that answer is still the server's. */
    @Test
    fun theFirstSnapshotIsKeptWhateverItsRevision() {
        assertTrue(cache.accept(DrawingSettings()))
        assertFalse(cache.accept(DrawingSettings()))
    }

    /** What is owed lies over the server's snapshot, setting by setting: another device's change to the other setting shows. */
    @Test
    fun aSnapshotFromAnotherDeviceShowsUnderWhatIsStillOwed() {
        cache.change(pen = RED)

        cache.accept(server(revision = 2, pen = BLUE, paper = Paper.SquaredLarge))

        assertEquals("this device's pen is the newer arrival once it lands", RED, cache.current().pen)
        assertEquals(Paper.SquaredLarge, cache.current().newPagePaper)
    }

    @Test
    fun settlingClearsWhatWasAnsweredForAndKeepsAChangeMadeSince() {
        cache.change(pen = RED)
        cache.change(pen = BLUE)

        cache.settle(1)
        assertEquals("the answer was for an earlier update", 2L, cache.pending()?.clientSeq)

        cache.settle(2)
        assertNull(cache.pending())
        assertEquals("nothing owed: the device shows what the server has", StrokeStyle(), cache.current().pen)
    }

    @Test
    fun aRestartKeepsTheSnapshotAndWhatIsOwed() {
        cache.accept(server(revision = 3, pen = RED))
        cache.change(newPagePaper = Paper.RuledNarrow)

        val restarted = DrawingSettingsCache(values)

        assertEquals(RED, restarted.current().pen)
        assertEquals(Paper.RuledNarrow, restarted.current().newPagePaper)
        assertEquals(cache.pending(), restarted.pending())
    }

    private fun server(
        revision: Long,
        pen: StrokeStyle,
        paper: Paper = Paper.None,
    ) = DrawingSettings(revision = revision, tools = listOf(ToolPreset(PEN_TOOL_ID, pen)), newPagePaper = paper)

    private companion object {
        val RED = StrokeStyle(parameters = SolidRoundParameters(color = "#B91C1C", width = 8.0))
        val BLUE = StrokeStyle(parameters = SolidRoundParameters(color = "#1E3A8A", width = 2.5))
    }
}
