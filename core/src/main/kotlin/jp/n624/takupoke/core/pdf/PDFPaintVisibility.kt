package jp.n624.takupoke.core.pdf

import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private fun hidden(branch: Branch) = PDFParseError(Code.unsupported, stage = Stage.paintVisibility, branch = branch)

/** The box of an axis-aligned rectangle, or null for any other outline. */
fun rectangleBounds(path: List<PDFPoint>): PDFBox? {
    val corners = path.distinct()
    if (corners.size != 4 || path.size !in 4..5 || path.size == 5 && path.first() != path.last()) return null
    val box = PDFBox(corners.minOf { it.x }, corners.minOf { it.y }, corners.maxOf { it.x }, corners.maxOf { it.y })
    val onEdges = corners.all { (it.x == box.left || it.x == box.right) && (it.y == box.top || it.y == box.bottom) }
    val straight = path.indices.all { index ->
        val next = path[(index + 1) % path.size]
        path[index].x == next.x || path[index].y == next.y
    }
    return box.takeIf { onEdges && straight && box.left < box.right && box.top < box.bottom }
}

/** Null when nothing with an area remains. */
fun PDFBox.intersection(other: PDFBox): PDFBox? {
    val box = PDFBox(max(left, other.left), max(top, other.top), min(right, other.right), min(bottom, other.bottom))
    return box.takeIf { it.left < it.right && it.top < it.bottom }
}

/** The largest factor by which the matrix widens a stroke. */
val PDF239TextMatrix.strokeScale: Double
    get() {
        val sum = a * a + b * b + c * c + d * d
        val determinant = a * d - b * c
        return sqrt((sum + sqrt(max(0.0, sum * sum - 4 * determinant * determinant))) / 2)
    }

/**
 * Proves for the recovery that text and rules contrast with everything painted beneath them and
 * that nothing is painted over them. Anything that cannot be proven is an error; no character is
 * dropped. Boxes are displayed coordinates.
 */
class PDFPaintVisibility(private val check: () -> Unit = {}) {
    private data class Colour(val red: Double, val green: Double, val blue: Double) {
        fun differs(other: Colour) =
            maxOf(abs(red - other.red), abs(green - other.green), abs(blue - other.blue)) > 1.0 / 255
    }

    private data class State(
        val fill: Colour = black,
        val stroke: Colour = black,
        val fillComponents: Int = 1,
        val strokeComponents: Int = 1,
        val mode: Int = 0,
        val width: Double = 1.0,
    )

    /** A painted area. A stroke has no single covered area, so its colour is null. */
    private class Paint(val box: PDFBox, val colour: Colour?, val order: Int)
    private class Text(val box: PDFBox, val state: State, val order: Int)

    private var state = State()
    private val stack = ArrayDeque<State>()
    private val paints = mutableListOf<Paint>()
    private val rules = mutableListOf<Paint>()
    private val texts = mutableListOf<Text>()
    private var order = 0
    private var work = 0

    private fun consume() {
        work += 1
        if (work > 10_000_000) throw PDFParseError(Code.limit, branch = Branch.b009)
        if (work % 128 == 0) check()
    }

    /** Selects a colour space by its number of components, which starts at black. */
    fun colourSpace(stroke: Boolean, components: Int) {
        if (components !in setOf(1, 3, 4)) throw hidden(Branch.b007)
        state = if (stroke) {
            state.copy(stroke = black, strokeComponents = components)
        } else {
            state.copy(fill = black, fillComponents = components)
        }
    }

    /** The number of operands of a colour or line operator in the current state, or null. */
    fun operands(name: String): Int? = when (name) {
        "q", "Q" -> 0
        "g", "G", "Tr", "w" -> 1
        "rg", "RG" -> 3
        "k", "K" -> 4
        "sc", "scn" -> state.fillComponents
        "SC", "SCN" -> state.strokeComponents
        else -> null
    }

