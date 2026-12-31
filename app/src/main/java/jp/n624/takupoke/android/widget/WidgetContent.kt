package jp.n624.takupoke.android.widget

import android.annotation.SuppressLint
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.background
import androidx.glance.color.ColorProvider
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import jp.n624.takupoke.android.R
import jp.n624.takupoke.core.personal.PersonalEventColor
import jp.n624.takupoke.core.widget.WidgetBox
import jp.n624.takupoke.core.widget.WidgetCard
import jp.n624.takupoke.core.widget.WidgetChangedSymbol
import jp.n624.takupoke.core.widget.WidgetChangedSymbolScale
import jp.n624.takupoke.core.widget.WidgetColumn
import jp.n624.takupoke.core.widget.WidgetDot
import jp.n624.takupoke.core.widget.WidgetFamily
import jp.n624.takupoke.core.widget.WidgetGrid
import jp.n624.takupoke.core.widget.WidgetKind
import jp.n624.takupoke.core.widget.WidgetLine
import jp.n624.takupoke.core.widget.WidgetNode
import jp.n624.takupoke.core.widget.WidgetPlace
import jp.n624.takupoke.core.widget.WidgetRow
import jp.n624.takupoke.core.widget.WidgetShape
import jp.n624.takupoke.core.widget.WidgetSnapshot
import jp.n624.takupoke.core.widget.WidgetSpace
import jp.n624.takupoke.core.widget.WidgetText
import jp.n624.takupoke.core.widget.WidgetTextColor
import jp.n624.takupoke.core.widget.WidgetTextWeight
import jp.n624.takupoke.core.widget.WidgetViews
import java.time.Instant

/** A color in light and dark appearance. */
private data class Tone(val day: Color, val night: Color) {
    val provider get() = ColorProvider(day = day, night = night)

    /** Mixed into the widget's background, because widgets cannot make a single element transparent on every version. */
    fun mixed(dayShare: Float, nightShare: Float) = Tone(
        day.copy(alpha = dayShare).compositeOver(backgroundTone.day), night.copy(alpha = nightShare).compositeOver(backgroundTone.night),
    )

    fun ended(ended: Boolean) = if (ended) mixed(0.5f, 0.5f) else this
}

/** The same as `widget_background` in the color resources. */
private val backgroundTone = Tone(Color.White, Color(0xFF1C1C1E))
private val primaryTone = Tone(Color.Black, Color.White)
private val secondaryTone = Tone(Color(0xFF636366), Color(0xFFAEAEB2))
private val changedTone = Tone(Color(0xFFB25000), Color(0xFFFF9F0A))
private val cardTone = Tone(Color(0xFFF2F2F4), Color(0xFF2C2C30))
private val lineTone = Tone(Color(0xFFDCDCE0), Color(0xFF3A3A3E))
private val eventTone = Tone(Color(0xFF30B0C7), Color(0xFF40C8E0))

private fun tone(color: PersonalEventColor?): Tone =
    color?.let { Color(it.red.toFloat(), it.green.toFloat(), it.blue.toFloat()) }?.let { Tone(it, it) } ?: eventTone

/** Glance drops the children of a container after the tenth. */
private const val MAX_CHILDREN = 10

@Composable
internal fun WidgetContent(kind: WidgetKind, snapshot: WidgetSnapshot?, at: Instant) {
    val context = LocalContext.current
    val size = LocalSize.current
    val width = size.width.value.toDouble()
    val height = size.height.value.toDouble()
    val family = WidgetFamily.of(width, height)
    val padding = WidgetFamily.padding(width, height)
    val node = WidgetViews(PaintTextMeasure(context), family, width - padding * 2, height - padding * 2).view(kind, snapshot, at)
    Box(
        GlanceModifier.fillMaxSize().appWidgetBackground().background(ImageProvider(R.drawable.widget_background))
            .clickable(actionStartActivity(WidgetDestination.intent(context, kind))).padding(padding.dp),
        contentAlignment = if (family == WidgetFamily.strip) Alignment.CenterStart else Alignment.TopStart,
    ) { Node(node) }
}

private val Double.dp get() = toFloat().dp

private fun GlanceModifier.labeled(label: String?) = if (label.isNullOrEmpty()) this else semantics { contentDescription = label }

// Glance has no LocalConfiguration, and every update composes the widget anew.
@SuppressLint("LocalContextConfigurationRead")
@Composable
private fun Node(node: WidgetNode, modifier: GlanceModifier = GlanceModifier) {
    when (node) {
        is WidgetText -> TextNode(node, modifier)
        is WidgetChangedSymbol -> {
            val side = node.size * LocalContext.current.resources.configuration.fontScale * WidgetChangedSymbolScale
            Tinted(R.drawable.widget_changed, changedTone.ended(node.ended), modifier.size(side.dp))
        }
        is WidgetDot -> Box(modifier.width(node.width.dp).height(node.size.dp), contentAlignment = Alignment.Center) {
            Tinted(R.drawable.widget_dot, tone(node.color).ended(node.ended), GlanceModifier.size(node.size.dp))
        }
        is WidgetSpace -> Spacer(modifier.height(node.height.dp))
        is WidgetLine -> Box(modifier.width(node.width.dp).height(node.height.dp).background(lineTone.provider)) {}
        is WidgetPlace -> Box(
            modifier.width(node.width.dp).height(node.height.dp),
            contentAlignment = if (node.atTop) Alignment.TopStart else Alignment.CenterStart,
        ) { Node(node.child) }
        is WidgetRow -> RowNode(node, modifier)
        is WidgetColumn -> ColumnNode(node, modifier)
        is WidgetCard -> Box(modifier.width(node.width.dp).height(node.height.dp), contentAlignment = Alignment.CenterStart) {
            Tinted(R.drawable.widget_fill_12, cardTone, GlanceModifier.fillMaxSize())
            Box(GlanceModifier.fillMaxSize().padding(node.padding.dp), contentAlignment = Alignment.CenterStart) { Node(node.child) }
        }
        is WidgetGrid -> Box(modifier.width(node.width.dp).height(node.height.dp)) {
            for (layer in node.boxes.chunked(MAX_CHILDREN).chunked(MAX_CHILDREN)) {
                Box(GlanceModifier.fillMaxSize()) {
                    for (boxes in layer) Box(GlanceModifier.fillMaxSize()) { for (box in boxes) GridBox(box) }
                }
            }
        }
    }
}

