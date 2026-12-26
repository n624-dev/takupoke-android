package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.pdf.PDFDiagnosticSnapshot.Rect
import jp.n624.takupoke.core.pdf.PDFDiagnosticSnapshot.Step
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.recovery.RecoveryFixtures
import jp.n624.takupoke.core.recovery.RecoveryPolicy
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

class PDFDiagnosticContractTest {
    private fun decode(json: String) = Json.decodeFromString(PDFParseError.serializer(), json)
    private fun report(error: PDFParseError, title: String) {
        val text = assertNotNull(error.diagnosticReport)
        assertEquals("TAKUPOKE-PDF-$title-1", text.substringBefore('\n'))
        assertEquals(error, decode(text.substringAfter('\n')))
        for (privateText in listOf("架空", "秘", ".pdf", "9000")) assertFalse(privateText in text)
    }

    private fun failure(extra: List<PDFGlyph>): PDFParseError {
        val base = RecoveryFixtures.pages("week-plain").single()
        return assertFailsWith {
            PDFSchoolParser.parse(listOf(base.copy(glyphs = base.glyphs + extra)), MaterialKind.timetable, "秘", "架空.pdf")
        }
    }

    @Test
    fun pairedSubjectsAndTeachersNeedPairedRoomsButOneSubjectMayHaveTwoTeachersAndRooms() {
        val single = listOf("架空科目A", "架空教員A", "架空室A")
        val paired = listOf("架空科目A・架空科目B", "架空教員A・架空教員B", "架空室A・架空室B")
        for (role in single.indices) {
            val lines = paired.toMutableList().apply { set(role, single[role]) }
            val glyphs = lines.flatMapIndexed { index, line ->
                line.mapIndexed { i, c -> PDFGlyph(c.toString(), 102.0 + i * 3, 132.0 + index * 12, 3.0, 5.0, 800 + index, 9000 + index * 20 + i) }
            }
            if (role != 2) {
                // The usual reader keeps the printed fields; only the recovery refuses every mismatch.
                val base = RecoveryFixtures.pages("week-plain").single()
                val pages = listOf(base.copy(glyphs = base.glyphs + glyphs))
                val lesson = PDFSchoolParser.parse(pages, MaterialKind.timetable, "x", "架空.pdf").lessons.single { it.className == "1_2" }
                assertEquals(TimetableLessonNames(lines[0], lines[1], lines[2]), lesson.names)
                assertEquals(1 to 1, lesson.weekday to lesson.period)
                continue
            }
            val error = failure(glyphs)
            assertEquals(Code.ambiguous, error.code)
            assertEquals(Stage.parallelLessons, error.stage)
            assertEquals(PDFParseError.Cell(2, 1, 1, 3), error.cell)
        }
    }

    @Test
    fun halfwidthSeparatorsRequireMatchingTuplesEvenWithABlankFirstRoom() {
        val base = RecoveryFixtures.pages("week-plain").single()
        fun read(teacher: String, room: String = "・室"): PDFAnalysis {
            val fields = listOf("甲･乙", teacher, room)
            val added = fields.mapIndexed { i, value -> PDFGlyph(value, 104.0, 132.0 + 12 * i, 14.0, 5.0, 800 + i, 9000 + i) }
            return PDFSchoolParser.parse(listOf(base.copy(glyphs = base.glyphs + added)), MaterialKind.timetable, "x", "架空.pdf")
        }
        val result = read("師･長")
        assertEquals(120, result.strictTimetableSlots?.distinct()?.size)
        val pair = "甲･乙\n師･長\n・室"
        assertEquals(listOf(
            PDFLesson("1_1", 2, 1, TimetableLessonNames("架空科目甲", "架空教員乙", "架空室丙"), "架空科目甲\n架空教員乙\n架空室丙", 1),
            PDFLesson("1_2", 1, 1, TimetableLessonNames("甲", "師"), pair, 1),
            PDFLesson("1_2", 1, 1, TimetableLessonNames("乙", "長", "室"), pair, 1),
        ), result.lessons)
        val error = assertFailsWith<PDFParseError> { read("師･長", "室") }
        assertEquals(PDFParseError(Code.ambiguous, 1, Stage.parallelLessons, PDFParseError.Cell(2, 1, 1, 3), branch = Branch.b373), error)
    }

    @Test
    fun cellFailureLocatesAllFourLinesWithoutLeakingTheirText() {
        val error = failure(List(4) { PDFGlyph("秘", 104.0, 84.0 + it * 10, 4.0, 5.0, 800 + it, 9000 + it) })
        assertEquals(PDFParseError(Code.ambiguous, 1, Stage.lessonLines, PDFParseError.Cell(1, 1, 1, 4), branch = Branch.b374), error)
        assertFalse("秘" in error.message)
        assertNull(error.diagnosticReport)
    }

