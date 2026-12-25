package jp.n624.takupoke.android.widget

import android.content.Context
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import jp.n624.takupoke.core.widget.WidgetTextMeasure
import jp.n624.takupoke.core.widget.WidgetTextWeight
import kotlin.math.ceil

/** Measures text as the TextView of a widget lays it out. */
internal class PaintTextMeasure(context: Context) : WidgetTextMeasure {
    private val metrics = context.resources.displayMetrics
    private val density = metrics.density.toDouble()
    private val paints = mutableMapOf<Pair<Double, WidgetTextWeight>, TextPaint>()
    private val heights = mutableMapOf<Triple<String, Double, WidgetTextWeight>, Double>()

    override val fontScale: Double = context.resources.configuration.fontScale.toDouble()

    private fun paint(size: Double, weight: WidgetTextWeight) = paints.getOrPut(size to weight) {
        TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size.toFloat(), metrics)
            typeface = when (weight) {
                WidgetTextWeight.regular -> Typeface.DEFAULT
                WidgetTextWeight.medium -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                // Widgets have no semibold.
                WidgetTextWeight.semibold, WidgetTextWeight.bold -> Typeface.DEFAULT_BOLD
            }
        }
    }

    override fun width(text: String, size: Double, weight: WidgetTextWeight): Double =
        ceil(Layout.getDesiredWidth(text, paint(size, weight)).toDouble()) / density

    override fun lineHeight(text: String, size: Double, weight: WidgetTextWeight): Double =
        heights.getOrPut(Triple(text, size, weight)) {
            // Characters of another font can make a line taller.
            val layout = layout(text, size, weight, Int.MAX_VALUE / 4)
            layout.height / density / maxOf(1, layout.lineCount)
        }

    override fun lines(text: String, size: Double, weight: WidgetTextWeight, width: Double): Int =
        layout(text, size, weight, maxOf(1, (width * density).toInt())).lineCount

    private fun layout(text: String, size: Double, weight: WidgetTextWeight, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint(size, weight), width)
            .setIncludePad(true)
            .setUseLineSpacingFromFallbacks(true)
            .build()
}
