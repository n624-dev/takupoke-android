package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import kotlin.math.abs

/** Assigns the rows of a cell to roles from complete printed labels such as 「科目:」, even when a label is folded. */
internal object RecoveryStructure {
    class Unit(val id: String, val glyphs: List<PDFGlyph>, val box: RecoveryBox) {
        val text: String get() = RecoveryText.joined(glyphs)
    }

    class Request(val box: RecoveryBox, val units: List<Unit>, val rows: List<Double>, val columns: List<Double>)

    class Role(
        val role: RecoveryRole,
        val labels: List<Unit>,
        val body: List<Unit>,
        val scope: RecoveryBox,
        val labelBox: RecoveryBox,
    )

    /** The label units of one role with the nearest measured margins around them. */
    private class Claim(val labels: List<Unit>, val top: Double, val bottom: Double, val left: Double)

    fun bounds(glyphs: List<PDFGlyph>): RecoveryBox {
        if (glyphs.isEmpty()) throw ambiguous()
        val x = glyphs.minOf { it.x }
        val y = glyphs.minOf { it.y }
        return RecoveryBox(x, y, glyphs.maxOf { it.x + it.width } - x, glyphs.maxOf { it.y + it.height } - y)
    }

    private fun validBounds(glyphs: List<PDFGlyph>): RecoveryBox = bounds(glyphs).also { if (!it.valid) throw ambiguous() }

    /** Splits a printed row where the space is wider than the space between characters. */
    fun groups(row: List<PDFGlyph>): List<List<PDFGlyph>> {
        val groups = mutableListOf<MutableList<PDFGlyph>>()
        for (glyph in row) {
            val last = groups.lastOrNull()?.last()
            if (last == null || glyph.x - last.x - last.width > maxOf(2.0, minOf(last.height, glyph.height) * 0.55)) {
                groups.add(mutableListOf(glyph))
            } else {
                groups.last().add(glyph)
            }
        }
        return groups
    }

    fun request(box: RecoveryBox, glyphs: List<PDFGlyph>): Request {
        if (!box.valid || glyphs.isEmpty() || glyphs.size > 512) throw overLimit()
        val units = mutableListOf<Unit>()
        for (row in RecoveryGrid.contentRows(glyphs)) {
            if (!row.all { box.contains(validBounds(listOf(it))) }) throw ambiguous()
            for (group in groups(row)) units += Unit("g${units.size}", group, validBounds(group))
        }
        if (units.size > 64) throw overLimit()
        return Request(
            box, units,
            rows = gaps(units.map { it.box.y to it.box.bottom }, box.y, box.bottom),
            columns = gaps(units.map { it.box.x to it.box.right }, box.x, box.right),
        )
    }

    private fun gaps(intervals: List<Pair<Double, Double>>, first: Double, last: Double): List<Double> {
        val merged = mutableListOf<Pair<Double, Double>>()
        for (range in intervals.sortedBy { it.first }) {
            val previous = merged.lastOrNull()
            if (previous != null && range.first <= previous.second) {
                merged[merged.lastIndex] = previous.first to maxOf(previous.second, range.second)
            } else {
                merged += range
            }
        }
        val middles = merged.zipWithNext().filter { (a, b) -> b.first - a.second >= 0.5 }.map { (a, b) -> (a.second + b.first) / 2 }
        return listOf(first) + middles + last
    }

