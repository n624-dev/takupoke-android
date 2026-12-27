package jp.n624.takupoke.core.recovery

import jp.n624.takupoke.core.pdf.PDF239WeeklyGeometry
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.intersection

/** Reads the lesson cells of a page whose headings are known. */
internal class RecoveryCellReader(private val builder: RecoveryDocumentBuilder) {
    /** A lesson cell while its rows are assigned. */
    private class Draft(val id: String) {
        val sourceIds = mutableListOf<String>()
        val blankFields = mutableListOf<String>()
        val bindings = mutableListOf<RecoveryLessonBinding>()
        val scopes = mutableListOf<RecoveryRoleScope>()
        val separators = sortedMapOf<String, String>()
        var mode = RecoveryBindingMode.fixed
        var proof: RecoveryOrderedRowProof? = null
    }

    private class LabelledRow(val role: RecoveryRole, val label: List<PDFGlyph>, val body: List<PDFGlyph>)

    private val ruled get() = builder.genericRuled

    /** Claim a printed box once. Stack subdivisions only when all their slots agree. */
    fun readWeekly(sheet: RecoverySheet, claims: List<PDF239WeeklyGeometry.Claim<Unit>>, references: List<PDFBox>) {
        // Shared cells may cross class lines, but never the period's table
        // boundaries. The last row already includes connected subdivisions with
        // print. An empty one below its label adds nothing to the class height.
        val lastClass = claims.maxOfOrNull { it.classIndex }
        for ((column, period) in claims.groupBy { it.column }) {
            val top = period.minOf { it.row.top }
            val bottom = period.maxOf { it.row.bottom }
            val x = sheet.periods[column].cx
            val contained = period.all {
                val ends = it.box.bottom <= bottom + 0.8 || it.classIndex == lastClass && it.content.text.isEmpty()
                it.box.top >= top - 0.8 && ends && x in it.box.left..it.box.right &&
                    it.box.bottom > it.row.top && it.box.top < it.row.bottom
            }
            if (!contained) throw ambiguous(Stage.gridCell)
            // Grouping by physical box would otherwise separate incompatible
            // subdivisions into independent cells for the same class and period.
            for (parts in period.groupBy { it.classIndex }.values) {
                val occupied = parts.filter { it.content.text.isNotEmpty() }
                if (occupied.size < 2) continue
                val coverage = occupied.map { claim ->
                    builder.work.charge(sheet.periods.size)
                    sheet.periods.indices.filter { sheet.periods[it].cx in claim.box.left..claim.box.right }
                }
                if (coverage.distinct().size > 1) throw ambiguous(Stage.gridCell)
            }
        }
        val physical = claims.groupBy { it.physicalKey }
        val cells = physical.values.groupBy { group -> group.map { it.classIndex to it.column }.distinct() }
        for ((members, groups) in cells) {
            builder.work.stopIfNeeded()
            val spans = members.groupBy { (row, column) -> row to column / 8 }.map { (axes, columns) ->
                val (row, day) = axes
                span(sheet, sheet.vertical[row], sheet.horizontal[day], columns.map { it.second })
            }
            val parts = groups.map { group ->
                val part = group.first().box
                if (group.any { it.box != part && sheet.grid.glyphs(it.box) != sheet.grid.glyphs(part) }) throw ambiguous(Stage.gridCell)
                part
            }.sortedBy { it.top }
            val box = parts.first().copy(bottom = parts.last().bottom)
            if (parts.any { it.left != box.left || it.right != box.right }) throw ambiguous(Stage.gridCell)
            readParts(sheet, box, parts, spans, references)
        }
    }

    fun read(sheet: RecoverySheet, contentTop: Double?) {
        val references = sheet.grid.lessonBoxes(sheet.vertical.map { it.row!! }, sheet.periods.map { it.cx }, contentTop)
        for (vertical in sheet.vertical) {
            for (group in sheet.horizontal.indices) {
                val centers = builder.columns(sheet, group)
                val seen = mutableSetOf<PDFBox>()
                for (x in centers) {
                    builder.work.stopIfNeeded()
                    val main = sheet.grid.lessonBox(x, vertical.position)
                    if (seen.add(main)) readCell(sheet, vertical, group, main, x, centers, references, contentTop)
                }
            }
        }
    }

