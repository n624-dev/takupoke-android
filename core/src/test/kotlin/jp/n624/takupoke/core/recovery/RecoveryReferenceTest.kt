package jp.n624.takupoke.core.recovery

import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFRule
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/** Fictional pages the normal parser refuses, compared with the results iOS exported for them. */
class RecoveryReferenceTest {
    @TestFactory
    fun readsOrRefusesAPageLikeIOS(): List<DynamicTest> = RecoveryFixtures.cases.map { (id, item) ->
        DynamicTest.dynamicTest(id) { compare(item) }
    }

    private fun compare(item: JsonObject) {
        val expected = item.getValue("expected").jsonObject
        val refusal = expected["error"]?.jsonPrimitive?.content
        val read = try {
            RecoveryFixtures.read(item)
        } catch (error: RecoveryException) {
            assertEquals(refusal ?: "accepted", if (error.failure == RecoveryFailure.RolesUnresolved) "unresolved" else error.failure.toString())
            return
        } catch (error: PDFParseError) {
            assertEquals(refusal ?: "accepted", "${error.code.name} ${error.stage?.diagnosticCode ?: "none"}")
            return
        }
        assertEquals(refusal ?: "accepted", "accepted")
        val (document, result) = read
        assertEquals(expected.getValue("cells").jsonPrimitive.int, document.cells.size)
        assertEquals(expected.getValue("sources").jsonPrimitive.int, document.sources.size)
        assertEquals(expected.getValue("hash").jsonPrimitive.content, sha256(canonicalText(document, result)))
        val periods = listOf(LocalDate.of(2026, 4, 6), LocalDate.of(2026, 10, 5)).map(::SchoolDataPeriod)
        assertEquals(
            expected.getValue("periods").jsonArray.map { it.jsonPrimitive.boolean },
            periods.map { RecoveryConversion.matchesPeriod(document, it) },
        )
        if (expected["lessons"] == null) return
        fun lines(name: String) = expected.getValue(name).jsonArray.map { it.jsonPrimitive.content }
        val period = periods.first { RecoveryConversion.matchesPeriod(document, it) }
        val preview = RecoveryFixtures.preview(document, result, period)
        if (document.kind == RecoveryDocumentKind.timetable) {
            val analysis = RecoveryConversion.timetable(preview)
            assertEquals(expected.getValue("term").jsonPrimitive.content, analysis.term)
            assertEquals(lines("lessons"), analysis.lessons.map {
                "${it.className} ${it.sourceClassName ?: "-"} ${it.weekday} ${it.period} ${it.page} [${it.sourceText.replace('\n', '|')}]"
            })
            return
        }
        val special = RecoveryConversion.special(preview)
        assertEquals(expected.getValue("dedicated").jsonPrimitive.content, special.dedicatedTimeDate ?: "-")
        assertEquals(lines("times"), special.periodTimes.toSortedMap().map { "${it.key}=${it.value}" })
        assertEquals(lines("spans"), special.consecutiveTimes.orEmpty().toSortedMap().map { "${it.key}=${it.value}" })
        assertEquals(lines("scopes"), special.scopes.orEmpty().map {
            "${it.page} ${it.classes.joinToString(",")} ${it.dates.joinToString(",")}"
        })
        assertEquals(lines("lessons"), special.lessons.map {
            "${it.date} ${it.className} ${it.sourceClassName ?: "-"} ${it.period} ${it.spanStart}-${it.spanEnd} " +
                "${it.timeRange ?: "-"} ${it.page} [${it.lines.joinToString("|")}]"
        })
    }

