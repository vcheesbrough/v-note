import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CoverageSummaryTest {
    // The shape JaCoCo writes: a DOCTYPE naming a DTD that is not on disk, counters on
    // every nesting level, packages in no particular order.
    private val report =
        """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">
        <report name="devDebug">
          <sessioninfo id="host-1" start="1" dump="2"/>
          <package name="link/desync/vnote/ink">
            <class name="link/desync/vnote/ink/Paper" sourcefilename="Paper.kt">
              <method name="width" desc="()I" line="7">
                <counter type="LINE" missed="0" covered="1"/>
              </method>
              <counter type="LINE" missed="99" covered="1"/>
              <counter type="BRANCH" missed="99" covered="1"/>
            </class>
            <sourcefile name="Paper.kt">
              <line nr="7" mi="0" ci="3" mb="0" cb="0"/>
              <counter type="LINE" missed="98" covered="2"/>
            </sourcefile>
            <counter type="INSTRUCTION" missed="5" covered="5"/>
            <counter type="BRANCH" missed="1" covered="3"/>
            <counter type="LINE" missed="1" covered="2"/>
          </package>
          <package name="link/desync/vnote/auth">
            <counter type="INSTRUCTION" missed="10" covered="0"/>
            <counter type="LINE" missed="7" covered="0"/>
          </package>
          <counter type="INSTRUCTION" missed="15" covered="5"/>
          <counter type="BRANCH" missed="1" covered="3"/>
          <counter type="LINE" missed="8" covered="2"/>
        </report>
        """.trimIndent()

    @Test
    fun rowsArePackagesInNameOrderThenTheReportTotal() {
        assertEquals(
            listOf("link.desync.vnote.auth", "link.desync.vnote.ink", "TOTAL"),
            CoverageSummary.rows(report).map { it.name },
        )
    }

    @Test
    fun aRowReadsItsOwnCountersNotThoseNestedInsideIt() {
        val ink = CoverageSummary.rows(report).single { it.name == "link.desync.vnote.ink" }
        assertEquals(CoverageSummary.Counter(covered = 2, missed = 1), ink.lines)
        assertEquals(CoverageSummary.Counter(covered = 3, missed = 1), ink.branches)
    }

    @Test
    fun theTotalRowIsTheReportsOwnCounters() {
        val total = CoverageSummary.rows(report).last()
        assertEquals(CoverageSummary.Counter(covered = 2, missed = 8), total.lines)
        assertEquals(CoverageSummary.Counter(covered = 3, missed = 1), total.branches)
    }

    @Test
    fun aMissingCounterIsEmptyAndRendersAsADash() {
        val auth = CoverageSummary.rows(report).first()
        assertEquals(CoverageSummary.Counter(covered = 0, missed = 0), auth.branches)
        assertEquals("-", auth.branches.render())
        assertEquals("0.0% (0/7)", auth.lines.render())
    }

    @Test
    fun aCounterRendersAsPercentageWithCoveredOverTotal() {
        assertEquals("66.7% (2/3)", CoverageSummary.Counter(covered = 2, missed = 1).render())
        assertEquals("100.0% (4/4)", CoverageSummary.Counter(covered = 4, missed = 0).render())
    }

    @Test
    fun renderIsATitledAlignedTable() {
        assertEquals(
            """
            coverage: Android unit tests (devDebug)
            package                 lines         branches
            link.desync.vnote.auth  0.0% (0/7)    -
            link.desync.vnote.ink   66.7% (2/3)   75.0% (3/4)
            TOTAL                   20.0% (2/10)  75.0% (3/4)
            """.trimIndent(),
            CoverageSummary.render("Android unit tests (devDebug)", report),
        )
    }

    @Test
    fun aReportWithNoPackagesIsJustAnEmptyTotal() {
        val rows = CoverageSummary.rows("<report name=\"empty\"/>")
        assertEquals(listOf("TOTAL"), rows.map { it.name })
        assertEquals("-", rows.single().lines.render())
    }

    @Test
    fun anythingThatIsNotAJacocoReportIsRefused() {
        assertThrows(IllegalArgumentException::class.java) {
            CoverageSummary.rows("<html/>")
        }
    }
}