    private fun readCell(
        sheet: RecoverySheet, vertical: RecoverySheet.Axis, group: Int, main: PDFBox, x: Double,
        centers: List<Double>, references: List<PDFBox>, contentTop: Double?,
    ) {
        val row = vertical.row!!
        val horizontal = sheet.horizontal[group]
        val covered = (1..builder.periodCount).filter { main.left < centers[it - 1] && centers[it - 1] < main.right }
        if (covered.isEmpty()) throw ambiguous()
        val cuts = sheet.page.lines.filter {
            it.horizontal && it.x1 <= x && x <= it.x2 && row.top + 1 < it.y1 && it.y1 < row.bottom - 1
        }.map { it.y1 }.distinct().sorted()
        val parts = (listOf(row.top) + cuts + row.bottom).zipWithNext { top, bottom ->
            sheet.grid.contentBox(x, (top + bottom) / 2, contentTop)
        }.distinct().sortedBy { it.top }
        val exam = builder.kind == RecoveryDocumentKind.exam
        val classAxis = if (exam) horizontal else vertical
        val dayAxis = if (exam) vertical else horizontal
        val heads = covered.map { group * builder.periodCount + it - 1 }
        val box = PDFBox(main.left, row.top, main.right, row.bottom)
        readParts(sheet, box, parts, listOf(span(sheet, classAxis, dayAxis, heads)), references)
    }

    private fun span(sheet: RecoverySheet, classAxis: RecoverySheet.Axis, dayAxis: RecoverySheet.Axis, heads: List<Int>): RecoverySpan {
        val covered = heads.map { it % builder.periodCount + 1 }
        return RecoverySpan(
            covered.map { RecoverySlot(classAxis.value, dayAxis.value, it) }, classAxis.ids, dayAxis.ids,
            heads.map { sheet.periodIds[it] }, classAxis.region, dayAxis.region,
            covered.zip(heads).associate { (period, head) ->
                "$period" to sheet.above(RecoveryStructure.bounds(listOf(sheet.periods[head])))
            },
        )
    }

    private fun readParts(
        sheet: RecoverySheet, box: PDFBox, parts: List<PDFBox>, spans: List<RecoverySpan>, references: List<PDFBox>,
    ) {
        val draft = Draft("cell-${sheet.number}-${builder.cells.size}")
        val slots = spans.flatMap { it.slots }
        for (part in parts) {
            readPart(sheet, draft, part, references, whole = slots.size == 1 && parts.size == 1, single = parts.size == 1)
        }
        val primary = spans.first()
        val lessonCount = if (draft.mode == RecoveryBindingMode.fixed) draft.bindings.size else draft.scopes.size / 3
        builder.cells += RecoveryCell(
            id = draft.id, page = sheet.number, box = recoveryBox(box),
            inputState = RecoveryInputState.complete, slots = slots,
            sourceIds = draft.sourceIds, blankFields = draft.blankFields, confirmedEmpty = draft.sourceIds.isEmpty(),
            parallelCount = maxOf(1, lessonCount), classHeaderIds = primary.classHeaderIds, dayHeaderIds = primary.dayHeaderIds,
            periodHeaderIds = primary.periodHeaderIds, lessonBindings = draft.bindings, sharedSpans = spans.drop(1),
            classRegion = primary.classRegion, dayRegion = primary.dayRegion, periodRegions = primary.periodRegions,
            bindingMode = draft.mode, roleScopes = draft.scopes, parallelSeparators = draft.separators, orderedRowProof = draft.proof,
        )
    }

    private fun own(sheet: RecoverySheet, draft: Draft, glyphs: List<PDFGlyph>): String =
        builder.add(sheet, glyphs, draft.id).also { draft.sourceIds += it }