    @TestFactory
    fun rejectsEveryDamagedFactForTheSameReasons(): List<DynamicTest> =
        RecoveryFixtures.cases.filterValues { "damaged" in it.getValue("expected").jsonObject }.map { (id, item) ->
            DynamicTest.dynamicTest(id) {
                val (document, result) = RecoveryFixtures.read(item)
                val expected = item.getValue("expected").jsonObject.getValue("damaged").jsonObject
                assertEquals(expected.keys.sorted(), RecoveryDamage.changes.keys.sorted())
                val differences = RecoveryDamage.changes.mapNotNull { (name, change) ->
                    // The stored form is what is checked again later, so a decoded copy is changed.
                    val damage = RecoveryDamage(copy(RecoveryDocument.serializer(), document), copy(RecoveryResult.serializer(), result))
                    damage.change()
                    val errors = RecoveryValidator.validate(damage.document, damage.result).errors.sorted()
                    val original = expected.getValue(name).jsonArray.map { it.jsonPrimitive.content }.sorted()
                    if (errors == original) null else "$name: iOS $original, Android $errors"
                }
                assertEquals("", differences.joinToString("\n"))
            }
        }

    @Test
    fun hasEveryReferenceCase() = assertEquals(143, RecoveryFixtures.cases.size)

    private fun <T> copy(serializer: KSerializer<T>, value: T): T =
        Json.decodeFromString(serializer, Json.encodeToString(serializer, value))

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }
}

internal object RecoveryFixtures {
    val digest = "a".repeat(64)
    val cases: Map<String, JsonObject> by lazy {
        val text = checkNotNull(javaClass.getResource("/recovery/reference.json")).readText()
        Json.parseToJsonElement(text).jsonArray.associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject }
    }

    fun read(id: String) = read(cases.getValue(id))

    fun read(item: JsonObject): Pair<RecoveryDocument, RecoveryResult> {
        val kind = RecoveryDocumentKind.entries.first { it.name == item.getValue("kind").jsonPrimitive.content }
        return RecoveryEngine.recover(pages(item), kind, digest)
    }

    fun pages(id: String) = pages(cases.getValue(id))

    private fun pages(item: JsonObject) = (item.getValue("pages") as JsonArray).map { page(it.jsonObject) }

    fun preview(document: RecoveryDocument, result: RecoveryResult, period: SchoolDataPeriod) = RecoveryPreview(
        document, result, RecoverySelectedSource(document.kind, java.io.File("none"), digest, "架空.pdf", "saved", period),
    )

    /** W writes one glyph per character, L draws one rule. */
    private fun page(page: JsonObject): PDFPageLayout {
        val ordered = page.getValue("ordered").jsonPrimitive.boolean
        val height = page.getValue("glyphHeight").jsonPrimitive.double
        val glyphs = mutableListOf<PDFGlyph>()
        val rules = mutableListOf<PDFRule>()
        var line = 0
        for (fields in page.getValue("draw").jsonPrimitive.content.split("\n").map { it.split("\t") }) {
            if (fields[0] == "L") {
                rules += PDFRule(fields[1].toDouble(), fields[2].toDouble(), fields[3].toDouble(), fields[4].toDouble())
                continue
            }
            val step = fields[4].toDouble()
            RecoveryText.characters(fields[1]).forEachIndexed { index, letter ->
                glyphs += PDFGlyph(
                    letter, fields[2].toDouble() + index * step, fields[3].toDouble(), step, height,
                    if (ordered) line else null, if (ordered) glyphs.size else null,
                )
            }
            line++
        }
        return PDFPageLayout(page.getValue("width").jsonPrimitive.double, page.getValue("height").jsonPrimitive.double, glyphs, rules)
    }
}

// The exporter's canonical text, rebuilt from this app's result.
private fun number(value: Double): String {
    val scaled = value * 1000
    val rounded = floor(abs(scaled) + 0.5).toLong()
    return (if (scaled < 0) -rounded else rounded).toString()
}

private fun box(b: RecoveryBox) = listOf(b.x, b.y, b.width, b.height).joinToString(",", transform = ::number)
private fun region(r: RecoveryHeaderRegion?) = if (r == null) "-" else "${r.page}/${box(r.box)}/${r.axis.name}"
private fun ids(ids: List<String>) = ids.joinToString(",")
private fun clock(b: RecoveryClockBinding) = "${b.page}/${box(b.box)}/${b.day}/${b.spanStart}-${b.spanEnd}/${ids(b.periodHeaderIds)}/" +
    "${if (b.derivedSpan) "-" else region(b.periodRegion)}/${b.commonScope}/${b.derivedSpan}"

