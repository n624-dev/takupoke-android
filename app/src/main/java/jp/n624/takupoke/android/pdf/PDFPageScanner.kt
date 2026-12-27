package jp.n624.takupoke.android.pdf

import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.cos.COSString
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import jp.n624.takupoke.core.pdf.PDF239DisplayTransform
import jp.n624.takupoke.core.pdf.PDF239PathReader
import jp.n624.takupoke.core.pdf.PDF239TextGeometry
import jp.n624.takupoke.core.pdf.PDFBox
import jp.n624.takupoke.core.pdf.PDFDrawnFont
import jp.n624.takupoke.core.pdf.PDFGlyph
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFPaintVisibility
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import jp.n624.takupoke.core.pdf.PDFPoint
import jp.n624.takupoke.core.pdf.intersection
import jp.n624.takupoke.core.pdf.isPDFBlank
import jp.n624.takupoke.core.pdf.rectangleBounds
import jp.n624.takupoke.core.pdf.strokeScale
import jp.n624.takupoke.core.pdf.unsupportedText

/**
 * Reads the text and rules of one page from its drawing instructions.
 *
 * A timetable uses the strict subset: explicit character maps and widths, no clipping, no marked
 * content. A special schedule may use both, so its text is checked against the visible area.
 * With [forRecovery] drawn spaces are kept and the paint visibility is proven as well.
 */