@Composable
private fun TextNode(node: WidgetText, modifier: GlanceModifier) {
    val color = when (node.color) {
        WidgetTextColor.primary -> primaryTone
        WidgetTextColor.secondary -> secondaryTone
        WidgetTextColor.changed -> changedTone
    }
    val weight = when (node.weight) {
        WidgetTextWeight.regular -> FontWeight.Normal
        WidgetTextWeight.medium -> FontWeight.Medium
        WidgetTextWeight.semibold, WidgetTextWeight.bold -> FontWeight.Bold
    }
    val width = node.width
    val placed = when {
        width != null -> modifier.width((width + node.indent).dp)
        node.centered && modifier == GlanceModifier -> modifier.fillMaxWidth()
        else -> modifier
    }
    Text(
        node.text,
        placed.padding(start = node.indent.dp).labeled(node.label),
        TextStyle(
            color = color.ended(node.ended).provider, fontSize = node.size.sp, fontWeight = weight,
            textAlign = if (node.centered) TextAlign.Center else if (node.atEnd) TextAlign.End else TextAlign.Start,
        ),
        maxLines = node.maxLines,
    )
}

/** A child of a row or the space before it. */
private class RowPart(val node: WidgetNode?, val fills: Boolean = false)

@Composable
private fun RowNode(node: WidgetRow, modifier: GlanceModifier) {
    val parts = node.children.flatMapIndexed { index, child ->
        val part = RowPart(child, fills = index == node.fill)
        if (index > 0 && node.spacing > 0) listOf(RowPart(null), part) else listOf(part)
    }
    val alignment = if (node.bottom) Alignment.Bottom else Alignment.CenterVertically
    val placed = if (node.fill != null && modifier == GlanceModifier) modifier.fillMaxWidth() else modifier

    @Composable
    fun Part(part: RowPart, weight: GlanceModifier) {
        when {
            part.node == null -> Spacer(GlanceModifier.width(node.spacing.dp))
            part.fills && node.fillAtEnd -> Box(weight, contentAlignment = Alignment.CenterEnd) { Node(part.node) }
            part.fills -> Node(part.node, weight)
            else -> Node(part.node)
        }
    }

    Row(placed.labeled(node.label), verticalAlignment = alignment) {
        if (parts.size <= MAX_CHILDREN) {
            for (part in parts) Part(part, GlanceModifier.defaultWeight())
        } else {
            for (group in parts.chunked(MAX_CHILDREN)) {
                val filling = if (group.any { it.fills }) GlanceModifier.defaultWeight() else GlanceModifier
                Row(filling, verticalAlignment = alignment) {
                    for (part in group) Part(part, GlanceModifier.defaultWeight())
                }
            }
        }
    }
}

@Composable
private fun ColumnNode(node: WidgetColumn, modifier: GlanceModifier) {
    val parts = node.children.flatMapIndexed { index, child ->
        if (index > 0 && node.spacing > 0) listOf(WidgetSpace(node.spacing), child) else listOf(child)
    }
    Column(modifier.labeled(node.label)) {
        if (parts.size <= MAX_CHILDREN) {
            for (part in parts) Node(part)
        } else {
            for (group in parts.chunked(MAX_CHILDREN)) Column { for (part in group) Node(part) }
        }
    }
}

@Composable
private fun GridBox(box: WidgetBox) {
    Box(GlanceModifier.padding(start = box.x.dp, top = box.y.dp)) {
        Box(GlanceModifier.width(box.width.dp).height(box.height.dp).labeled(box.label), contentAlignment = Alignment.Center) {
            val full = GlanceModifier.fillMaxSize()
            when (val shape = box.shape) {
                WidgetShape.None -> Unit
                is WidgetShape.Card -> {
                    Tinted(R.drawable.widget_fill_5, cardTone, full)
                    if (shape.changed) Tinted(R.drawable.widget_ring_5, changedTone, full)
                }
                is WidgetShape.Event -> {
                    Tinted(R.drawable.widget_fill_3, tone(shape.color).mixed(0.22f, 0.42f), full)
                    if (shape.outlined) Tinted(R.drawable.widget_ring_3, tone(shape.color), full)
                }
                is WidgetShape.Frame ->
                    Tinted(if (shape.line > 1.25) R.drawable.widget_ring_5_thick else R.drawable.widget_ring_5, tone(shape.color), full)
            }
            box.content?.let { Node(it) }
        }
    }
}

@Composable
private fun Tinted(@DrawableRes image: Int, tone: Tone, modifier: GlanceModifier) {
    Image(ImageProvider(image), null, modifier, ContentScale.FillBounds, ColorFilter.tint(tone.provider))
}