private fun <T> numeric(map: Map<String, T>) = map.entries.sortedBy { it.key.toInt() }
private fun <T> sorted(map: Map<String, T>) = map.entries.sortedBy { it.key }

private fun canonicalText(d: RecoveryDocument, r: RecoveryResult): String = buildList {
    add("D ${d.kind.name} ${d.schoolYear} ${d.term ?: "-"} ${ids(d.classes)} ${ids(d.days)} ${d.requiredSlots.size}")
    d.sources.forEach { add("S ${it.id} ${it.cellId} ${it.page} [${it.text}] ${box(it.box)} ${it.sourceLine ?: -1} ${it.sourceOrder ?: -1}") }
    for (c in d.cells) {
        val slots = c.slots.joinToString(",") { "${it.className}/${it.day}/${it.period}" }
        add("C ${c.id} ${c.page} ${box(c.box)} $slots ${ids(c.sourceIds)} ${ids(c.blankFields)} ${c.confirmedEmpty} " +
            "${c.parallelCount} ${c.bindingMode.name}")
        add("H ${ids(c.classHeaderIds)} ${ids(c.dayHeaderIds)} ${ids(c.periodHeaderIds)} ${region(c.classRegion)} ${region(c.dayRegion)} " +
            numeric(c.periodRegions).joinToString(";") { "${it.key}=${region(it.value)}" })
        c.lessonBindings.forEach { add("B ${ids(it.subject)} ${ids(it.teacher)} ${ids(it.room)}") }
        c.roleScopes.forEach {
            add("L ${it.lessonIndex} ${it.role.name} ${it.page} ${box(it.box)} ${ids(it.labelSourceIds)} ${region(it.labelRegion)} " +
                "${it.emptyVerified}")
        }
        sorted(c.parallelSeparators).forEach { add("P ${it.key}=${it.value}") }
        c.orderedRowProof?.let { proof ->
            val rows = proof.rows.joinToString("|") { row ->
                row.joinToString(";") { "${it.text}@${box(it.box)}/${it.sourceLine ?: -1}/${it.sourceOrder ?: -1}" }
            }
            add("O ${proof.version} ${ids(proof.sourceIds)} $rows")
        }
    }
    add("Y ${ids(d.yearEvidence)} ${ids(d.termEvidence)} ${ids(d.timeEvidence)} ${ids(d.normalTimeNoteEvidence)} " +
        "${ids(d.commonClockEvidence)} ${d.explicitSpanTimeKeys?.let(::ids) ?: "-"}")
    sorted(d.dayEvidence).forEach { add("day ${it.key}=${ids(it.value)}") }
    sorted(d.classEvidence).forEach { add("class ${it.key}=${ids(it.value)}") }
    numeric(d.periodEvidence).forEach { add("period ${it.key}=${ids(it.value)}") }
    sorted(d.clockEvidence).forEach { add("clock ${it.key}=${ids(it.value)}") }
    (sorted(d.times) + sorted(d.spanTimes)).forEach { add("T ${it.key}=${it.value}") }
    sorted(d.clockBindings).forEach { add("K ${it.key}=${clock(it.value)}") }
    sorted(d.clockReplicas).forEach { add("M ${it.key}=${it.value.joinToString(";", transform = ::clock)}") }
    numeric(d.commonClockRegions).forEach { add("G ${it.key}=${region(it.value)}") }
    d.annotations.forEach { add("A ${it.page} ${box(it.box)} ${ids(it.sourceIds)} ${box(it.tableBox)}") }
    for (c in r.cells) {
        add("R ${c.cellId} ${c.state.name}")
        c.lessons.forEach { lesson ->
            val fields = RecoveryRole.entries.map(lesson::field).joinToString(" ") { "${it.state.name}[${it.value}]${ids(it.evidence)}" }
            add("$fields ${ids(lesson.dateEvidence)} ${ids(lesson.periodEvidence)}")
        }
    }
}.joinToString("\n") + "\n"