    /**
     * Every unit of the label column must belong to exactly one of three separate labels, and every other unit to
     * exactly one label's rows. Returns the roles from top to bottom, or null when the claims do not prove that.
     */
    private fun verify(request: Request, claims: List<Claim>): List<Role>? {
        class Area(val role: RecoveryRole, val claim: Claim, val scope: RecoveryBox, val label: RecoveryBox)

        val box = request.box
        val used = mutableSetOf<String>()
        val areas = mutableListOf<Area>()
        for ((role, claim) in RecoveryRole.entries.zip(claims)) {
            if (claim.top >= claim.bottom || claim.left <= box.x || claim.left >= box.right) return null
            if (!claim.labels.all { used.add(it.id) }) return null
            val label = validBounds(claim.labels.flatMap { it.glyphs })
            val height = claim.labels.maxOf { it.box.height }
            val scope = RecoveryBox(claim.left, claim.top, box.x + box.width - claim.left, claim.bottom - claim.top)
            val inColumn = claim.labels.all {
                it.box.x - box.x <= height && abs(it.box.x - claim.labels[0].box.x) <= height * 0.5
            }
            val beside = label.right <= scope.x && label.y >= scope.y && label.bottom <= scope.bottom
            if (!box.contains(scope) || !inColumn || !beside || areas.any { it.scope.overlapsRows(scope) }) return null
            areas += Area(role, claim, scope, label)
        }
        val body = request.units.filter { it.id !in used }
        if (body.isEmpty() || body.any { it.box.x - box.x <= it.box.height }) return null
        val assigned = areas.map { mutableListOf<Unit>() }
        for (unit in body) {
            val area = areas.indices.singleOrNull {
                areas[it].scope.contains(unit.box) && unit.box.y >= areas[it].label.y && unit.box.bottom <= areas[it].label.bottom
            } ?: return null
            assigned[area] += unit
        }
        if (assigned[RecoveryRole.subject.ordinal].isEmpty()) return null
        return areas.mapIndexed { index, area -> Role(area.role, area.claim.labels, assigned[index], area.scope, area.label) }
            .sortedBy { it.scope.y }
    }

    /** The only assignment the printed labels allow. Null when there is none; two different ones are an error. */
    fun resolve(request: Request, work: RecoveryValidationWork): List<Role>? {
        val box = request.box
        if (request.units.isEmpty() || request.units.size > 64 || request.rows.size + request.columns.size > 132) throw overLimit()
        val required = request.units.filter { it.box.x - box.x <= it.box.height }.map { it.id }.toSet()
        if (required.size > 9) return null
        if (request.units.sumOf { it.glyphs.size } > 512) throw overLimit()
        val ordered = request.units.sortedWith(compareBy({ it.box.y }, { it.box.x }))
        val texts = ordered.map { unit ->
            work.charge(unit.glyphs.sumOf { RecoveryText.bytes(it.text) + 2 } + 1)
            RecoveryText.key(unit.text)
        }

        fun measure(indices: List<Int>): Claim? {
            work.charge(indices.size + request.rows.size + request.columns.size + 1)
            val units = indices.map { ordered[it] }
            val label = validBounds(units.flatMap { it.glyphs })
            return Claim(
                units,
                top = request.rows.filter { it <= label.y }.maxOrNull() ?: return null,
                bottom = request.rows.filter { it >= label.bottom }.minOrNull() ?: return null,
                left = request.columns.filter { it >= label.right && it > box.x && it < box.right }.minOrNull() ?: return null,
            )
        }

        fun claims(role: RecoveryRole): List<Claim> {
            val targets = role.labels.map { RecoveryText.key("$it:") }
            val claims = mutableListOf<Claim>()
            fun search(start: Int, chain: List<Int>, prefix: String) {
                if (chain.size == 3) return
                for (index in start until ordered.size) {
                    work.charge(RecoveryText.bytes(texts[index]) + RecoveryText.bytes(prefix) + 1)
                    val text = prefix + texts[index]
                    if (targets.none { it.startsWith(text) }) continue
                    if (text in targets) measure(chain + index)?.let { claims += it }
                    search(index + 1, chain + index, text)
                }
            }
            search(0, emptyList(), "")
            return claims
        }

        val candidates = RecoveryRole.entries.map { role -> claims(role).ifEmpty { return null } }
        var accepted: List<Role>? = null
        var signature: String? = null
        for (subject in candidates[0]) for (teacher in candidates[1]) {
            work.charge(subject.labels.size + teacher.labels.size + 7)
            if (subject.labels.any { it in teacher.labels }) continue
            for (room in candidates[2]) {
                work.charge(request.units.size * 4 + request.rows.size + request.columns.size + room.labels.size + 4)
                val labels = (subject.labels + teacher.labels + room.labels).map { it.id }
                if (labels.toSet().size != labels.size || !labels.containsAll(required)) continue
                val roles = verify(request, listOf(subject, teacher, room)) ?: continue
                val partition = roles.sortedBy { it.role }.joinToString("|") { role ->
                    role.labels.joinToString(",") { it.id } + "/" + role.body.joinToString(",") { it.id }
                }
                if (signature != null && signature != partition) throw ambiguous(Stage.lessonLines)
                if (accepted == null) accepted = roles
                signature = partition
            }
        }
        return accepted
    }
}