    private fun readPart(
        sheet: RecoverySheet, draft: Draft, part: PDFBox, references: List<PDFBox>, whole: Boolean, single: Boolean,
    ) {
        val glyphs = sheet.grid.glyphs(part)
        if (glyphs.isEmpty()) {
            // A uniform background may cover the cell. A separate patch of
            // ink inside it cannot be certified as a free period.
            for (ink in sheet.page.inkAreas) {
                builder.work.charge()
                val area = ink.intersection(part) ?: continue
                if (area != part) throw unsupported(Stage.paintVisibility)
            }
            return
        }
        val rows = RecoveryGrid.contentRows(glyphs)
        val lines = sheet.grid.timetableText(glyphs)
        val texts = rows.map(RecoveryText::joined)
        val labelled = rows.mapNotNull(::labelled)
        val allLabelled = labelled.size == 3 && labelled.map { it.role }.toSet().size == 3
        if (ruled) {
            val completeLabels = rows.size == 3 && allLabelled && labelled.any { it.role == RecoveryRole.subject && it.body.isNotEmpty() }
            if (!completeLabels && !(whole && ordered(rows, texts, lines))) throw ambiguous(Stage.lessonLines)
        }
        if (allLabelled) {
            requireOneLesson(labelled.map { RecoveryText.joined(it.body) })
            if (draft.bindings.isNotEmpty()) throw ambiguous()
            addLabelledRows(sheet, draft, part, labelled.sortedBy { it.label[0].y })
            return
        }
        val fields = try {
            sheet.grid.lessonFields(part, lines, references)
        } catch (error: PDFParseError) {
            if (error.code != Code.ambiguous && error.code != Code.unsupported) throw error
            null
        }
        if (fields == null || texts.any(RecoveryRole::hasLabelPrefix)) {
            if (draft.bindings.isNotEmpty()) throw ambiguous(Stage.lessonLines)
            val request = RecoveryStructure.request(recoveryBox(part), glyphs)
            val roles = RecoveryStructure.resolve(request, builder.work)
            if (roles != null) {
                addResolvedRoles(sheet, draft, roles)
            } else {
                builder.unresolvedCellIds += draft.id
                request.units.forEach { own(sheet, draft, it.glyphs) }
            }
            return
        }
        if (draft.mode != RecoveryBindingMode.fixed) throw ambiguous(Stage.lessonLines)
        val counts = fields.map { RecoveryText.parts(it).size }
        val parallel = counts.all { it == 2 }
        if (counts.count { it > 1 } >= 2 && !parallel) throw ambiguous(Stage.parallelLessons)
        if (parallel) addParallel(sheet, draft, rows, single) else addFields(sheet, draft, rows, texts, lines, fields)
    }

    private fun addFields(
        sheet: RecoverySheet, draft: Draft, rows: List<List<PDFGlyph>>, texts: List<String>, lines: List<String>, fields: List<String>,
    ) {
        if (rows.size != lines.size) throw ambiguous(Stage.fragmentAlignment)
        var offset = 0
        val ids = fields.map { field ->
            if (field.isEmpty()) return@map emptyList()
            if (texts.getOrNull(offset) != field) throw ambiguous()
            listOf(own(sheet, draft, rows[offset++]))
        }
        draft.bindings += RecoveryLessonBinding(ids[0], ids[1], ids[2])
        if (ruled) {
            if (ids.any { it.isEmpty() } || draft.bindings.size != 1) throw ambiguous(Stage.lessonLines)
            draft.proof = RecoveryOrderedRowProof(1, ids.flatten(), rows.map(::pieces))
        }
        if (ids[1].isEmpty()) draft.blankFields += RecoveryRole.teacher.name
        if (ids[2].isEmpty()) draft.blankFields += RecoveryRole.room.name
    }

    private fun pieces(row: List<PDFGlyph>) =
        row.map { RecoveryOrderedRowPiece(it.text, RecoveryBox(it.x, it.y, it.width, it.height), it.sourceLine, it.sourceOrder) }

    private fun labelled(row: List<PDFGlyph>): LabelledRow? {
        if (!row.all { singleCharacter(it.text) }) return null
        val text = RecoveryText.joined(row)
        for (role in RecoveryRole.entries) for (label in role.labels) {
            if (text.startsWith("$label:") || text.startsWith("$label：")) {
                return LabelledRow(role, row.take(label.length + 1), row.drop(label.length + 1))
            }
        }
        return null
    }

