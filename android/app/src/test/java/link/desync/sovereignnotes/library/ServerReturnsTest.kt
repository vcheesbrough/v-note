package link.desync.sovereignnotes.library

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #659: a tile reloads its image when the server comes back within reach,
 * and only then — never when it drops out.
 */
class ServerReturnsTest {
    @Test
    fun onlyAReturnCounts() {
        val returns = ServerReturns(reachable = true)

        assertEquals("still reachable", 0, returns.countGiven(true))
        assertEquals("dropping out is not a return", 0, returns.countGiven(false))
        assertEquals("still out of reach", 0, returns.countGiven(false))
        assertEquals("back", 1, returns.countGiven(true))
        assertEquals("a recomposition while reachable changes nothing", 1, returns.countGiven(true))
        assertEquals(1, returns.countGiven(false))
        assertEquals("each return counts once", 2, returns.countGiven(true))
    }

    @Test
    fun aTileFirstShownOfflineCountsItsFirstReturn() {
        val returns = ServerReturns(reachable = false)

        assertEquals(0, returns.countGiven(false))
        assertEquals(1, returns.countGiven(true))
    }
}