    fun operation(name: String, numbers: List<Double> = emptyList()) {
        if (operands(name) != numbers.size || !numbers.all { it.isFinite() }) throw hidden(Branch.b019)
        when (name) {
            "q" -> {
                if (stack.size >= 64) throw PDFParseError(Code.limit, branch = Branch.b189)
                stack.addLast(state)
            }
            "Q" -> state = stack.removeLastOrNull() ?: throw unsupportedText(Branch.b190)
            "Tr" -> state = state.copy(mode = numbers[0].toInt())
            "w" -> {
                if (numbers[0] < 0) throw unsupportedText(Branch.b195)
                state = state.copy(width = numbers[0])
            }
            else -> colour(numbers, stroke = name.first().isUpperCase())
        }
    }

    private fun colour(values: List<Double>, stroke: Boolean) {
        if (values.any { it !in 0.0..1.0 }) throw hidden(Branch.b006)
        val colour = when (values.size) {
            1 -> Colour(values[0], values[0], values[0])
            3 -> Colour(values[0], values[1], values[2])
            else -> Colour(1 - min(1.0, values[0] + values[3]), 1 - min(1.0, values[1] + values[3]), 1 - min(1.0, values[2] + values[3]))
        }
        state = if (stroke) {
            state.copy(stroke = colour, strokeComponents = values.size)
        } else {
            state.copy(fill = colour, fillComponents = values.size)
        }
    }

    fun glyph(glyph: PDFGlyph) {
        if (texts.size >= 100_000) throw PDFParseError(Code.limit, branch = Branch.b009)
        texts += Text(PDFBox(glyph.x, glyph.y, glyph.x + glyph.width, glyph.y + glyph.height), state, order++)
    }

    /** [paths] are already closed where the operator closes them. [clip] is the visible area. */
    fun paths(paths: List<List<PDFPoint>>, fill: Boolean, stroke: Boolean, strokeScale: Double, curved: Boolean, clip: PDFBox) {
        if (curved || !strokeScale.isFinite()) throw hidden(Branch.b020)
        if (fill) fill(paths, clip)
        if (stroke) {
            // Only a zero-width hairline has a device-dependent width.
            val width = if (state.width == 0.0) 1.0 else state.width
            stroke(paths, width * strokeScale / 2, clip)
        }
    }

    private fun fill(paths: List<List<PDFPoint>>, clip: PDFBox) {
        // Subpaths are painted at once: they cannot cover each other, but an overlap could be a hole.
        val filled = mutableListOf<PDFBox>()
        for (path in paths) {
            consume()
            val flat = path.size < 3 || path.all { it.x == path[0].x } || path.all { it.y == path[0].y }
            if (flat) continue
            val whole = rectangleBounds(path) ?: throw hidden(Branch.b020)
            for (other in filled) {
                consume()
                if (whole.intersection(other) != null) throw hidden(Branch.b020)
            }
            filled += whole
        }
        val current = order++
        for (whole in filled) {
            val box = whole.intersection(clip)
            if (box == null) {
                if (isThin(whole)) throw clipped()
                continue
            }
            val paint = Paint(box, state.fill, current)
            add(paint)
            if (isThin(whole)) rules += paint
        }
    }