    /** The established subject, teacher and room rows, for an undivided cell of one period only. */
    private fun ordered(rows: List<List<PDFGlyph>>, texts: List<String>, lines: List<String>): Boolean {
        if (rows.size != 3 || lines != texts) return false
        val boxes = rows.map(RecoveryStructure::bounds)
        return rows.all { labelled(it) == null && RecoveryOrderedRowProof.singleRow(pieces(it)) } &&
            texts.all { it.isNotBlank() && !RecoveryRole.hasLabelPrefix(it) && !RecoveryText.hasSeparator(it) } &&
            boxes.zipWithNext().all { (a, b) -> a.bottom < b.y }
    }

    /** One label per role cannot say which of two printed subjects belongs to which teacher. */
    private fun requireOneLesson(values: List<String>) {
        if (values.count { RecoveryText.parts(it).size > 1 } >= 2) throw ambiguous(Stage.parallelLessons)
    }

    private fun addLabelledRows(sheet: RecoverySheet, draft: Draft, part: PDFBox, rows: List<LabelledRow>) {
        draft.mode = RecoveryBindingMode.roleProposal
        val lesson = draft.scopes.size / 3
        val labels = rows.map { RecoveryStructure.bounds(it.label) }
        val whole = rows.map { RecoveryStructure.bounds(it.label + it.body) }
        fun border(index: Int): Double = when {
            index == 0 -> part.top
            index == 3 -> part.bottom
            ruled -> (whole[index - 1].bottom + whole[index].y) / 2
            else -> (labels[index - 1].y + labels[index].y) / 2
        }
        rows.forEachIndexed { index, row ->
            val label = labels[index]
            val labelId = own(sheet, draft, row.label)
            val top = border(index)
            val bottom = border(index + 1)
            if (ruled) {
                val inside = whole[index].y >= top && whole[index].bottom <= bottom
                if (!inside || row.body.isEmpty() && row.role == RecoveryRole.subject) throw ambiguous(Stage.lessonLines)
            }
            if (row.body.isEmpty()) draft.blankFields += row.role.name else own(sheet, draft, row.body)
            draft.scopes += RecoveryRoleScope(
                lesson, row.role, sheet.number,
                RecoveryBox(label.right, top, part.right - label.x - label.width, bottom - top),
                listOf(labelId), sheet.left(label), RecoveryRoleProof.inlineLabel, row.body.isEmpty(),
            )
        }
    }

    private fun addResolvedRoles(sheet: RecoverySheet, draft: Draft, roles: List<RecoveryStructure.Role>) {
        requireOneLesson(roles.map { role -> role.body.joinToString("") { it.text } })
        draft.mode = RecoveryBindingMode.roleProposal
        val lesson = draft.scopes.size / 3
        for (role in roles) {
            val labels = role.labels.map { own(sheet, draft, it.glyphs) }
            role.body.forEach { own(sheet, draft, it.glyphs) }
            if (role.body.isEmpty()) draft.blankFields += role.role.name
            draft.scopes += RecoveryRoleScope(
                lesson, role.role, sheet.number, role.scope, labels, sheet.left(role.labelBox),
                RecoveryRoleProof.inlineLabel, role.body.isEmpty(),
            )
        }
    }

    /** 「科目A・科目B」 with matching teachers and rooms: exactly two lessons, divided at the printed marks. */
    private fun addParallel(sheet: RecoverySheet, draft: Draft, rows: List<List<PDFGlyph>>, single: Boolean) {
        fun mark(glyph: PDFGlyph) = glyph.text == "・" || glyph.text == "･"
        if (rows.size != 3 || !single || rows.any { row -> row.count(::mark) != 1 }) throw ambiguous(Stage.parallelLessons)
        val ids = rows.zip(RecoveryRole.entries).map { (row, role) ->
            val at = row.indexOfFirst(::mark)
            draft.separators[role.name] = own(sheet, draft, listOf(row[at]))
            listOf(row.take(at), row.drop(at + 1)).map { part ->
                if (part.isEmpty()) {
                    if (role == RecoveryRole.subject) throw ambiguous(Stage.emptySubject)
                    draft.blankFields += role.name
                    emptyList()
                } else {
                    listOf(own(sheet, draft, part))
                }
            }
        }
        for (variant in 0..1) draft.bindings += RecoveryLessonBinding(ids[0][variant], ids[1][variant], ids[2][variant])
    }
}
