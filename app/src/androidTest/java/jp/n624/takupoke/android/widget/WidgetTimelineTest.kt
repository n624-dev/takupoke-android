package jp.n624.takupoke.android.widget

import android.content.res.Configuration
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import java.time.LocalDate
import jp.n624.takupoke.android.testing.onMain
import jp.n624.takupoke.android.testing.targetContext
import jp.n624.takupoke.core.common.dateInJapan
import jp.n624.takupoke.core.personal.PersonalEventExactStyle
import jp.n624.takupoke.core.personal.PersonalEventWidgetPriority
import jp.n624.takupoke.core.widget.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WidgetTimelineTest {
    private val day = LocalDate.of(2032, 4, 12)
    private val start = day.dateInJapan(9)!!
    private val end = day.dateInJapan(10)!!
    private val eventEnd = day.dateInJapan(11)!!
    private val period = WidgetSnapshot.Minutes(540, 600)

    private fun snapshot(): WidgetSnapshot {
        val lesson = WidgetSnapshot.Lesson("3-IT", start, end, "09:00〜10:00", 1, 1, "架空科目", "架空室", true,
            cell = WidgetSnapshot.Cell("架空科目", "架空担当", "架空室"), minutes = period)
        val personal = WidgetSnapshot.Personal("架空面談", "10:00〜11:00", WidgetSnapshot.Minutes(600, 660))
        val days = (0L..6L).map { offset ->
            val date = day.plusDays(offset)
            val name = "4/${date.dayOfMonth}"
            WidgetSnapshot.Day("$date", name, name, if (offset == 0L) listOf(lesson) else emptyList(),
                countdowns = listOf(0), personal = if (offset == 0L) listOf(personal) else emptyList(), periods = listOf(period))
        }
        return WidgetSnapshot(days = days, personalStyle = PersonalEventExactStyle.frame,
            personalPriority = PersonalEventWidgetPriority.lessons, personalSelection = "fictional",
            changes = listOf(WidgetSnapshot.Change("$day", "4月12日", "3-IT", "1限", "架空科目")),
            events = listOf(WidgetSnapshot.Event("$day", "$day", "4月12日", "架空行事")),
            countdowns = listOf(WidgetSnapshot.Countdown("架空試験", "2032-04-17", "2032-04-18", "4月17日〜4月18日")))
    }

    private fun expected(node: WidgetNode?): List<String> = when (node) {
        is WidgetText -> listOf(node.text)
        is WidgetCard -> expected(node.child)
        is WidgetPlace -> expected(node.child)
        is WidgetRow -> node.children.flatMap(::expected)
        is WidgetColumn -> node.children.flatMap(::expected)
        is WidgetGrid -> node.boxes.flatMap { expected(it.content) }
        else -> emptyList()
    }

    private fun displayed(view: View): List<String> = when {
        view.visibility != View.VISIBLE || view.width == 0 || view.height == 0 -> emptyList()
        view is TextView -> listOf(view.text.toString())
        view is ViewGroup -> (0 until view.childCount).flatMap { displayed(view.getChildAt(it)) }
        else -> emptyList()
    }

    @OptIn(ExperimentalGlanceRemoteViewsApi::class)
    @Test fun labelsSurviveEveryLessonEventAndMidnightTransition() {
        val full = snapshot()
        val now = day.dateInJapan(8)!!
        val midnights = listOf(day.plusDays(1).dateInJapan()!!, day.plusDays(2).dateInJapan()!!)
        for ((width, height) in listOf(320 to 80, 160 to 160, 320 to 160, 320 to 320, 640 to 320)) {
            val size = DpSize(width.dp, height.dp)
            for (dark in listOf(false, true)) {
                val config = Configuration(targetContext.resources.configuration).apply {
                    val mode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                    fontScale = if (dark) 2f else 1f
                }
                val context = targetContext.createConfigurationContext(config)
                val w = width.toDouble()
                val h = height.toDouble()
                val inset = 2 * WidgetFamily.padding(w, h)
                val views = WidgetViews(PaintTextMeasure(context), WidgetFamily.of(w, h), w - inset, h - inset)
                for (kind in WidgetKind.entries) {
                    val variants = if (kind.showsPersonalEvents) listOf(full, requireNotNull(full.withoutPersonalEvents())) else listOf(full)
                    for (snapshot in variants) {
                        val dates = snapshot.timelineDates(now, kind.showsCurrentLesson, kind.showsPersonalEvents)
                        val lessons = if (kind.showsCurrentLesson) listOf(start, end) else emptyList()
                        val events = if (kind.showsPersonalEvents && snapshot == full) listOf(eventEnd) else emptyList()
                        assertEquals(lessons + events + midnights, dates)
                        for (at in listOf(now) + dates) {
                            val message = "$kind $size $at dark=$dark"
                            val labels = expected(views.view(kind, snapshot, at)).filter(String::isNotEmpty)
                            assertTrue(message, labels.isNotEmpty())
                            val remote = runBlocking {
                                GlanceRemoteViews().compose(context, size) { WidgetContent(kind, snapshot, at) }.remoteViews
                            }
                            val rendered = onMain {
                                val frame = FrameLayout(context)
                                frame.addView(remote.apply(context, frame), -1, -1)
                                fun exact(dp: Int) = MeasureSpec.makeMeasureSpec(
                                    (dp * context.resources.displayMetrics.density).toInt(), MeasureSpec.EXACTLY,
                                )
                                frame.measure(exact(width), exact(height))
                                frame.layout(0, 0, frame.measuredWidth, frame.measuredHeight)
                                displayed(frame).filter(String::isNotEmpty)
                            }
                            assertEquals(message, labels.sorted(), rendered.sorted())
                        }
                    }
                }
            }
        }
    }
}
