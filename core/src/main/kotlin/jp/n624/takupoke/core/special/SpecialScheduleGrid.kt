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

        val parallel = lines.indices.filter { repaired[it] != null && (if (alongY) lines[it].vertical else lines[it].horizontal) }
        // A stroke ending on the table bottom needs an inner column continuing past that border.
        // The outermost borders can be a frame around the whole page.
        val reach = TreeMap<Double, Double>()
        if (alongY) {
            var end = Double.NEGATIVE_INFINITY
            val inner = parallel.map { lines[it] }
            val left = inner.minOfOrNull { it.axis() }
            val right = inner.maxOfOrNull { it.axis() }
            for (rule in inner.filter { it.axis() != left && it.axis() != right }.sortedBy { it.start() }) {
                if (rule.end() > end) {
                    end = rule.end()
                    reach[rule.start()] = end
                }
            }
        }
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
            val chain = mutableListOf<Int>()
            for (index in ordered) {
                val rule = lines[index]
                if (chain.isNotEmpty()) {
                    val last = requireNotNull(repaired[chain.last()])
                    if (rule.end() <= last.end()) continue
                    val gap = rule.start() - last.end()
                    fun crossed(from: Double, to: Double) = crossings.subMap(from, true, to, true).isNotEmpty()
                    val atBottom = alongY && crossed(last.end() - 0.8, last.end() + 0.8) &&
                        (reach.lowerEntry(last.end())?.value ?: last.end()) < rule.start()
                    val separate = if (gap <= 0) {
                        // Strokes that touch between two crossings are one line drawn in parts.
                        crossed(rule.start() - 0.8, last.end() + 0.8)
                    } else {
                        // One crossing may interrupt the ink. Two borders enclose a separate cell.
                        gap > 3 || atBottom || crossings.subMap(last.end(), true, rule.start(), true).keys.take(2).size > 1
                    }
                    if (separate) chain.clear()
                }
                if (chain.isEmpty() && !anchored(rule)) continue
                chain += index
                if (chain.size > 1 && anchored(rule)) {
                    val first = chain.first()
                    val start = requireNotNull(repaired[first])
                    repaired[first] = if (alongY) start.copy(y2 = rule.y2) else start.copy(x2 = rule.x2)
                    for (part in chain.drop(1)) repaired[part] = null
                    chain.clear()
                    chain += first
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
        val center = (box.top + box.bottom) / 2
        fun edge(positions: Iterable<Double>): Double {
            for (position in positions) {
                var reached = box.top
                var covered = 0.0
                var missing = 0.0
                var centered = false
                for (rule in verticals.getValue(position)) {
                    if (rule.y1 >= box.bottom || rule.y2 <= reached) continue
                    if (!isReturn && (rule.y1 >= box.bottom - 0.8 || rule.y2 <= box.top + 0.8)) continue
                    val end = minOf(rule.y2, box.bottom)
                    if (!isReturn && reached == box.top && rule.y1 > box.top + 0.8) ambiguous()
                    missing += maxOf(0.0, rule.y1 - reached)
                    covered += end - maxOf(reached, rule.y1)
                    if (rule.y1 - 0.8 <= center && center <= rule.y2 + 0.8) centered = true
                    reached = end
                }
                // A short mark inside a joint return lesson is not a period boundary.
                if (covered == 0.0 || (isReturn && covered * 2 < height)) continue
                // A return divider through the middle may be clipped near the borders. Exam strokes must reach both.
                val complete = if (isReturn) centered else reached >= box.bottom - 0.8 && missing + maxOf(0.0, box.bottom - reached) <= 2
                if (abs(position - x) <= 0.5 || !complete) ambiguous()
                return position
            }
            ambiguous()
        }
        val left = edge(verticals.headMap(x, true).descendingKeySet())
        val right = edge(verticals.tailMap(x, false).keys)
        return box.copy(left = left, right = right)
    }
}
