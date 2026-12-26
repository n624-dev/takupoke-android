package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import kotlin.math.abs

data class PDF239TextMatrix(
    val a: Double = 1.0,
    val b: Double = 0.0,
    val c: Double = 0.0,
    val d: Double = 1.0,
    val tx: Double = 0.0,
    val ty: Double = 0.0,
) {
    fun x(x: Double, y: Double): Double = a * x + c * y + tx
    fun y(x: Double, y: Double): Double = b * x + d * y + ty
    fun translated(x: Double, y: Double) = copy(tx = x(x, y), ty = y(x, y))

    fun followedBy(m: PDF239TextMatrix) = PDF239TextMatrix(
        m.a * a + m.c * b, m.b * a + m.d * b, m.a * c + m.c * d, m.b * c + m.d * d,
        m.a * tx + m.c * ty + m.tx, m.b * tx + m.d * ty + m.ty,
    )

    companion object {
        fun of(n: List<Double>): PDF239TextMatrix {
            if (n.size != 6 || !n.all { it.isFinite() }) throw unsupportedText(Branch.b305)
            return PDF239TextMatrix(n[0], n[1], n[2], n[3], n[4], n[5])
        }
    }
}

/** One character code of a shown string. Sizes are in thousandths of the font size. */
class PDFDrawnCode(
    val text: String?,
    val width: Double,
    /** A single-byte code 32, the only one that receives word spacing. */
    val wordSpace: Boolean = false,
    /** Vertical writing only: the advance, negative downwards. */
    val verticalAdvance: Double = 0.0,
    /** Vertical writing only: the left edge relative to the text position. */
    val left: Double = 0.0,
)

interface PDFDrawnFont {
    val ascent: Double
    val descent: Double
    val vertical: Boolean get() = false

    /** Null when the bytes do not form whole codes. */
    fun decode(bytes: ByteArray): List<PDFDrawnCode>?
}

/** A font with an explicit ToUnicode map and explicit widths, as the timetable requires. */
class PDF239TextFont(
    private val unicode: Map<Int, String>,
    private val codeBytes: Int,
    private val widths: Map<Int, Double>,
    private val defaultWidth: Double,
    override val ascent: Double,
    override val descent: Double,
) : PDFDrawnFont {
    init {
        val valid = codeBytes in 1..2 && unicode.size in 1..65_536 && defaultWidth.isFinite() && defaultWidth >= 0 &&
            ascent.isFinite() && descent.isFinite() && ascent > descent && widths.values.all { it.isFinite() && it >= 0 }
        if (!valid) throw unsupportedText(Branch.b324)
    }

    override fun decode(bytes: ByteArray): List<PDFDrawnCode>? {
        if (bytes.size % codeBytes != 0) return null
        return (bytes.indices step codeBytes).map { offset ->
            val code = (offset until offset + codeBytes).fold(0) { value, index -> value * 256 + (bytes[index].toInt() and 0xFF) }
            PDFDrawnCode(unicode[code], widths[code] ?: defaultWidth, wordSpace = codeBytes == 1 && code == 32)
        }
    }
}

/**
 * Follows the text operators and places every drawn character. Positions come from the drawing
 * itself. A new source line starts wherever the text position is set explicitly.
 */
