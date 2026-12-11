import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Turns a JaCoCo XML report into the table CI prints (#338).
 *
 * JaCoCo writes HTML and XML but nothing a build log can show, and CI keeps no
 * artifacts: the log is the report. One row per package, then a TOTAL row, with line
 * and branch coverage as a percentage and `covered/total`.
 */
object CoverageSummary {
    data class Counter(
        val covered: Long,
        val missed: Long,
    ) {
        val total: Long get() = covered + missed

        // A package with no branches (or no lines) has nothing to cover; "-" says so
        // where 0% or 100% would each claim something.
        fun render(): String =
            if (total == 0L) {
                "-"
            } else {
                "%.1f%% (%d/%d)".format(java.util.Locale.ROOT, covered * 100.0 / total, covered, total)
            }
    }

    data class Row(
        val name: String,
        val lines: Counter,
        val branches: Counter,
    )

    /** Package rows in name order, then the report's own totals as the last row. */
    fun rows(reportXml: String): List<Row> {
        val factory = DocumentBuilderFactory.newInstance()
        // The report names JaCoCo's `report.dtd`, which is not on disk beside it and
        // must not be fetched: without this the parser fails on the missing file.
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        val report =
            factory
                .newDocumentBuilder()
                .parse(InputSource(StringReader(reportXml)))
                .documentElement
        require(report.tagName == "report") { "Not a JaCoCo report: root element is <${report.tagName}>" }
        val packages =
            report
                .children("package")
                .map { row(it.getAttribute("name").replace('/', '.'), it) }
                .sortedBy { it.name }
        return packages + row(TOTAL, report)
    }

    fun render(
        title: String,
        reportXml: String,
    ): String {
        val rows = rows(reportXml)
        val cells =
            listOf(listOf("package", "lines", "branches")) +
                rows.map { listOf(it.name, it.lines.render(), it.branches.render()) }
        val widths = (0..2).map { column -> cells.maxOf { it[column].length } }
        val table =
            cells.joinToString("\n") { line ->
                line
                    .mapIndexed { column, cell -> cell.padEnd(widths[column]) }
                    .joinToString("  ")
                    .trimEnd()
            }
        return "coverage: $title\n$table"
    }

    const val TOTAL = "TOTAL"

    private fun row(
        name: String,
        element: Element,
    ): Row = Row(name, counter(element, "LINE"), counter(element, "BRANCH"))

    // Only the element's own counters: every class, method and source file nested in
    // it carries counters of the same types.
    private fun counter(
        element: Element,
        type: String,
    ): Counter =
        element
            .children("counter")
            .firstOrNull { it.getAttribute("type") == type }
            ?.let { Counter(it.getAttribute("covered").toLong(), it.getAttribute("missed").toLong()) }
            ?: Counter(0, 0)

    private fun Element.children(tag: String): List<Element> =
        (0 until childNodes.length)
            .map { childNodes.item(it) }
            .filterIsInstance<Element>()
            .filter { it.tagName == tag }
}