internal class PDFPageScanner(
    private val document: PDDocument,
    private val page: PDPage,
    private val transform: PDF239DisplayTransform,
    private val timetable: Boolean,
    private val forRecovery: Boolean,
    private val check: () -> Unit,
) {
    private data class PageState(
        val visible: PDFBox?, val fillAlpha: Double = 1.0, val strokeAlpha: Double = 1.0, val lineWidth: Double = 1.0,
        val rectangularClip: Boolean = true, val dashed: Boolean = false,
    )

    private val text = PDF239TextGeometry(keepSpaces = forRecovery, lenient = !timetable, check = check)
    private val paths = PDF239PathReader(transform, dottedRules = !timetable, check = check)
    private val visibility = if (forRecovery) PDFPaintVisibility(check) else null
    private val fonts = mutableMapOf<String, PDFDrawnFont>()
    private val widths = FontWidthBudget()
    private val pageArea = page.cropBox.let {
        transform.box(PDFBox(it.lowerLeftX.toDouble(), it.lowerLeftY.toDouble(), it.upperRightX.toDouble(), it.upperRightY.toDouble()))
    }
    private var state = PageState(pageArea)
    private val stack = ArrayDeque<PageState>()
    private var clipping = false
    private var curved = false
    private var markedContent = 0

    fun read(): PDFPageLayout {
        if (forRecovery) rejectAnnotations()
        val parser = PDFStreamParser(page)
        val operands = mutableListOf<COSBase>()
        while (true) {
            val token = parser.parseNextToken() ?: break
            if (token is Operator) {
                handle(token.name, operands)
                operands.clear()
            } else if (token is COSBase) {
                operands += token
                if (operands.size > 100_000) throw PDFParseError(Code.limit, branch = Branch.b323)
            }
        }
        val glyphs = text.finish().map(transform::glyph)
        visibility?.validate()
        if (glyphs.isEmpty() || paths.lines.isEmpty()) throw PDFParseError(Code.unreadable, branch = Branch.b408)
        val layout = PDFPageLayout(
            transform.width, transform.height, glyphs, paths.finish(), paths.arrows, visibility?.inkAreas().orEmpty(),
        )
        if (forRecovery) layout.requireVisibleBounds(check)
        return layout
    }

    private fun handle(name: String, operands: List<COSBase>) {
        if (timetable && name in concealing) throw unsupportedText(Branch.b282)
        if (name == "Do" || forRecovery && name in embedded) {
            throw PDFParseError(Code.unsupported, stage = Stage.vectorObjects, branch = Branch.b343)
        }
        val textCount = PDF239TextGeometry.operands(name)
        if (textCount != null) text.operation(name, textNumbers(operands, textCount))
        PDF239PathReader.operands(name)?.let { count ->
            val numbers = numbers(operands, count) ?: throw PDFParseError(Code.unreadable, branch = Branch.b352)
            path(name, numbers)
        }
        val colours = visibility?.operands(name)
        if (visibility != null && textCount == null && (colours != null || name == "cs" || name == "CS" || name == "d")) {
            text.countOperation()
        }
        if (visibility != null && colours != null) {
            val numbers = numbers(operands, colours)
                ?: throw PDFParseError(Code.unsupported, stage = Stage.paintVisibility, branch = Branch.b019)
            visibility.operation(name, numbers)
        }
        when (name) {
            "q" -> stack.addLast(state)
            "Q" -> state = stack.removeLast()
            "Tf" -> font(operands)
            "Tj" -> show(string(operands, Branch.b274))
            "TJ" -> showArray(operands)
            "'" -> {
                text.operation("T*")
                show(string(operands, Branch.b274))
            }
            "\"" -> {
                val (word, character) = textNumbers(operands.dropLast(1), 2)
                text.operation("Tw", listOf(word))
                text.operation("Tc", listOf(character))
                text.operation("T*")
                show(string(operands, Branch.b281))
            }
            "gs" -> graphicsState(resource("ExtGState", name(operands)))
            "d" -> if (forRecovery) dash(operands.getOrNull(0), operands.getOrNull(1))
            "w" -> lineWidth(textNumbers(operands, 1)[0])
            "W", "W*" -> clipping = true
            "BMC", "BDC" -> beginMarkedContent(name, operands)
            "EMC" -> markedContent = maxOf(0, markedContent - 1)
            "cs", "CS" -> visibility?.colourSpace(stroke = name == "CS", components(name(operands)))
        }
    }

    // Operands

    private fun numbers(operands: List<COSBase>, count: Int): List<Double>? {
        if (operands.size < count) return null
        val values = operands.takeLast(count).map { (it as? COSNumber)?.doubleValue() ?: return null }
        return values.takeIf { all -> all.all { it.isFinite() } }
    }

    private fun textNumbers(operands: List<COSBase>, count: Int) = numbers(operands, count) ?: throw unsupportedText(Branch.b272)
    private fun name(operands: List<COSBase>) = (operands.lastOrNull() as? COSName)?.name ?: throw unsupportedText(Branch.b273)
    private fun string(operands: List<COSBase>, branch: Branch) = operands.lastOrNull() as? COSString ?: throw unsupportedText(branch)

    private fun resource(category: String, name: String): COSDictionary {
        val entry = (page.resources?.cosObject?.value(category) as? COSDictionary)?.value(name) ?: throw unsupportedText(Branch.b285)
        return entry as? COSDictionary ?: throw unsupportedText(Branch.b286)
    }

    // Text

    private fun font(operands: List<COSBase>) {
        val size = textNumbers(operands, 1)[0]
        val key = name(operands.dropLast(1))
        val font = fonts.getOrPut(key) {
            if (fonts.size >= 128) throw PDFParseError(Code.limit, branch = Branch.b304)
            val dictionary = resource("Font", key)
            if (timetable) StrictFontReader(dictionary, widths, check).read() else LibraryFont.read(dictionary)
        }
        text.font(font, size)
    }

    private fun showArray(operands: List<COSBase>) {
        val array = operands.lastOrNull() as? COSArray
        if (array == null || array.size() > 100_000) throw unsupportedText(Branch.b276)
        for (index in 0 until array.size()) {
            when (val item = array.getObject(index)) {
                is COSString -> show(item)
                is COSNumber -> text.adjust(item.doubleValue())
                else -> throw unsupportedText(Branch.b277)
            }
        }
    }

    private fun show(string: COSString) {
        val bytes = string.bytes
        if (bytes.size > 200_000) throw PDFParseError(Code.limit, branch = Branch.b284)
        if (bytes.isEmpty()) {
            check()
            return
        }
        val first = text.glyphs.size
        text.show(bytes)
        for (index in first until text.glyphs.size) requireVisible(transform.glyph(text.glyphs[index]))
    }

    /** Text that the page does not show must never enter a schedule. */
    private fun requireVisible(glyph: PDFGlyph) {
        if (glyph.text.isPDFBlank()) return
        val mode = text.state.rendering
        // Later modes paint nothing or clip to the outlines of the letters.
        if (mode > 2) throw unsupportedText(Branch.b312)
        if (forRecovery && mode != 0 && state.dashed) throw unsupportedDash(Branch.b208)
        val opaque = mode != 1 && state.fillAlpha > 0 || mode != 0 && state.strokeAlpha > 0
        if (!opaque) throw unsupportedText(Branch.b279)
        val box = PDFBox(glyph.x, glyph.y, glyph.x + glyph.width, glyph.y + glyph.height)
        val seen = state.visible?.let(box::intersection)
        // A character may reach over an edge. The recovery needs at least its centre.
        val shown = seen != null && (!forRecovery || glyph.cx in seen.left..seen.right && glyph.cy in seen.top..seen.bottom)
        if (!shown) throw PDFParseError(Code.unsupported, stage = Stage.clippingBounds, branch = Branch.b010)
        visibility?.glyph(glyph)
    }

    // Paths and clipping

    private fun path(name: String, numbers: List<Double>) {
        if (name == "c" || name == "v" || name == "y") curved = true
        if (name !in ending) {
            paths.operation(name, numbers)
            return
        }
        val shapes = shapes(closed = name in closing)
        val visible = state.visible
        if (visibility != null && name != "n") {
            if (visible == null) throw PDFParseError(Code.unsupported, stage = Stage.clippingBounds, branch = Branch.b010)
            if (state.dashed && name !in fillOnly && shapes.isNotEmpty()) throw unsupportedDash(Branch.b121)
            visibility.paths(shapes, name !in strokeOnly, name !in fillOnly, text.state.ctm.strokeScale, curved, visible)
        }
        val priorRules = paths.lines.size
        if (visible == null) paths.operation("n")
        else paths.operation(name, numbers, visible, state.lineWidth * text.state.ctm.strokeScale / 2, state.rectangularClip)
        if (!state.rectangularClip && paths.lines.size != priorRules) {
            throw PDFParseError(Code.unsupported, stage = Stage.clippingBounds, branch = Branch.b020)
        }
        // A clipping path takes effect after the painting operator that ends it.
        if (clipping) clip(shapes)
        clipping = false
        curved = false
    }

    private fun shapes(closed: Boolean) = paths.currentPath.mapIndexed { index, points ->
        val last = index == paths.currentPath.lastIndex
        if (closed && last && points.firstOrNull() != points.lastOrNull()) points + points.first() else points.toList()
    }

    private fun clip(shapes: List<List<PDFPoint>>) {
        val rectangle = shapes.singleOrNull()?.let(::rectangleBounds)
        if (rectangle != null && !curved) {
            state = state.copy(visible = state.visible?.intersection(rectangle))
            return
        }
        if (forRecovery) throw PDFParseError(Code.unsupported, stage = Stage.clippingBounds, branch = Branch.b020)
        // A bounding box can exclude a glyph, but cannot establish the visible length of a rule.
        state = state.copy(rectangularClip = false)
        val points = shapes.flatten()
        if (curved || points.isEmpty()) return
        val bounds = PDFBox(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
        state = state.copy(visible = state.visible?.intersection(bounds))
    }

    // Graphics state and content tags

    private fun lineWidth(width: Double) {
        if (width < 0) throw unsupportedText(Branch.b195)
        state = state.copy(lineWidth = width)
    }

    private fun unsupportedDash(branch: Branch) = PDFParseError(Code.unsupported, stage = Stage.paintVisibility, branch = branch)

    private fun dash(pattern: COSBase?, phase: COSBase?) {
        fun valid(value: COSBase?) = (value as? COSNumber)?.doubleValue()?.let { it.isFinite() && it >= 0 } == true
        if (pattern !is COSArray) throw unsupportedDash(Branch.b070)
        if (pattern.size() > 256 || !valid(phase)) throw unsupportedDash(Branch.b011)
        var positive = false
        for (index in 0 until pattern.size()) {
            val length = pattern.getObject(index) as? COSNumber ?: throw unsupportedDash(Branch.b012)
            if (!valid(length)) throw unsupportedDash(Branch.b012)
            if (length.doubleValue() > 0) positive = true
        }
        if (pattern.size() > 0 && !positive) throw unsupportedDash(Branch.b013)
        state = state.copy(dashed = positive)
    }

    private fun graphicsState(entry: COSDictionary) {
        val fill = entry.number("ca", state.fillAlpha)
        val stroke = entry.number("CA", state.strokeAlpha)
        val changesText = if (timetable) listOf("Font", "SMask", "TR", "TR2") else listOf("Font")
        if (changesText.any { entry.value(it) != null }) throw unsupportedText(Branch.b278)
        if (forRecovery) {
            entry.value("D")?.let {
                if (it !is COSArray || it.size() != 2) throw unsupportedDash(Branch.b065)
                dash(it.getObject(0), it.getObject(1))
            }
            val mask = entry.value("SMask")
            if (mask != null && (mask as? COSName)?.name != "None") throw unsupportedText(Branch.b278)
            if (!hasNormalBlendMode(entry)) throw unsupportedText(Branch.b279)
        }
        if (entry.value("LW") != null) {
            lineWidth(entry.number("LW"))
            visibility?.operation("w", listOf(state.lineWidth))
        }
        if ((timetable || forRecovery) && (fill != 1.0 || stroke != 1.0)) throw unsupportedText(Branch.b279)
        state = state.copy(fillAlpha = fill, strokeAlpha = stroke)
    }

    private fun hasNormalBlendMode(entry: COSDictionary): Boolean {
        val value = entry.value("BM") ?: return true
        val mode = if (value is COSArray) value.takeIf { it.size() == 1 }?.getObject(0) else value
        return (mode as? COSName)?.name in setOf("Normal", "Compatible")
    }

    private fun beginMarkedContent(name: String, operands: List<COSBase>) {
        markedContent += 1
        if (markedContent > 64) throw PDFParseError(Code.limit, branch = Branch.b021)
        val tag = operands.getOrNull(operands.size - if (name == "BDC") 2 else 1) as? COSName
        if (forRecovery && name == "BDC") {
            val properties = when (val value = operands.lastOrNull()) {
                is COSName -> (page.resources?.cosObject?.value("Properties") as? COSDictionary)?.value(value.name)
                else -> value
            }
            if (properties !is COSDictionary || properties.value("ActualText") != null) {
                throw PDFParseError(Code.unsupported, stage = Stage.contentTags, branch = Branch.b028)
            }
        }
        if (tag?.name != "OC") return
        val key = (operands.last() as? COSName)?.name
        val group = key?.let { (page.resources?.cosObject?.value("Properties") as? COSDictionary)?.value(it) } as? COSDictionary
        if (group?.name("Type") != "OCG" || !isShown(group)) {
            throw PDFParseError(Code.unsupported, stage = Stage.contentTags, branch = Branch.b029)
        }
    }

    /** Whether the default configuration of the document displays an optional group. */
    private fun isShown(group: COSDictionary): Boolean {
        val properties = document.documentCatalog.cosObject.value("OCProperties") as? COSDictionary
        val configuration = properties?.value("D") as? COSDictionary ?: return false
        fun lists(key: String) = (configuration.value(key) as? COSArray)?.let { array ->
            (0 until array.size()).any { array.getObject(it) === group }
        } ?: false
        val base = configuration.name("BaseState") ?: "ON"
        return !lists("OFF") && (base == "ON" || lists("ON"))
    }

    private fun components(name: String): Int {
        when (name) {
            "DeviceGray" -> return 1
            "DeviceRGB" -> return 3
            "DeviceCMYK" -> return 4
        }
        val space = (page.resources?.cosObject?.value("ColorSpace") as? COSDictionary)?.value(name) as? COSArray
        val kind = space?.takeIf { it.size() > 0 }?.getObject(0) as? COSName
        // Calibrated colours are compared like device colours: only a contrast matters, not the shade.
        return when (kind?.name) {
            "CalGray" -> 1
            "CalRGB" -> 3
            "ICCBased" -> (space?.takeIf { it.size() > 1 }?.getObject(1) as? COSStream)?.number("N", 0.0)?.toInt() ?: 0
            else -> 0
        }
    }

    /** An annotation can cover the page with a drawing of its own. */
    private fun rejectAnnotations() {
        val annotations = page.cosObject.value("Annots") as? COSArray ?: return
        for (index in 0 until annotations.size()) {
            val annotation = annotations.getObject(index) as? COSDictionary ?: continue
            if (annotation.name("Subtype") !in setOf("Link", "Popup")) {
                throw PDFParseError(Code.unsupported, stage = Stage.vectorObjects, branch = Branch.b343)
            }
        }
    }

    private companion object {
        /** These can hide or replace drawn text, so a timetable must not contain them. */
        val concealing = setOf("Do", "BDC", "BMC", "W", "W*")
        val embedded = setOf("sh", "BI")
        val ending = setOf("n", "S", "s", "f", "F", "f*", "B", "B*", "b", "b*")
        val closing = setOf("s", "b", "b*")
        val strokeOnly = setOf("S", "s")
        val fillOnly = setOf("f", "F", "f*")
    }
}
