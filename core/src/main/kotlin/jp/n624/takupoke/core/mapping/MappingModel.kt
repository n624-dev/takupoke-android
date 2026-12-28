package jp.n624.takupoke.core.mapping

import java.util.UUID
import jp.n624.takupoke.core.changes.ChangeAnalysis
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.mapping.SchoolNames.ChangeField
import jp.n624.takupoke.core.mapping.SchoolNames.Lesson
import jp.n624.takupoke.core.pdf.PDFAnalysis
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.special.SpecialScheduleAnalysis
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableLessonNames
import jp.n624.takupoke.core.syllabus.SyllabusData
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owned by the application scope on the main thread. The previous result stays visible during a rebuild. */
class MappingModel(private val scope: CoroutineScope, private val worker: CoroutineDispatcher = Dispatchers.Default) {
    data class Key(val materials: UUID, val specials: UUID, val syllabus: String?, val schoolYear: Int)

    class Source(
        val key: Key, val timetable: PDFAnalysis?, val changes: ChangeAnalysis?,
        val specials: List<SpecialScheduleAnalysis>, val syllabus: SyllabusData?,
    ) {
        fun input(): SchoolNames.Input {
            val year = timetable?.schoolYear ?: specials.maxOfOrNull { it.schoolYear } ?: key.schoolYear
            val active = specials.filter { it.schoolYear == year }
            fun lessons(kind: SpecialScheduleKind) = active.filter { it.kind == kind }.flatMap { analysis ->
                analysis.lessons.map { Lesson(it.className, it.subject, it.teacher, it.room) }
            }
            val rows = changes?.scheduleRecords.orEmpty().filter { (it.schoolYear ?: year) == year }
            return SchoolNames.Input(
                schoolYear = year,
                weekly = timetable?.lessons.orEmpty().map { Lesson(it.className, it.names.subject, it.names.teacher, it.names.room) },
                weeklyLegend = timetable?.legend,
                exam = lessons(SpecialScheduleKind.exam),
                examLegend = active.lastOrNull { it.kind == SpecialScheduleKind.exam }?.legend,
                returned = lessons(SpecialScheduleKind.examReturn),
                returnLegend = active.lastOrNull { it.kind == SpecialScheduleKind.examReturn }?.legend,
                changes = rows.flatMap {
                    listOf(
                        ChangeField(it.displayClassName, it.beforeSubject),
                        ChangeField(it.displayClassName, it.afterSubject, it.isRoomChange, it.teacher),
                    )
                },
                changeTeachers = rows.map { it.teacher },
                changeRooms = rows.map { it.room },
                syllabus = syllabus,
            )
        }
    }

    data class State(val current: SchoolNames? = null, val ready: Boolean = false)
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    val current get() = state.value.current
    private var key: Key? = null
    private var task: Job? = null
    private var retired = false

    fun update(source: Source) {
        if (retired || key == source.key) return
        key = source.key
        task?.cancel()
        task = scope.launch {
            val names = withContext(worker) {
                try {
                    SchoolNames(source.input()) { ensureActive() }
                } catch (_: MappingError.InvalidPackage) {
                    // Too many rules. The source spelling is still usable.
                    null
                }
            }
            ensureActive()
            if (key == source.key) mutableState.value = State(names, ready = true)
        }
    }

    suspend fun waitUntilCurrent() {
        while (true) {
            val running = task ?: return
            running.join()
            if (running === task) return
        }
    }

    fun resetForRetention() {
        retired = true
        task?.cancel()
        task = null
        key = null
        mutableState.value = State()
    }

    fun resumeAfterRetention() {
        retired = false
    }

    fun names(lesson: PDFLesson): TimetableLessonNames = current?.rules?.applying(lesson.names, lesson.className) ?: lesson.names

    fun names(change: ScheduleChange): ChangePresentation = current?.rules?.presenting(change) ?: ChangePresentation.source(change)
}
