package jp.n624.takupoke.android.testing

import java.io.ByteArrayOutputStream
import java.util.Locale

/** One page drawn from primitives. Coordinates have a top-left origin, like the parser's page layout. */
class SyntheticPage(val width: Double, val height: Double) {
    internal class Text(val value: String, val x: Double, val y: Double, val step: Double, val height: Double)
    internal class Rule(val x1: Double, val y1: Double, val x2: Double, val y2: Double)

    internal val texts = mutableListOf<Text>()
    internal val rules = mutableListOf<Rule>()
    internal val dottedRules = mutableListOf<Rule>()

    /** Every character advances by [step]; [y] is the top of the characters. */
    fun write(value: String, x: Double, y: Double, step: Double = 4.0, height: Double = 6.0) {
        texts += Text(value, x, y, step, height)
    }

    fun rule(x1: Double, y1: Double, x2: Double, y2: Double) {
        rules += Rule(x1, y1, x2, y2)
    }

    /** A horizontal divider made of small filled squares, painted at once. */
    fun dotted(y: Double, x1: Double, x2: Double) {
        dottedRules += Rule(x1, y, x2, y)
    }

    fun horizontal(y: Double, x1: Double, x2: Double) = rule(x1, y, x2, y)
    fun vertical(x: Double, y1: Double, y2: Double) = rule(x, y1, x, y2)
}

/**
 * Writes a PDF with an embedded TrueType font, a ToUnicode map and explicit widths, like the files of
 * office programs. Each character is drawn as a box: the text is only in the map, so no font file and
 * no Japanese system font is needed.
 */
fun syntheticPdf(vararg pages: SyntheticPage): ByteArray {
    val characters = pages.flatMap { page -> page.texts.flatMap { it.value.toList() } }.distinct().sorted()
    val codes = characters.withIndex().associate { (index, character) -> character to "%04X".format(index + 1) }
    val font = boxFont(characters.size)
    val kids = pages.indices.joinToString(" ") { "${FIRST_PAGE + it * 2} 0 R" }
    val objects = mutableListOf(
        ascii("<< /Type /Catalog /Pages 2 0 R >>"),
        ascii("<< /Type /Pages /Kids [$kids] /Count ${pages.size} >>"),
        ascii(
            "<< /Type /Font /Subtype /Type0 /BaseFont /$FONT_NAME /Encoding /Identity-H " +
                "/DescendantFonts [5 0 R] /ToUnicode 6 0 R >>",
        ),
        ascii(
            "<< /Type /FontDescriptor /FontName /$FONT_NAME /Flags 4 /FontBBox [0 -120 1000 880] /ItalicAngle 0 " +
                "/Ascent $ASCENT /Descent ${ASCENT - 1000} /CapHeight 700 /StemV 80 /FontFile2 7 0 R >>",
        ),
        ascii(
            "<< /Type /Font /Subtype /CIDFontType2 /BaseFont /$FONT_NAME /CIDSystemInfo " +
                "<< /Registry (Adobe) /Ordering (Identity) /Supplement 0 >> /FontDescriptor 4 0 R " +
                "/CIDToGIDMap /Identity /DW 1000 /W [1 ${characters.size} 1000] >>",
        ),
        stream(ascii(unicodeMap(codes))),
        stream(font, "/Length1 ${font.size}"),
    )
    pages.forEachIndexed { index, page ->
        objects += ascii(
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${number(page.width)} ${number(page.height)}] " +
                "/Resources << /Font << /F1 3 0 R >> >> /Contents ${FIRST_PAGE + 1 + index * 2} 0 R >>",
        )
        objects += stream(ascii(content(page, codes)))
    }
    return file(objects)
}

private const val FONT_NAME = "AAAAAA+SyntheticBoxes"
private const val FIRST_PAGE = 8
private const val ASCENT = 880

private fun ascii(text: String) = text.toByteArray(Charsets.US_ASCII)
private fun number(value: Double) = String.format(Locale.ROOT, "%.4f", value)

private fun stream(data: ByteArray, entries: String = "") =
    ascii("<< /Length ${data.size} $entries >>\nstream\n") + data + ascii("\nendstream")