    private fun stroke(paths: List<List<PDFPoint>>, radius: Double, clip: PDFBox) {
        for (path in paths) {
            for ((a, b) in path.zipWithNext()) {
                consume()
                if (a.x != b.x && a.y != b.y) throw hidden(Branch.b020)
                val line = PDFBox(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y))
                val current = order++
                val box = PDFBox(line.left - radius, line.top - radius, line.right + radius, line.bottom + radius)
                    .intersection(clip) ?: throw clipped()
                add(Paint(box, null, current))
                if (max(line.right - line.left, line.bottom - line.top) > 0.1) rules += Paint(line, state.stroke, current)
            }
        }
    }

    private fun clipped() = PDFParseError(Code.unsupported, stage = Stage.clippingBounds, branch = Branch.b010)

    private fun add(paint: Paint) {
        if (paints.size >= 100_000) throw PDFParseError(Code.limit, branch = Branch.b009)
        paints += paint
    }

    fun inkAreas(): List<PDFBox> = paints.mapNotNull { paint ->
        consume()
        paint.box.takeIf { paint.colour != null && paint.colour != white && !isThin(it) }
    }

    fun validate() {
        check()
        val thinFills = rules.filter { it.colour != null && isThin(it.box) }.mapTo(mutableSetOf()) { it.order }
        rules.forEach { validateRule(it, thinFills) }
        texts.forEach { validateText(it) }
        check()
    }

    private fun validateRule(rule: Paint, thinFills: Set<Int>) {
        val ink = rule.colour ?: return
        var background = white
        for (paint in paints.asReversed()) {
            consume()
            // Rules meet at every corner of a grid. Each of them proves its own contrast.
            val otherRule = paint.colour == null || paint.order in thinFills && isThin(paint.box)
            if (paint.order == rule.order || otherRule || !cutsRule(paint.box, rule.box)) continue
            if (paint.order > rule.order || !ink.differs(paint.colour!!)) throw hidden(Branch.b212)
            if (!contains(paint.box, rule.box)) continue
            background = paint.colour
            break
        }
        if (!ink.differs(background)) throw hidden(Branch.b203)
    }

    private fun validateText(text: Text) {
        val ink = if (text.state.mode == 0) text.state.fill else text.state.stroke
        var background = white
        for (paint in paints.asReversed()) {
            consume()
            if (paint.box.intersection(text.box) == null || isThin(paint.box) && onlyAtEdge(paint.box, text.box)) continue
            if (paint.order > text.order || paint.colour == null || !ink.differs(paint.colour)) throw hidden(Branch.b212)
            // Each partial background must contrast; the search goes on for the one beneath all of the text.
            if (!contains(paint.box, text.box)) continue
            background = paint.colour
            break
        }
        if (!ink.differs(background)) throw hidden(Branch.b203)
    }

    private companion object {
        val black = Colour(0.0, 0.0, 0.0)
        val white = Colour(1.0, 1.0, 1.0)

        fun contains(outer: PDFBox, inner: PDFBox) =
            outer.left <= inner.left && outer.right >= inner.right && outer.top <= inner.top && outer.bottom >= inner.bottom

        fun isThin(box: PDFBox): Boolean {
            val width = box.right - box.left
            val height = box.bottom - box.top
            return width <= 2.1 && height > 3 || height <= 2.1 && width > 3
        }

        /** Sharing an edge leaves the other half of a rule visible, so only its centre line counts. */
        fun cutsRule(paint: PDFBox, rule: PDFBox): Boolean {
            val x = (rule.left + rule.right) / 2
            val y = (rule.top + rule.bottom) / 2
            return if (rule.bottom - rule.top > rule.right - rule.left) {
                paint.left < x && x < paint.right && min(paint.bottom, rule.bottom) > max(paint.top, rule.top)
            } else {
                paint.top < y && y < paint.bottom && min(paint.right, rule.right) > max(paint.left, rule.left)
            }
        }

        /**
         * A rule may enter the outer tenth of a character's font box, which is empty space around the
         * letter. It must come in from outside; a line through the letter is not at the edge.
         */
        fun onlyAtEdge(rule: PDFBox, glyph: PDFBox): Boolean {
            if (rule.right - rule.left > rule.bottom - rule.top) {
                val margin = 0.1 * (glyph.bottom - glyph.top)
                return rule.top <= glyph.top && rule.bottom <= glyph.top + margin ||
                    rule.bottom >= glyph.bottom && rule.top >= glyph.bottom - margin
            }
            val margin = 0.1 * (glyph.right - glyph.left)
            return rule.left <= glyph.left && rule.right <= glyph.left + margin ||
                rule.right >= glyph.right && rule.left >= glyph.right - margin
        }
    }
}
