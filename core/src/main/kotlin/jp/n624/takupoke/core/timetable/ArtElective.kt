package jp.n624.takupoke.core.timetable

import jp.n624.takupoke.core.changes.ChangeNormalizer
import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.mapping.MappingRules
import jp.n624.takupoke.core.mapping.presenting
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.special.SpecialScheduleLesson
import jp.n624.takupoke.core.special.TimetableLessonNames

@Suppress("EnumEntryName")
enum class ArtElective(val rawValue: String) {
    music("音楽"), art("美術"), calligraphy("書道");

    companion object {
        const val STORAGE_KEY = "timetableArtElective"

        fun fromRawValue(value: String): ArtElective? = entries.find { it.rawValue == value }

        fun title(options: List<String>): String = options.joinToString("・", "芸術（", "）")

        fun applies(className: String): Boolean = ChangeNormalizer.canonicalClassName(className).startsWith("1_")

        /** Null for another subject, empty for art without a definite list of options. */
        fun options(source: String): List<ArtElective>? {
            val text = PDFSchoolParser.key(source)
            if (!text.startsWith("芸術")) return null
            val rest = text.drop(2)
            if (rest.isEmpty() || rest.startsWith(':')) return emptyList()
            if (!rest.startsWith('(') || ')' !in rest) return null
            return rest.substringBefore(')').drop(1).split('・', ',', '、', '/').filter { it.isNotEmpty() }
                .map { fromRawValue(it) ?: return emptyList() }
        }
    }
}

/** The personal elective applies to the timetable classes, even when the change list has its own selection. */
class LessonVisibility(
    art: ArtElective? = null,
    ownClasses: Collection<String> = emptyList(),
    private val rules: MappingRules? = null,
) {
    private val classes = ownClasses.filter { ArtElective.applies(it) }.toSortedSet()
    private val choice = art?.takeIf { classes.isNotEmpty() }
    val artRevision = choice?.let { it.rawValue + "|" + classes.joinToString(",") }

    fun artFor(className: String): ArtElective? = choice?.takeIf { className in classes }

    private fun options(source: String, className: String, fullName: String? = null): List<ArtElective>? =
        ArtElective.options(source) ?: (fullName ?: rules?.canonicalSubject(source, className))?.let { ArtElective.options(it) }

    fun shows(lesson: PDFLesson): Boolean {
        val art = artFor(lesson.className) ?: return true
        val options = options(lesson.names.subject, lesson.className, lesson.names.subjectFullName)
        return options.isNullOrEmpty() || art in options
    }

    fun shows(lesson: SpecialScheduleLesson): Boolean {
        val art = artFor(lesson.className) ?: return true
        val options = options(lesson.subject, lesson.className)
        return options.isNullOrEmpty() || art in options
    }

    fun shows(change: ScheduleChange): Boolean {
        if (choice == null) return true
        val name = change.displayClassName
        val art = artFor(name) ?: return true
        val fields = listOfNotNull(change.beforeSubject, change.afterSubject.takeUnless { change.isCancellation })
        if (fields.all { it.isBlank() }) return true
        val mapped by lazy(LazyThreadSafetyMode.NONE) { rules?.presenting(change) }
        return fields.withIndex().any { (index, source) ->
            if (source.isBlank()) return@any false
            val options = ArtElective.options(source) ?: run {
                val names = if (index == 0) mapped?.before else mapped?.after
                names?.let { options(it.subject, name, it.subjectFullName) }
            }
            options.isNullOrEmpty() || art in options
        }
    }

    /** The original lessons and changes available for details and clocks. */
    fun visibleSlot(slot: TimetableSchedule.Slot, className: String): TimetableSchedule.Slot {
        if (artFor(className) == null) return slot
        return slot.copy(
            baseLessons = slot.baseLessons.filter(::shows),
            specialLessons = slot.specialLessons.filter { shows(it.lesson) },
            changes = slot.changes.filter(::shows),
        )
    }
}

/** Resolve the printed and full names together, leaving the original PDF cell intact. */
fun MappingRules?.lessonNames(lesson: PDFLesson, visibility: LessonVisibility): TimetableLessonNames {
    val name = lesson.className
    val names = this?.applying(lesson.names, name) ?: lesson.names
    if (!ArtElective.applies(name)) return names
    val printed = ArtElective.options(names.subject)
    val full = names.subjectFullName?.let { ArtElective.options(it) }
    val listed = printed ?: full ?: return names
    if (listed.size == 1) return names
    // The printed order (or the resolved list) determines which parallel teacher and room belong together.
    val legend = this?.electives.orEmpty()
    val options = listed.map { it.rawValue }.ifEmpty {
        legend.map { it.option }.ifEmpty { (full?.takeIf { it.size > 1 } ?: ArtElective.entries).map { it.rawValue } }
    }
    fun parts(value: String?) = value?.let { electiveParts(it) }?.takeIf { it.size == options.size }
    val teachers = parts(names.teacher)
    val rooms = parts(names.room)
    val fullTeachers = parts(names.teacherFullName)
    val fullRooms = parts(names.roomFullName)
    fun single(index: Int): TimetableLessonNames {
        val source = TimetableLessonNames(
            ArtElective.title(listOf(options[index])), teachers?.get(index) ?: names.teacher, rooms?.get(index) ?: names.room,
            teacherFullName = fullTeachers?.get(index) ?: names.teacherFullName.takeIf { teachers == null },
            roomFullName = fullRooms?.get(index) ?: names.roomFullName.takeIf { rooms == null },
        )
        val applied = this?.applying(source, name) ?: source
        // The room printed next to the option in the legend is certain, unlike an abbreviation shared with another room.
        val room = legend.find { it.option == options[index] }?.room?.takeIf { rooms != null } ?: return applied
        return applied.copy(roomFullName = room)
    }
    val index = visibility.artFor(name)?.let { options.indexOf(it.rawValue) } ?: -1
    if (index >= 0) return single(index)
    val resolved = options.indices.map(::single)
    return names.copy(
        subject = ArtElective.title(options),
        subjectFullName = null,
        teacherFullName = if (teachers == null) names.teacherFullName else resolved.joinToString("・") { it.detailTeacher },
        roomFullName = if (rooms == null) names.roomFullName else resolved.joinToString("・") { it.detailRoom },
    )
}

private fun electiveParts(value: String): List<String> = buildList {
    var start = 0
    var depth = 0
    value.forEachIndexed { index, character ->
        when (character) {
            '(', '（' -> depth++
            ')', '）' -> depth = maxOf(0, depth - 1)
            in "・･/／,，、" -> if (depth == 0) {
                add(value.substring(start, index).trim())
                start = index + 1
            }
        }
    }
    add(value.substring(start).trim())
}