private fun content(page: SyntheticPage, codes: Map<Char, String>) = buildString {
    append("0 G 0 g 0.6 w\n")
    for (rule in page.rules) {
        append("${number(rule.x1)} ${number(page.height - rule.y1)} m ")
        append("${number(rule.x2)} ${number(page.height - rule.y2)} l S\n")
    }
    for (rule in page.dottedRules) {
        val count = ((rule.x2 - rule.x1) / 1.2).toInt()
        for (dot in 0 until count) {
            append("${number(rule.x1 + dot * 1.2)} ${number(page.height - rule.y1 - 0.3)} 0.6 0.6 re\n")
        }
        append("f\n")
    }
    for (text in page.texts) {
        val baseline = page.height - text.y - text.height * ASCENT / 1000
        append("BT /F1 ${number(text.height)} Tf ${number(text.step / text.height)} 0 0 1 ${number(text.x)} ${number(baseline)} Tm ")
        append("<${text.value.map(codes::getValue).joinToString("")}> Tj ET\n")
    }
}

private fun unicodeMap(codes: Map<Char, String>) = buildString {
    append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
    append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n")
    append("/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n")
    append("1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n")
    for (part in codes.entries.chunked(100)) {
        append("${part.size} beginbfchar\n")
        part.forEach { (character, code) -> append("<$code> <${"%04X".format(character.code)}>\n") }
        append("endbfchar\n")
    }
    append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend")
}

private fun file(objects: List<ByteArray>): ByteArray {
    val output = ByteArrayOutputStream()
    output.write(ascii("%PDF-1.7\n"))
    val offsets = objects.mapIndexed { index, value ->
        output.size().also {
            output.write(ascii("${index + 1} 0 obj\n"))
            output.write(value)
            output.write(ascii("\nendobj\n"))
        }
    }
    val table = output.size()
    output.write(ascii("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n"))
    offsets.forEach { output.write(ascii("%010d 00000 n \n".format(Locale.ROOT, it))) }
    output.write(ascii("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$table\n%%EOF\n"))
    return output.toByteArray()
}

private class FontBytes {
    private val output = ByteArrayOutputStream()
    val size: Int get() = output.size()

    fun short(vararg values: Int) = apply {
        for (value in values) {
            output.write(value ushr 8)
            output.write(value)
        }
    }
    fun int(vararg values: Int) = apply { values.forEach { short(it ushr 16, it) } }
    fun bytes(value: ByteArray) = apply { output.write(value) }
    fun padded(): ByteArray = output.toByteArray().let { it.copyOf((it.size + 3) / 4 * 4) }
}

/** The smallest TrueType font for embedding: [count] equal boxes after the empty glyph 0. */
private fun boxFont(count: Int): ByteArray {
    val glyphs = count + 1
    val box = FontBytes().short(1, 100, 0, 900, 800, 3, 0).bytes(ByteArray(4) { 1 })
        .short(100, 0, 800, 0).short(0, 800, 0, -800).padded()
    val glyph = FontBytes()
    val locations = FontBytes().int(0, 0)
    repeat(count) {
        glyph.bytes(box)
        locations.int(glyph.size)
    }
    val metrics = FontBytes()
    repeat(glyphs) { metrics.short(1000, 100) }
    val tables = sortedMapOf(
        "glyf" to glyph.padded(),
        "head" to FontBytes().int(0x10000, 0x10000, 0, 0x5F0F3CF5).short(0, 1000).int(0, 0, 0, 0)
            .short(100, 0, 900, 800, 0, 8, 2, 1, 0).padded(),
        "hhea" to FontBytes().int(0x10000).short(ASCENT, ASCENT - 1000, 0, 1000, 100, 100, 900, 1, 0, 0, 0, 0, 0, 0, 0, glyphs).padded(),
        "hmtx" to metrics.padded(),
        "loca" to locations.padded(),
        "maxp" to FontBytes().int(0x10000).short(glyphs, 4, 1, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0).padded(),
    )
    val header = FontBytes().int(0x10000).short(tables.size, 64, 2, 32)
    var offset = 12 + tables.size * 16
    for ((name, data) in tables) {
        header.bytes(ascii(name)).int(0, offset, data.size)
        offset += data.size
    }
    tables.values.forEach(header::bytes)
    return header.padded()
}
