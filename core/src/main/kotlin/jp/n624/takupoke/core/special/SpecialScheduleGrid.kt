package jp.n624.takupoke.core.special

import java.util.TreeMap
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.PDFRule
import kotlin.math.abs

/** Repair clipped rules before either reader looks up headings, row cuts or cells. */
internal fun PDFPageLayout.withSpecialScheduleRules(): PDFPageLayout {
    val repaired = lines.mapTo(mutableListOf<PDFRule?>()) { it }
    fun join(alongY: Boolean) {
        fun PDFRule.axis() = if (alongY) x1 else y1
        fun PDFRule.start() = if (alongY) y1 else x1
        fun PDFRule.end() = if (alongY) y2 else x2
        fun PDFRule.acrossEnd() = if (alongY) x2 else y2
        val across = lines.filter { (if (alongY) it.horizontal else it.vertical) && it.acrossEnd() > it.axis() }
        val starts = across.sortedBy { it.axis() }
        val ends = across.sortedBy { it.acrossEnd() }
        var entering = 0
        var leaving = 0
        val crossings = TreeMap<Double, Int>()
        fun anchored(rule: PDFRule) = rule.end() - rule.start() > 3 &&
            crossings.ceilingKey(rule.start() - 0.8)?.let { it <= rule.end() + 0.8 } == true

        val parallel = lines.indices.filter { if (alongY) lines[it].vertical else lines[it].horizontal }
        for ((axis, group) in parallel.groupBy { lines[it].axis() }.toSortedMap()) {
            if (group.size < 2) continue
            // Sweep only perpendicular rules that actually reach this axis.
            while (entering < starts.size && starts[entering].axis() <= axis + 0.8) {
                val key = starts[entering++].start()
                crossings[key] = (crossings[key] ?: 0) + 1
            }
            while (leaving < ends.size && ends[leaving].acrossEnd() < axis - 0.8) {
                val key = ends[leaving++].start()
                val count = crossings.getValue(key)
                if (count == 1) crossings.remove(key) else crossings[key] = count - 1
            }
            val ordered = group.sortedBy { lines[it].start() }
            var previous = ordered.first()
            for (index in ordered.drop(1)) {
                val last = requireNotNull(repaired[previous])
                val rule = lines[index]
                val gap = rule.start() - last.end()
                // One crossing may interrupt the ink. Two borders enclose a separate cell.
                if (gap > 0 && gap <= 3 && anchored(last) && anchored(rule) &&
                    crossings.subMap(last.end(), true, rule.start(), true).keys.take(2).size <= 1
                ) {
                    repaired[previous] = if (alongY) last.copy(y2 = rule.y2) else last.copy(x2 = rule.x2)
                    repaired[index] = null
                } else if (rule.end() > last.end()) {
                    previous = index
                }
            }
        }
    }
    join(alongY = true)
    join(alongY = false)
    return copy(lines = repaired.filterNotNull())
}

/** A clip can interrupt a divider at the exact height used to look up a cell. */
internal class SpecialDividers(page: PDFPageLayout, private val pageNumber: Int, private val isReturn: Boolean) {
    private val verticals = page.lines.filter { it.vertical }.sortedBy { it.y1 }
        .groupByTo(TreeMap<Double, MutableList<PDFRule>>()) { it.x1 }

    fun cell(x: Double, box: PDFBox): PDFBox {
        fun ambiguous(): Nothing = throw PDFParseError(Code.ambiguous, page = pageNumber, stage = Stage.gridCell)
        val height = box.bottom - box.top
        fun edge(positions: Iterable<Double>): Double {
            for (position in positions) {
                var reached = box.top
                var covered = 0.0
                var continuous = true
                for (rule in verticals.getValue(position)) {
                    if (rule.y1 >= box.bottom || rule.y2 <= reached) continue
                    if (!isReturn && (rule.y1 >= box.bottom - 0.8 || rule.y2 <= box.top + 0.8)) continue
                    val end = minOf(rule.y2, box.bottom)
                    val tolerance = if (reached == box.top) 0.8 else 0.0
                    if (rule.y1 > reached + tolerance) continuous = false
                    covered += end - maxOf(reached, rule.y1)
                    reached = end
                }
                // A short mark inside a joint return lesson is not a period boundary.
                if (covered == 0.0 || (isReturn && covered * 2 < height)) continue
                if (abs(position - x) <= 0.5 || !continuous || reached < box.bottom - 0.8) ambiguous()
                return position
            }
            ambiguous()
        }
        val left = edge(verticals.headMap(x, true).descendingKeySet())
        val right = edge(verticals.tailMap(x, false).keys)
        return box.copy(left = left, right = right)
    }
}
