package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.mapping.MappingRules.MetadataKind
import jp.n624.takupoke.core.special.TimetableLessonNames
import java.time.LocalDate

internal val ScheduleChange.schoolYear: Int?
    get() = runCatching { LocalDate.parse(changeDate) }.getOrNull()?.schoolYear

private class Suffix(val subject: String, val token: String)

/** The last parenthesis of a field, full- or half-width: 「架空科目A（架空教員A）」 → (架空科目A, 架空教員A). */
private fun suffix(value: String): Suffix? {
    val closing = value.lastOrNull()
    val opening = when (closing) {
        ')' -> '('
        '）' -> '（'
        else -> return null
    }
    var depth = 0
    for (index in value.indices.reversed()) {
        if (value[index] == closing) {
            depth += 1
        } else if (value[index] == opening) {
            depth -= 1
            if (depth == 0) return Suffix(value.substring(0, index).trim(), value.substring(index + 1, value.lastIndex).trim())
        }
    }
    return null
}

private fun colonIndex(value: String): Int = value.indexOfFirst { it == '：' || it == ':' }

/**
 * The caller passes only the field text. The 教室変更 colon form 「架空科目A：架空教室B」 is read as such;
 * a parenthesis is left to [separatingChangeField], which confirms it with the name data.
 */
fun MappingRules.isInternationalStudentChangeField(source: String, className: String, schoolYear: Int?): Boolean {
    val lesson = if (colonIndex(source) >= 0) {
        separatingRoomChange(source, className, schoolYear)
    } else {
        separatingChangeField(source, className, schoolYear)
    }
    return isInternationalStudentSubject(lesson.subject, className)
}

private fun MappingRules.presenting(names: TimetableLessonNames, className: String, schoolYear: Int?): TimetableLessonNames {
    val standard = applying(names, className)
    val teacher = metadataName(names.teacher, MetadataKind.teacher) {
        contextualTeacher(it, names.subject, className, schoolYear)
    }
    return standard.copy(teacherFullName = teacher ?: standard.teacherFullName)
}

/**
 * A 教室変更 row writes the new room in 「科目（担当教員）」, in one of two forms: 「架空科目A：架空教室B」
 * (no teacher), or 「架空科目A（架空教員A）（架空教室B）」, where the last parenthesis is the room and the one
 * before it the teacher. With a single parenthesis the name data decides; a token that is not a known
 * teacher is the room.
 */
fun MappingRules.separatingRoomChange(source: String, className: String? = null, schoolYear: Int? = null): TimetableLessonNames {
    val value = source.trim()
    val colon = colonIndex(value)
    if (colon >= 0) {
        val lesson = separatingChangeField(value.substring(0, colon), className, schoolYear)
        return TimetableLessonNames(lesson.subject, lesson.teacher, value.substring(colon + 1).trim())
    }
    val last = suffix(value) ?: return TimetableLessonNames(value)
    suffix(last.subject)?.let { return TimetableLessonNames(it.subject, it.token, last.token) }
    val isTeacher = confirmsMetadata(last.token, MetadataKind.teacher) { alias ->
        className?.let { contextualTeacher(alias, last.subject, it, schoolYear) }
    }
    return if (isTeacher && !confirmsMetadata(last.token, MetadataKind.room)) {
        TimetableLessonNames(last.subject, teacher = last.token)
    } else {
        TimetableLessonNames(last.subject, room = last.token)
    }
}

/**
 * Split only trailing metadata confirmed by the installed mapping. A subject component such as
 * 「架空科目X（分野A）」 remains part of the subject.
 */
fun MappingRules.separatingChangeField(source: String, className: String? = null, schoolYear: Int? = null): TimetableLessonNames {
    var remaining = source.trim()
    var teacher = ""
    var room = ""
    while (true) {
        val tail = suffix(remaining) ?: break
        val isTeacher = confirmsMetadata(tail.token, MetadataKind.teacher) { alias ->
            className?.let { contextualTeacher(alias, contextualSubject(tail.subject, it, schoolYear), it, schoolYear) }
        }
        val isRoom = confirmsMetadata(tail.token, MetadataKind.room)
        if (isTeacher == isRoom) break
        if (isTeacher) {
            if (teacher.isNotEmpty()) break
            teacher = tail.token
        } else {
            if (room.isNotEmpty()) break
            room = tail.token
        }
        remaining = tail.subject
    }
    return TimetableLessonNames(remaining, teacher, room)
}

/** The subject in front of a confirmed room, when only that part is a known subject. */
private fun MappingRules.contextualSubject(subject: String, className: String, schoolYear: Int?): String {
    if (canonicalSubject(subject, className) != null) return subject
    val tail = suffix(subject) ?: return subject
    val isTeacher = confirmsMetadata(tail.token, MetadataKind.teacher) {
        contextualTeacher(it, tail.subject, className, schoolYear)
    }
    val isSubject = canonicalSubject(tail.subject, className) != null
    return if (confirmsMetadata(tail.token, MetadataKind.room) && !isTeacher && isSubject) tail.subject else subject
}

fun MappingRules.presenting(change: ScheduleChange): ChangePresentation {
    val className = change.displayClassName
    val year = change.schoolYear
    val inline = if (change.isRoomChange) {
        separatingRoomChange(change.afterSubject, className, year)
    } else {
        separatingChangeField(change.afterSubject, className, year)
    }
    fun conflict(explicit: String, found: String) = explicit.isNotEmpty() && found.isNotEmpty() && explicit != found
    // A rare disagreement between two explicit source fields is left in source form;
    // the app must not silently discard either value.
    val after = if (conflict(change.teacher, inline.teacher) || conflict(change.room, inline.room)) {
        TimetableLessonNames(change.afterSubject, change.teacher, change.room)
    } else {
        TimetableLessonNames(inline.subject, change.teacher.ifEmpty { inline.teacher }, change.room.ifEmpty { inline.room })
    }
    return ChangePresentation(
        before = presenting(separatingChangeField(change.beforeSubject, className, year), className, year),
        after = presenting(after, className, year),
    )
}
