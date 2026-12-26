package jp.n624.takupoke.core.recovery

import java.time.Instant
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialLibrary
import jp.n624.takupoke.core.materials.MaterialSource
import jp.n624.takupoke.core.materials.MaterialRecovery
import jp.n624.takupoke.core.pdf.strictComparisonSnapshot
import java.security.MessageDigest
import jp.n624.takupoke.core.changes.temporary
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.text
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class RecoveryEvidenceTest {
    private val hash = RecoveryFixtures.digest
    private val stop = PDFParseError(PDFParseError.Code.cancelled)
    private val week = RecoveryDocumentKind.timetable

    @Test
    fun missingAmbiguousAndUnreadableCellsAreNeverFreePeriods() {
        val (doc, result) = RecoveryFixtures.read("week-plain")
        assertEquals(emptyList(), RecoveryValidator.validate(doc, result).errors)
        val cell = doc.cells.single { !it.confirmedEmpty }
        val other = doc.cells.first { it.confirmedEmpty }
        val recovered = result.cells.single { it.cellId == cell.id }
        val lesson = recovered.lessons.single()
        fun changed(replacement: RecoveryCell) = doc.copy(cells = doc.cells.map { if (it.id == replacement.id) replacement else it })
        fun output(replacement: RecoveredCell) = result.copy(cells = result.cells.map { if (it.cellId == cell.id) replacement else it })
        fun field(replacement: RecoveryLesson) = output(recovered.copy(lessons = listOf(replacement)))
        fun refuses(code: String, input: RecoveryDocument = doc, answer: RecoveryResult = result) {
            val errors = RecoveryValidator.validate(input, answer).errors
            assertTrue(code in errors, "$code missing in $errors")
        }
        for (state in listOf(RecoveryValueState.unreadable, RecoveryValueState.missing, RecoveryValueState.ambiguous)) {
            refuses("cellState", answer = output(recovered.copy(state = state)))
        }
        refuses("incompleteDocument", doc.copy(complete = false))
        refuses("incompleteCell", changed(cell.copy(inputState = RecoveryInputState.partial)))
        refuses("coverage", doc.copy(cells = doc.cells - cell))
        refuses("resultCoverage", answer = result.copy(cells = result.cells - recovered))
        refuses("duplicateIds", doc.copy(sources = doc.sources + doc.sources.first()))
        refuses("sourcePosition", doc.copy(sources = doc.sources.map {
            if (it.id in cell.sourceIds) it.copy(cellId = other.id) else it
        }))
        refuses("fieldEvidence", answer = field(lesson.copy(room = lesson.room.copy(value = "架空教室B"))))
        refuses("fieldEvidence", answer = field(lesson.copy(teacher = lesson.teacher.copy(value = "架空教"))))
        refuses("fieldEvidence", answer = field(lesson.copy(teacher = lesson.subject, subject = lesson.teacher)))
        val blank = RecoveryField(RecoveryValueState.empty, "", emptyList())
        refuses("falseBlankField", changed(cell.copy(blankFields = listOf("teacher"))), field(lesson.copy(teacher = blank)))
        refuses("falseEmpty", answer = output(recovered.copy(state = RecoveryValueState.empty, lessons = emptyList())))
        refuses("documentIdentity", answer = result.copy(schoolYear = 2025))
        refuses("sourceHash", answer = result.copy(pdfHash = "b".repeat(64)))
        refuses("versions", answer = result.copy(metadata = result.metadata.copy(recoverySchemaVersion = RecoveryValidator.schemaVersion + 1)))
        refuses("cellOverlap", changed(other.copy(box = cell.box)))
        refuses("dayBinding", changed(cell.copy(dayRegion = assertNotNull(cell.dayRegion).copy(axis = RecoveryHeaderAxis.left))))
        assertFalse(RecoveryValidator.validate(doc.copy(sources = doc.sources.map {
            if (it.id in cell.classHeaderIds) it.copy(text = "3_ES") else it
        }), result).canAdopt)
        assertFalse(RecoveryBox(Double.MAX_VALUE, 1.0, Double.MAX_VALUE, 1.0).valid)
        assertSame(stop, assertFailsWith<PDFParseError> { RecoveryEngine.run(doc) { throw stop } })
    }

    @Test
    fun rowOrderCannotBeChangedBySwappingBothBindingsAndResults() {
        val (doc, result) = RecoveryFixtures.read("day-ordered")
        val cell = doc.cells.first { it.orderedRowProof != null }
        val proof = assertNotNull(cell.orderedRowProof)
        val binding = cell.lessonBindings.single()
        val swapped = binding.copy(subject = binding.teacher, teacher = binding.subject)
        val ids = swapped.subject + swapped.teacher + swapped.room
        val bad = cell.copy(sourceIds = ids, lessonBindings = listOf(swapped), orderedRowProof = proof.copy(sourceIds = ids))
        val answer = result.copy(cells = result.cells.map {
            if (it.cellId != cell.id) it else {
                val lesson = it.lessons.single()
                it.copy(lessons = listOf(lesson.copy(subject = lesson.teacher, teacher = lesson.subject)))
            }
        })
        fun replace(value: RecoveryCell) = doc.copy(cells = doc.cells.map { if (it.id == cell.id) value else it })
        assertTrue("orderedRowEvidence" in RecoveryValidator.validate(replace(bad), answer).errors)
        val dropped = cell.copy(lessonBindings = listOf(swapped), orderedRowProof = null)
        assertTrue("orderedRowEvidence" in RecoveryValidator.validate(replace(dropped), result).errors)
        val oversized = proof.copy(rows = listOf(List(257) { proof.rows.first().first() }) + proof.rows.drop(1))
        assertFalse(RecoveryValidator.validate(replace(cell.copy(orderedRowProof = oversized)), result).canAdopt)
    }

    @Test
    fun storedGeometryRoundTripsAndCannotBeBackdated() {
        val (doc, result) = RecoveryFixtures.read("day-ordered")
        val encoded = Json.encodeToString(RecoveryDocument.serializer(), doc)
        assertEquals(doc, Json.decodeFromString(RecoveryDocument.serializer(), encoded))
        assertEquals(result, Json.decodeFromString(RecoveryResult.serializer(), Json.encodeToString(RecoveryResult.serializer(), result)))
        for (version in listOf(7, RecoveryValidator.version - 1, RecoveryValidator.version, RecoveryValidator.version + 1)) {
            val answer = result.copy(metadata = result.metadata.copy(validatorVersion = version))
            val receipt = RecoveryValidator.accept(doc, answer, Instant.ofEpochSecond(1770000000))
            val saved = RecoveryAdopted(doc, answer, receipt)
            assertTrue(RecoveryValidator.previouslyAccepted(saved, hash))
            assertEquals(version == RecoveryValidator.version, RecoveryValidator.canReuse(saved, hash))
        }
    }

    @Test
    fun orderedRolesNeedThreeSeparateUnlabelledRowsAndFullCoverage() {
        val pages = RecoveryFixtures.pages("day-ordered")
        val first = pages.first()
        fun refuses(input: List<PDFPageLayout>) {
            val error = assertFailsWith<PDFParseError> { RecoveryDocumentBuilder.build(input, week, hash) }
            assertTrue(error.code in setOf(PDFParseError.Code.ambiguous, PDFParseError.Code.unsupported))
        }
        fun change(glyphs: List<PDFGlyph>) = refuses(listOf(first.copy(glyphs = glyphs)) + pages.drop(1))
        val body = first.glyphs.filter { it.x in 100.0..139.0 && it.y in 80.0..124.0 }
        val subject = body.filter { it.y == 88.0 }
        assertEquals("架空科目甲", subject.text())
        change(first.glyphs.filterNot { it in body && it.y == 99.0 })
        change(first.glyphs.map { if (it == subject.first()) it.copy(text = "・") else it })
        change(first.glyphs.map { if (it in body && it.y == 99.0) it.copy(y = 88.0) else it })
        change(first.glyphs.map {
            val i = subject.indexOf(it)
            if (i in 0..2) it.copy(text = "科目："[i].toString()) else it
        })
        change(first.glyphs - subject.toSet() + subject.first().copy(text = subject.text(), width = 15.0))
        change(first.glyphs.map { it.copy(sourceLine = null, sourceOrder = null) })
        change(first.glyphs.map { if (it in body && it.x >= 108) it.copy(x = it.x + 20) else it })
        refuses(pages.dropLast(1))
        refuses(pages.map { page -> page.copy(glyphs = page.glyphs.filterNot { it.x < 100 && it.y == 98.0 }) })
        fun pieces(space: Double) = listOf(
            RecoveryOrderedRowPiece("架", RecoveryBox(0.0, 0.0, 5.0, 9.0), 1, 1),
            RecoveryOrderedRowPiece(" ", RecoveryBox(5.0, 0.0, space, 9.0), 1, 2),
            RecoveryOrderedRowPiece("空", RecoveryBox(5 + space, 0.0, 5.0, 9.0), 1, 3),
        )
        assertTrue(RecoveryOrderedRowProof.singleRow(pieces(5.0)))
        assertFalse(RecoveryOrderedRowProof.singleRow(pieces(40.0)))
    }

    @Test
    fun malformedRepeatedPeriodEvidenceCanBeCancelled() {
        val (doc, result) = RecoveryFixtures.read("week-plain")
        val first = doc.periodEvidence.getValue("1").first()
        val second = doc.periodEvidence.getValue("2").first()
        val bad = doc.copy(
            periodEvidence = doc.periodEvidence + ("1" to (List(39999) { second } + first)),
            cells = doc.cells.map { if (it.slots.first().period == 1) it.copy(periodHeaderIds = List(40000) { first }) else it },
        )
        assertFalse(RecoveryValidator.validate(bad, result).canAdopt)
        var checks = 0
        assertSame(stop, assertFailsWith<PDFParseError> {
            RecoveryValidator.validate(bad, result) { if (++checks == 15) throw stop }
        })
        assertEquals(15, checks)
    }

    @Test
    fun indexPreservesOriginalOrderAndFindsTallOrphans() {
        val sources = listOf(
            RecoverySource("tall", "other", 1, "原文", RecoveryBox(12.0, 1.0, 2.0, 1000.0)),
            RecoverySource("later", "cell", 1, "後", RecoveryBox(30.0, 920.0, 2.0, 2.0)),
            RecoverySource("earlier", "cell", 1, "前", RecoveryBox(20.0, 910.0, 2.0, 2.0)),
        )
        val index = RecoverySourceIndex(sources, RecoveryValidationWork())
        assertEquals(sources.drop(1), index.ofCell("cell"))
        val area = RecoveryBox(10.0, 900.0, 50.0, 50.0)
        val found = mutableListOf<RecoverySource>()
        assertTrue(index.allInside(1, area, found::add))
        assertEquals(sources.toSet(), found.toSet())
        assertEquals(3, found.size)
        assertFalse(index.allInside(1, area) { it.cellId == "cell" })
        assertTrue(index.allInside(2, area) { false })
    }

    @Test
    fun indexCreationSearchAndConcatenationSpendTheSameBudget() {
        val source = RecoverySource("0", "cell", 1, "x".repeat(4096), RecoveryBox(10.0, 10.0, 1.0, 1000.0))
        val large = List(10000) { source.copy(id = it.toString()) }
        fun limited(body: () -> Unit) = assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> { body() }.code)
        limited { RecoverySourceIndex(large, RecoveryValidationWork()) }
        val work = RecoveryValidationWork()
        val single = RecoverySourceIndex(listOf(source), work)
        work.charge(RecoveryValidationWork.maximum - 5000)
        limited { single.original(listOf("0")) }

        val small = large.take(1000).map { it.copy(text = "原文") }
        val area = RecoveryBox(0.0, 100.0, 50.0, 50.0)
        var searching = false
        val index = RecoverySourceIndex(small, RecoveryValidationWork { if (searching) throw stop })
        searching = true
        assertSame(stop, assertFailsWith<PDFParseError> { index.allInside(1, area) { true } })
        val bounded = RecoveryValidationWork()
        val one = RecoverySourceIndex(small.take(1), bounded)
        bounded.charge(RecoveryValidationWork.maximum - 100)
        limited { repeat(100) { one.allInside(1, area) { true } } }
    }

    @Test
    fun titleMarkersKeepThePrintedRangesAndRejectMalformedNumbers() {
        for (title in listOf(
            "令和8年度令和８年度", "２０２６年度令和8年度", "令和⑧年度2026年度", "令 和 8 年 度2 0 2 6 年 度", "㋿8年度2026年度", "令和8年度𝟚𝟘𝟚𝟞年度",
        )) {
            val markers = RecoveryText.yearMarkers(title)
            assertEquals(listOf(2026, 2026), markers.map { it.year })
            val chars = RecoveryText.characters(title)
            assertEquals(title, markers.flatMap { chars.subList(it.first, it.end) }.joinToString(""))
        }
        for (invalid in listOf(
            "令和100年度", "令和0年度", "12026年度", "202年度", "10000年度", "999999999999999999999999年度", "令和①⓪⓪年度",
            "１２０２６年度", "令 和 1 0 0 年 度", "1 2 0 2 6 年 度", "令和Ⅸ年度", "ⅯⅯⅩⅩⅥ年度", "令和ⅰ年度", "令和Ⅸ年度", "令和九年度", "令和年度",
        )) {
            assertEquals(PDFParseError.Stage.yearHeading, assertFailsWith<PDFParseError>(invalid) {
                RecoveryText.yearMarkers("令和8年度${invalid}前期時間割")
            }.stage)
        }
    }

    @Test
    fun everyRepeatedYearMustAgreeAcrossAllThreeKinds() {
        for (kind in RecoveryDocumentKind.entries) {
            val original = when (kind) {
                week -> RecoveryFixtures.pages("week-plain")
                RecoveryDocumentKind.exam -> RecoveryFixtures.pages("exam-pages")
                RecoveryDocumentKind.`return` -> RecoveryFixtures.pages("return-merged")
                else -> error("unexpected document")
            }
            val era = if (kind == week) 14 else 8
            val year = era + 2018
            fun pages(years: String): List<PDFPageLayout> {
                val page = original.first()
                val suffix = if (kind == week) "前期時間割" else if (kind == RecoveryDocumentKind.exam) "試験時間割" else "試験返却時間割"
                val title = RecoveryText.characters(years + suffix).mapIndexed { i, c -> PDFGlyph(c, 20.0 + i * 4, 20.0, 4.0, 4.0) }
                return listOf(page.copy(glyphs = page.glyphs.filter { it.y > 26 } + title)) + original.drop(1)
            }
            val marker = "令和${era}年度"
            val spaced = "令 和 ${era.toString().toList().joinToString(" ")} 年 度${year.toString().toList().joinToString(" ")} 年 度"
            val valid = listOf(marker + marker, "${year}年度$marker", spaced, "㋿${era}年度${year}年度") +
                if (kind == week) emptyList() else listOf("${marker}𝟚𝟘𝟚𝟞年度")
            for (title in valid) {
                val (doc, result) = RecoveryEngine.recover(pages(title), kind, hash)
                assertEquals(year, doc.schoolYear)
                assertEquals(original.size + 1, doc.yearEvidence.distinct().size)
                assertEquals(doc.cells.size, result.cells.size)
                assertEquals(when (kind) {
                    RecoveryDocumentKind.exam -> 24
                    RecoveryDocumentKind.`return` -> 680
                    else -> 120
                }, doc.requiredSlots.size)
                val preview = RecoveryFixtures.preview(doc, result, SchoolDataPeriod(year, 1))
                if (kind == week) {
                    assertEquals(listOf("架空科目甲"), RecoveryConversion.timetable(preview).lessons.map { it.names.subject })
                } else {
                    val expected = if (kind == RecoveryDocumentKind.exam) 4 else 5
                    assertEquals(expected, RecoveryConversion.special(preview).lessons.size)
                }
            }
            val other = "令和${era - 1}年度"
            for (bad in listOf(other + marker, marker + other) + listOf(
                "令和100年度", "1${year}年度", "令和0年度", "99999999999999999999年度", "令 和 1 0 0 年 度", "令和Ⅸ年度",
                "令和${era + 1}年度", "㋿${era + 1}年度", "令和九年度", "令和年度", "𝟚𝟘𝟚𝟟年度",
            ).map { marker + it }) {
                assertEquals(PDFParseError.Stage.yearHeading, assertFailsWith<PDFParseError>(bad) {
                    RecoveryDocumentBuilder.build(pages(bad), kind, hash)
                }.stage)
            }
        }
    }

    private val box = RecoveryBox(100.0, 80.0, 40.0, 45.0)
    private fun folded() = listOf(
        PDFGlyph("科", 102.0, 82.0, 2.0, 4.0),
        PDFGlyph("目:", 102.0, 88.0, 4.0, 4.0),
        PDFGlyph("担当", 102.0, 96.0, 4.0, 4.0),
        PDFGlyph("教員:", 102.0, 102.0, 6.0, 4.0),
        PDFGlyph("教室:", 102.0, 111.0, 6.0, 4.0),
        PDFGlyph("架空甲", 122.0, 82.0, 6.0, 4.0),
        PDFGlyph("架空乙", 122.0, 96.0, 6.0, 4.0),
        PDFGlyph("架空丙", 122.0, 111.0, 6.0, 4.0),
    )

    @Test
    fun foldedLabelsUseOnlyTheMeasuredGapsInEitherOrder() {
        val request = RecoveryStructure.request(box, folded())
        with(request) {
            assertEquals(listOf(80.0, 87.0, 94.0, 101.0, 108.5, 125.0), rows)
            assertEquals(listOf(100.0, 115.0, 140.0), columns)
            for (order in listOf(units, units.reversed())) {
                val input = RecoveryStructure.Request(box, order, rows, columns)
                val roles = assertNotNull(RecoveryStructure.resolve(input, RecoveryValidationWork()))
                assertEquals(RecoveryRole.entries.toList(), roles.map { it.role })
                assertEquals(listOf("科目:", "担当教員:", "教室:"), roles.map { it.labels.joinToString("") { label -> label.text } })
                assertEquals(listOf("架空甲", "架空乙", "架空丙"), roles.map { it.body.single().text })
                assertEquals(listOf(80.0, 94.0, 108.5), roles.map { it.scope.y })
                assertEquals(listOf(94.0, 108.5, 125.0), roles.map { it.scope.bottom })
            }
        }
        for (bad in listOf(folded()[2].copy(text = "別"), folded()[2].copy(y = 87.0))) {
            val input = RecoveryStructure.request(box, folded().toMutableList().apply { set(2, bad) })
            assertNull(RecoveryStructure.resolve(input, RecoveryValidationWork()))
        }
    }

    @Test
    fun labelSearchChargesTheSharedBudgetAndChecksInsideTheSearch() {
        val request = RecoveryStructure.request(box, folded())
        val work = RecoveryValidationWork()
        work.charge(RecoveryValidationWork.maximum - 10)
        assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> { RecoveryStructure.resolve(request, work) }.code)
        val many = List(65) { PDFGlyph("科", it * 5.0, 1.0, 1.0, 2.0) }
        for (input in listOf(many, List(513) { many.first() })) {
            assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> {
                RecoveryStructure.request(RecoveryBox(0.0, 0.0, 400.0, 10.0), input)
            }.code)
        }
        var checks = 0
        val interruptible = RecoveryValidationWork { if (++checks == 2) throw stop }
        assertSame(stop, assertFailsWith<PDFParseError> { RecoveryStructure.resolve(request, interruptible) })
        assertEquals(2, checks)
    }

    @Test
    fun currentVersionCannotSubstituteForProofOfAcceptance() {
        for (id in listOf("week-plain", "exam-pages", "return-merged")) {
            val (doc, result) = RecoveryFixtures.read(id)
            val receipt = RecoveryValidator.accept(doc, result, Instant.EPOCH)
            val saved = RecoveryAdopted(doc, result, receipt)
            assertTrue(RecoveryValidator.canReuse(saved, hash))
            val wrong = "0".repeat(64)
            assertFalse(RecoveryValidator.canReuse(saved, wrong))
            for (changed in listOf(
                saved.copy(document = doc.copy(complete = false)),
                saved.copy(result = result.copy(cells = result.cells.drop(1))),
                saved.copy(acceptance = receipt.copy(pdfHash = wrong)),
                saved.copy(acceptance = receipt.copy(resultHash = wrong)),
                saved.copy(acceptance = receipt.copy(scopeHash = wrong)),
            )) {
                assertFalse(RecoveryValidator.previouslyAccepted(changed, hash))
                assertFalse(RecoveryValidator.canReuse(changed, hash))
                if (doc.kind != week) {
                    val preview = RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1))
                    val analysis = RecoveryConversion.special(preview, Instant.EPOCH)
                    assertNull(RecoveryConversion.recertifiedSpecial(analysis.copy(recovery = changed), hash))
                }
            }
        }
    }

    @Test
    fun originalIsVerifiedThroughTheLastByteAndAcrossTermChanges() = temporary { root ->
        val file = root.resolve("架空.pdf")
        val bytes = ByteArray(65537) { it.toByte() }
        file.writeBytes(bytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val period = SchoolDataPeriod(2026, 1)
        val source = RecoverySelectedSource(week, file, digest, file.name, file.name, period)
        RecoveryConversion.verifyFile(source, { period }) {}
        var current = period
        assertEquals(PDFParseError.Code.cancelled, assertFailsWith<PDFParseError> {
            RecoveryConversion.verifyFile(source, { current }) { current = SchoolDataPeriod(2026, 2) }
        }.code)
        assertSame(stop, assertFailsWith<PDFParseError> { RecoveryConversion.verifyFile(source, { period }) { throw stop } })
        file.writeBytes(bytes.apply { this[lastIndex] = 1 })
        assertEquals(PDFParseError.Code.storage, assertFailsWith<PDFParseError> {
            RecoveryConversion.verifyFile(source, { period }) {}
        }.code)
    }

    @Test
    fun upgradesPreserveAcceptanceAndCannotOverwriteChangedEvidence() = temporary { root ->
        val (doc, result) = RecoveryFixtures.read("week-plain")
        val current = RecoveryConversion.timetable(RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1)), Instant.EPOCH)
        val previous = current.copy(version = current.version - 1)
        val library = MaterialLibrary(root)
        val file = library.newStagingURL().apply { writeText("PDF") }
        val kind = MaterialKind.timetable
        val key = kind.rawValue
        library.commit(file, kind, MaterialSource(), "架空.pdf", 3, hash, null)
        library.savePDFAnalysis(previous)
        val refusing = MaterialLibrary(root) { _, _ -> throw java.io.IOException() }
        val before = refusing.state
        // On Android a parser upgrade requires another read and explicit adoption.
        assertFalse(refusing.recertifyAcceptedTimetable(hash))
        assertEquals(previous, MaterialRecovery.displayable(previous, hash))
        assertFailsWith<java.io.IOException> { refusing.savePDFAnalysis(current) }
        assertEquals(before, refusing.state)
        assertEquals(previous, MaterialLibrary(root).state.pdfAnalyses[key])
        assertFalse(library.recertifyAcceptedTimetable("other"))
        assertFalse(library.recertifyAcceptedTimetable(hash))
        assertEquals(previous, library.state.pdfAnalyses[key])
        library.savePDFAnalysis(current)
        assertTrue(library.recertifyAcceptedTimetable(hash))
        val saved = MaterialLibrary(root).state
        assertEquals(current, saved.pdfAnalyses[key])
        assertEquals(current.version, saved.pdfParseAttempts[key]?.parserVersion)
        val adopted = assertNotNull(current.recovery)
        val tampered = current.copy(recovery = adopted.copy(document = doc.copy(complete = false)))
        assertFalse(MaterialRecovery.trustsAcquisitionCache(tampered, hash))
        assertTrue(MaterialRecovery.trustsAcquisitionCache(current.copy(recovery = null), hash))
        library.persist(saved.copy(pdfAnalyses = mapOf(key to tampered)))
        assertFalse(library.recertifyAcceptedTimetable(hash))
        val stale = current.copy(recovery = adopted.copy(previousAcceptance = adopted.acceptance))
        assertEquals(PDFParseError.Code.storage, assertFailsWith<PDFParseError> { library.savePDFAnalysis(stale) }.code)
        assertEquals(tampered, MaterialLibrary(root).state.pdfAnalyses[key])
    }

    @Test
    fun fixedFieldsCannotHideRolesAndOnlyInlineLabelsAreEvidence() {
        val (doc, result) = RecoveryFixtures.read("week-plain")
        val output = result.cells.single { it.lessons.isNotEmpty() }
        val lesson = output.lessons.single()
        val value = "教員:架空担当"
        val changed = doc.copy(sources = doc.sources.map { if (it.id in lesson.subject.evidence) it.copy(text = value) else it })
        val answer = result.copy(cells = result.cells.map {
            if (it == output) it.copy(lessons = listOf(lesson.copy(subject = lesson.subject.copy(value = value)))) else it
        })
        assertFalse(RecoveryValidator.validate(changed, answer).canAdopt)
        val (labelled, expected) = RecoveryFixtures.read("week-labels")
        assertEquals(expected, RecoveryEngine.run(labelled))
        val target = labelled.cells.single { it.roleScopes.isNotEmpty() && it.slots == listOf(RecoverySlot("1_1", "1", 1)) }
        assertEquals(3, target.roleScopes.size)
        assertEquals(RecoveryRole.entries.toSet(), target.roleScopes.map { it.role }.toSet())
        val external = target.copy(roleScopes = target.roleScopes.map { it.copy(proof = RecoveryRoleProof.columnHeader) })
        val forged = labelled.copy(cells = labelled.cells.map { if (it == target) external else it })
        assertTrue("roleEvidence" in RecoveryValidator.validate(forged, expected).errors)
    }

    @Test
    fun commonClockCannotDisplaceTheDedicatedReturnDate() {
        val (doc, result) = RecoveryFixtures.read("return-merged")
        val first = "2026-04-01:1"
        val second = "2026-04-02:1"
        val shared = doc.clockBindings.getValue(first).copy(day = "*", commonScope = true)
        val forged = doc.copy(
            times = doc.times + (second to doc.times.getValue(first)),
            clockEvidence = doc.clockEvidence + (second to doc.clockEvidence.getValue(first)),
            clockBindings = doc.clockBindings + (second to shared),
        )
        assertTrue("clockEvidence" in RecoveryValidator.validate(forged, result).errors)
    }

    @Test
    fun aDepartmentMarkerPreservesThePrintedCellAndCannotBeReassigned() {
        for (department in listOf("CN", "IT", "ES")) {
            val page = RecoveryFixtures.pages("week-plain").single()
            val marked = page.copy(glyphs = page.glyphs.map {
                if (it.text == "甲") it.copy(text = "甲（$department）") else it
            })
            val (doc, result) = RecoveryEngine.recover(listOf(marked), week, hash)
            val analysis = RecoveryConversion.timetable(RecoveryFixtures.preview(doc, result, SchoolDataPeriod(2026, 1)), Instant.EPOCH)
            val lesson = analysis.lessons.single()
            assertEquals("1_$department", lesson.className)
            assertEquals("1_1", lesson.sourceClassName)
            assertEquals("架空科目甲（$department）", lesson.names.subject)
            val previous = analysis.copy(version = analysis.version - 1)
            assertEquals(previous, MaterialRecovery.displayable(previous, hash))
            assertNull(RecoveryValidator.recertifiedTimetable(previous, hash))
            assertEquals(analysis, RecoveryValidator.recertifiedTimetable(analysis, hash))
            assertNull(RecoveryValidator.recertifiedTimetable(analysis.copy(lessons = listOf(lesson.copy(className = "1_2"))), hash))
            val strict = assertNotNull(analysis.copy(recovery = null).strictComparisonSnapshot())
            val slot = strict.entries.filterValues { it.isNotEmpty() }.keys.single()
            assertEquals(RecoveryManualComparison.Slot("1_1", "2", 1), slot)
            assertEquals(lesson.names.subject, strict.entries.getValue(slot).single().subject)
        }
    }

    @Test
    fun excessiveRuleCountFailsBeforeGridTraversal() {
        val original = RecoveryFixtures.pages("week-plain").single()
        val page = original.copy(lines = List(1_100_000) { original.lines[it % original.lines.size] })
        assertEquals(PDFParseError.Code.limit, assertFailsWith<PDFParseError> {
            RecoveryDocumentBuilder.build(listOf(page), week, hash)
        }.code)
    }

    @Test
    fun compoundsInTwoRolesCannotBeCertifiedAsOneLesson() {
        for (id in listOf("week-plain", "week-labels")) {
            val (doc, result) = RecoveryFixtures.read(id)
            val cell = result.cells.first { it.lessons.isNotEmpty() }
            val lesson = cell.lessons.single()
            val ends = setOf(lesson.subject.evidence.last(), lesson.room.evidence.last())
            val changed = doc.copy(sources = doc.sources.map { if (it.id in ends) it.copy(text = it.text + "・架空B") else it })
            val compound = lesson.copy(subject = lesson.subject.copy(value = lesson.subject.value + "・架空B"),
                room = lesson.room.copy(value = lesson.room.value + "・架空B"))
            for (version in listOf(RecoveryValidator.version - 1, RecoveryValidator.version)) {
                val forged = result.copy(metadata = result.metadata.copy(validatorVersion = version),
                    cells = result.cells.map { if (it == cell) it.copy(lessons = listOf(compound)) else it })
                assertTrue("parallelLessons" in RecoveryValidator.validate(changed, forged).errors)
                val receipt = RecoveryValidator.accept(changed, forged, Instant.EPOCH)
                assertFalse(RecoveryValidator.canReuse(RecoveryAdopted(changed, forged, receipt), hash))
            }
        }
    }

    @Test
    fun unassignedTextCannotBecomeABlankHeaderClockOrNote() {
        val (doc, result) = RecoveryFixtures.read("week-plain")
        val lesson = doc.cells.single { !it.confirmedEmpty }
        val discarded = lesson.copy(sourceIds = emptyList(), lessonBindings = emptyList(), confirmedEmpty = true)
        val erased = doc.copy(cells = doc.cells.map { if (it == lesson) discarded else it })
        val answer = result.copy(cells = result.cells.map {
            if (it.cellId == lesson.id) it.copy(state = RecoveryValueState.empty, lessons = emptyList()) else it
        })
        assertTrue("sourceInventory" in RecoveryValidator.validate(erased, answer).errors)
        val blank = doc.cells.first { it.confirmedEmpty }
        val orphan = RecoverySource("extra", "unassigned", 1, "架空文字", RecoveryBox(1750.0, 225.0, 10.0, 10.0))
        fun check(error: String, changed: RecoveryDocument) {
            val errors = RecoveryValidator.validate(changed, result).errors
            assertTrue(error in errors, "$error missing in $errors")
        }
        check("unassignedCellText", doc.copy(sources = doc.sources + orphan.copy(box = blank.box)))
        val added = doc.copy(sources = doc.sources + orphan)
        check("unclassifiedSource", added)
        check("yearEvidenceText", added.copy(yearEvidence = doc.yearEvidence + orphan.id))
        val name = doc.classes.first()
        check("classEvidence", added.copy(classEvidence = doc.classEvidence + (name to (doc.classEvidence.getValue(name) + orphan.id))))
        check("periodHeaderCoverage", doc.copy(sources = doc.sources + orphan.copy(text = "1"),
            periodEvidence = doc.periodEvidence + ("1" to (doc.periodEvidence.getValue("1") + orphan.id))))
        val (table, special) = RecoveryFixtures.read("return-merged")
        val unbound = table.copy(sources = table.sources + orphan)
        val key = "2026-04-02:3-4"
        val unused = unbound.copy(spanTimes = table.spanTimes + (key to orphan.text),
            clockEvidence = table.clockEvidence + (key to listOf(orphan.id)))
        assertTrue("clockScope" in RecoveryValidator.validate(unused, special).errors)
        val note = unbound.copy(normalTimeNoteEvidence = table.normalTimeNoteEvidence + orphan.id)
        assertTrue("normalTimeNote" in RecoveryValidator.validate(note, special).errors)
    }

    @Test
    fun literalClockTextStillNeedsTheRightDayOrderAndScope() {
        val (table, result) = RecoveryFixtures.read("return-merged")
        val first = "2026-04-01:1"
        val next = "2026-04-02:1"
        val borrowed = table.copy(times = table.times + (first to table.times.getValue(next)),
            clockEvidence = table.clockEvidence + (first to table.clockEvidence.getValue(next)))
        assertTrue("clockEvidence" in RecoveryValidator.validate(borrowed, result).errors)
        val altered = table.copy(sources = table.sources.map {
            if (it.id in table.normalTimeNoteEvidence) it.copy(text = "無関係な注記") else it
        })
        assertTrue("normalTimeNote" in RecoveryValidator.validate(altered, result).errors)
        val classes = table.classes.map { if (it == "1_1") "1_CN" else it }
        assertEquals(17, classes.distinct().size)
        assertTrue("specialScope" in RecoveryValidator.validate(table.copy(classes = classes), result).errors)
        val (exam, exams) = RecoveryFixtures.read("exam-merged")
        val key = "2026-04-01:1-2"
        val reversed = "18:00〜08:00"
        val changed = exam.copy(spanTimes = exam.spanTimes + (key to reversed), sources = exam.sources.map {
            if (it.id in exam.clockEvidence.getValue(key)) it.copy(text = reversed) else it
        })
        assertTrue("spanTimeEvidence" in RecoveryValidator.validate(changed, exams).errors)
    }
}