class PDF239TextGeometry(
    /** Drawn spaces separate words of one name; only the recovery uses them. */
    private val keepSpaces: Boolean = false,
    /** Also accepts mirrored text, every text mode and an unclosed state at the end; the caller checks the mode. */
    private val lenient: Boolean = false,
    private val check: () -> Unit = {},
) {
    data class State(
        val ctm: PDF239TextMatrix = PDF239TextMatrix(),
        val font: PDFDrawnFont? = null,
        val size: Double = 0.0,
        val spacing: Double = 0.0,
        val wordSpacing: Double = 0.0,
        val scale: Double = 1.0,
        val leading: Double = 0.0,
        val rise: Double = 0.0,
        val rendering: Int = 0,
    )

    var state = State()
        private set
    private val stack = ArrayDeque<State>()
    private var matrix = PDF239TextMatrix()
    private var lineMatrix = matrix
    private var inText = false
    private var line = 0
    private var order = 0
    private var operations = 0
    private var textUnits = 0
    private val drawn = mutableListOf<PDFGlyph>()
    val glyphs: List<PDFGlyph> get() = drawn

    /** Paint changes affecting text share its budget, independently of the path reader. */
    fun countOperation() {
        operations += 1
        if (operations > 1_000_000) throw PDFParseError(Code.limit, branch = Branch.b323)
        if (operations % 128 == 0) check()
    }

    fun operation(name: String, numbers: List<Double> = emptyList()) {
        countOperation()
        if (operandCounts[name] != numbers.size || !numbers.all { it.isFinite() }) throw unsupportedText(Branch.b306)
        when (name) {
            "q" -> {
                if (stack.size >= 64) throw PDFParseError(Code.limit, branch = Branch.b322)
                stack.addLast(state)
            }
            "Q" -> {
                state = stack.removeLastOrNull() ?: throw unsupportedText(Branch.b307)
                line += 1
            }
            "cm" -> {
                state = state.copy(ctm = PDF239TextMatrix.of(numbers).followedBy(state.ctm))
                line += 1
            }
            "BT" -> {
                if (inText) throw unsupportedText(Branch.b308)
                inText = true
                startLine(PDF239TextMatrix())
            }
            "ET" -> {
                if (!inText) throw unsupportedText(Branch.b309)
                inText = false
            }
            "Tm" -> {
                if (!inText) throw unsupportedText(Branch.b310)
                startLine(PDF239TextMatrix.of(numbers))
            }
            "Td", "TD", "T*" -> {
                if (!inText) throw unsupportedText(Branch.b311)
                if (name == "TD") state = state.copy(leading = -numbers[1])
                val next = if (name == "T*") listOf(0.0, -state.leading) else numbers
                startLine(lineMatrix.translated(next[0], next[1]))
            }
            "Tc" -> state = state.copy(spacing = numbers[0])
            "Tw" -> state = state.copy(wordSpacing = numbers[0])
            "Tz" -> state = state.copy(scale = numbers[0] / 100)
            "TL" -> state = state.copy(leading = numbers[0])
            "Ts" -> {
                state = state.copy(rise = numbers[0])
                line += 1
            }
            "Tr" -> {
                val modes = if (lenient) 0..7 else 0..2
                val mode = modes.firstOrNull { it.toDouble() == numbers[0] } ?: throw unsupportedText(Branch.b312)
                state = state.copy(rendering = mode)
            }
        }
    }

    private fun startLine(position: PDF239TextMatrix) {
        lineMatrix = position
        matrix = position
        line += 1
    }

    fun font(font: PDFDrawnFont, size: Double) {
        if (!size.isFinite() || !lenient && size <= 0) throw unsupportedText(Branch.b314)
        state = state.copy(font = font, size = size)
    }

    fun adjust(amount: Double) {
        if (!inText || !amount.isFinite()) throw unsupportedText(Branch.b315)
        val shift = -amount / 1000 * state.size
        matrix = if (state.font?.vertical == true) matrix.translated(0.0, shift) else matrix.translated(shift * state.scale, 0.0)
    }

    fun show(bytes: ByteArray) {
        check()
        val font = state.font ?: throw unsupportedText(Branch.b316)
        val sized = if (lenient) state.size != 0.0 && state.scale != 0.0 else state.size > 0 && state.scale > 0
        val codes = if (inText && sized) font.decode(bytes) else null
        if (codes == null || order + codes.size > 100_000) throw unsupportedText(Branch.b316)
        for (code in codes) {
            if (order % 128 == 0) check()
            draw(code, font)
        }
    }

    private fun draw(code: PDFDrawnCode, font: PDFDrawnFont) {
        val text = code.text
        if (text.isNullOrEmpty() || textUnits + text.length > 100_000) throw unsupportedText(Branch.b317)
        val unit = state.size / 1000
        val left = code.left * unit * state.scale
        val right = left + code.width * unit * state.scale
        val bottom = (if (font.vertical) code.verticalAdvance else font.descent) * unit + state.rise
        val top = (if (font.vertical) 0.0 else font.ascent) * unit + state.rise
        val total = matrix.followedBy(state.ctm)
        val corners = listOf(left to bottom, right to bottom, left to top, right to top)
        val xs = corners.map { (x, y) -> total.x(x, y) }
        val ys = corners.map { (x, y) -> total.y(x, y) }
        if (!(xs + ys).all { it.isFinite() && abs(it) < 10_000_000 }) throw unsupportedText(Branch.b318)
        val width = xs.max() - xs.min()
        val height = ys.max() - ys.min()
        val sized = code.width > 0 && width > 0 && height > 0
        val blank = text.isPDFBlank()
        if (!blank && !sized) throw unsupportedText(Branch.b319)
        if (sized && (!blank || keepSpaces)) {
            drawn += PDFGlyph(text, xs.min(), ys.min(), width, height, sourceLine = line, sourceOrder = order)
        }
        textUnits += text.length
        order += 1
        val spacing = state.spacing + if (code.wordSpace) state.wordSpacing else 0.0
        matrix = if (font.vertical) {
            matrix.translated(0.0, code.verticalAdvance * unit + spacing)
        } else {
            matrix.translated((code.width * unit + spacing) * state.scale, 0.0)
        }
    }

    fun finish(): List<PDFGlyph> {
        check()
        val open = inText || stack.isNotEmpty()
        if (open && !lenient || drawn.isEmpty()) throw unsupportedText(Branch.b320)
        return drawn.toList()
    }

    companion object {
        private val operandCounts = mapOf(
            "q" to 0, "Q" to 0, "cm" to 6, "BT" to 0, "ET" to 0, "Tm" to 6, "Td" to 2, "TD" to 2, "T*" to 0,
            "Tc" to 1, "Tw" to 1, "Tz" to 1, "TL" to 1, "Ts" to 1, "Tr" to 1,
        )

        /** The number of operands of a text operator handled by [operation], or null. */
        fun operands(name: String): Int? = operandCounts[name]
    }
}