    @Test
    fun localPositionsReproduceTheSameOverlapWithoutNamesOrAbsoluteOffsets() {
        val error = failure(listOf(PDFGlyph("秘", 108.0, 90.0, 8.0, 6.0, 800, 9000), PDFGlyph("甲", 111.0, 90.0, 2.0, 6.0, 801, 9010)))
        assertEquals(1, error.page)
        assertEquals(PDFParseError.Cell(1, 1, 1), error.cell)
        assertEquals(Stage.fragmentOverlap, error.stage)
        assertEquals(Branch.b354, error.branch)
        report(error, "GEOMETRY")
        val local = assertNotNull(error.geometry)
        assertEquals(2, local.totalGlyphs)
        assertEquals(listOf(0, 1), local.glyphs.map { it.order })
        val replay = local.glyphs.map { PDFGlyph("A", it.x, it.y, it.width, it.height, it.line, it.order) }
        val grid = PDF239Grid(RecoveryFixtures.pages("week-plain").single().copy(glyphs = replay)) {}
        val repeated = assertFailsWith<PDFParseError> { grid.timetableText(PDFBox(0.0, 0.0, local.width, local.height)) }
        assertEquals(error.stage, repeated.stage)
        assertEquals(error.branch, repeated.branch)
    }

    @Test
    fun geometryTruncationPreservesTheTotalAndLocalCoordinates() {
        val input = List(300) { PDFGlyph("秘", 10.0 + it, 22.0, 1.0, 4.0, 800, 9000 + it) }
        val local = PDFCellGeometryDiagnostic.of(input, PDFBox(10.0, 20.0, 310.0, 30.0))
        assertEquals(300, local.totalGlyphs)
        assertEquals(List(256) { PDFCellGeometryDiagnostic.Glyph(0, it, it.toDouble(), 2.0, 1.0, 4.0) }, local.glyphs)
        report(PDFParseError(Code.ambiguous, geometry = local), "GEOMETRY")
    }

    @Test
    fun boundedTraceRetainsStartupAndTheLastFailureForEveryStage() {
        for (stage in Stage.entries) {
            val recorder = PDFDiagnosticRecorder(limit = 8)
            repeat(20) {
                recorder.record(Step.pageText, index = it, values = listOf(Double.NaN, Double.NEGATIVE_INFINITY, 1.0),
                    bounds = PDFBox(0.0, 3.0, Double.POSITIVE_INFINITY, 4.0))
            }
            val error = recorder.attaching(PDFParseError(Code.unsupported, 2, stage))
            val trace = assertNotNull(error.trace)
            assertEquals(21, trace.totalEntries)
            assertEquals(13, trace.omittedEntries)
            assertEquals(listOf(0, 1, 2, 3, 17, 18, 19, 20), trace.entries.map { it.sequence })
            for (entry in trace.entries.dropLast(1)) {
                assertEquals(listOf(null, null, 1.0), entry.values)
                assertEquals(Rect(Rect.State.nonFinite, 0.0, 3.0, null, 1.0), entry.bounds)
            }
            assertEquals(PDFDiagnosticSnapshot.Entry(20, Step.failure, 2, values = emptyList(), code = error.code, stage = stage), trace.entries.last())
            report(error, "TRACE")
        }
        assertEquals(Rect.State.empty, Rect.of(PDFBox(1.0, 2.0, 1.0, 4.0)).state)
    }

    @Test
    fun fixedBranchesRoundTripAndLegacyFailuresNeedNoBranch() {
        assertEquals(PDFParseError(Code.unsupported, 2), decode("""{"code":"unsupported","page":2}"""))
        for (branch in Branch.entries) {
            val error = PDFParseError(Code.unsupported, 2, Stage.gridRow, branch = branch)
            val raw = Json.encodeToString(PDFParseError.serializer(), error)
            assertTrue(branch.rawValue in raw)
            assertEquals(error, decode(raw))
            assertTrue("P07 / ${branch.rawValue}" in error.message)
            assertFalse("gridRow" in error.message)
        }
        assertFailsWith<SerializationException> { decode("""{"code":"unsupported","branch":"R423"}""") }
    }

    @Test
    fun onlyCurrentSuccessOrCurrentTerminalFailureSuppressesReanalysis() {
        val current = PDFAnalysis.currentVersion(MaterialKind.timetable)
        fun needs(version: Int?, digest: String, code: Code?) = PDFParseAttempt.needsAnalysis(
            "new", current, digest.takeIf { code == null }, version, digest, code?.let { PDFParseError(it) }, version,
        )
        for (code in Code.entries + listOf(null)) {
            for (version in listOf(null, current - 1, current)) {
                assertTrue(needs(version, "old", code))
                assertEquals(version != current || code == Code.cancelled || code == Code.storage, needs(version, "new", code))
            }
        }
    }

    @Test
    fun onlyLegacyLayoutAndGridFailuresCanOfferRevalidation() {
        for (branch in listOf(Branch.b420, Branch.b408, null, Branch.b421, Branch.b422, Branch.b093)) {
            assertEquals(branch == Branch.b420 || branch == Branch.b408,
                RecoveryPolicy.eligible(PDFParseError(Code.unreadable, branch = branch)))
        }
        for (code in listOf(Code.limit, Code.cancelled, Code.storage)) {
            assertFalse(RecoveryPolicy.eligible(PDFParseError(code, branch = Branch.b420)))
        }
        for ((current, previous) in listOf(PDFAnalysis.parserVersion to 31, SpecialScheduleAnalysis.parserVersion to 28)) {
            assertTrue(PDFParseAttempt.needsAnalysis("same", current, null, null, "same", PDFParseError(Code.unsupported), previous))
        }
    }
}
