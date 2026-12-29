package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.mapping.SchoolNameMatching.Subject
import jp.n624.takupoke.core.mapping.SchoolNameMatching.Teacher
import jp.n624.takupoke.core.mapping.SchoolNameMatching.parts
import jp.n624.takupoke.core.notifications.sha256
import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.pdf.RoomLegend
import jp.n624.takupoke.core.syllabus.SyllabusData
import jp.n624.takupoke.core.syllabus.SyllabusLookup
import jp.n624.takupoke.core.timetable.ArtElective
import jp.n624.takupoke.core.timetable.TimetableSchedule
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Derived from the analyses and syllabus. Only the printed data is saved. */
data class SchoolNames(val rules: MappingRules) {
    data class Lesson(val className: String, val subject: String, val teacher: String = "", val room: String = "")
    data class ChangeField(
        val className: String, val text: String, val isRoomChange: Boolean = false, val teacher: String = "",
    )
    data class Input(
        val schoolYear: Int,
        val weekly: List<Lesson> = emptyList(),
        val weeklyLegend: RoomLegend? = null,
        val exam: List<Lesson> = emptyList(),
        val examLegend: RoomLegend? = null,
        val returned: List<Lesson> = emptyList(),
        val returnLegend: RoomLegend? = null,
        val changes: List<ChangeField> = emptyList(),
        val changeTeachers: List<String> = emptyList(),
        val changeRooms: List<String> = emptyList(),
        val syllabus: SyllabusData? = null,
    )

    constructor(input: Input, check: () -> Unit = {}) : this(Builder(input, check).build())

    val revision = sha256(Json.encodeToString(rules).encodeToByteArray())
    val visibilityRevision = sha256(Json.encodeToString(rules.subjects.filter { it.internationalStudent == true }).encodeToByteArray())

    private class Rooms(vararg sources: RoomLegend?) {
        private val named = mutableMapOf<String, MutableSet<String>>()
        private val options = sources.filterNotNull().firstOrNull { it.electives.isNotEmpty() }?.electives.orEmpty()

        init {
            for (source in sources.filterNotNull()) {
                val earlier = named.keys.toSet()
                for (room in source.rooms) {
                    val keys = listOfNotNull(room.alias, room.name).map(PDFSchoolParser::key)
                    if (keys.none { it in earlier }) {
                        for (key in keys) named.getOrPut(key) { mutableSetOf() }.add(room.fullName)
                    }
                }
            }
        }

        fun entries() = named.mapNotNull { (key, names) -> names.singleOrNull()?.let { key to it } }.toMap().toMutableMap()

        private fun single(token: String): String? {
            val key = PDFSchoolParser.key(token)
            named[key]?.let { return it.singleOrNull() }
            if (key.length < 2 || key.last().isDigit()) return null
            return named.filterKeys { it.startsWith(key) }.values.flatten().distinct().singleOrNull()
        }

        fun add(source: String, rules: MutableMap<String, String>, knownOnly: Boolean = false) {
            if (source.isBlank()) return
            val fields = SchoolNameMatching.fields(source)
            var resolved = false
            val result = fields.mapIndexed { index, (value, separator) ->
                val token = value.trim()
                val option = options.getOrNull(index)
                val name = when {
                    token.isEmpty() -> null
                    fields.size > 1 && fields.size == options.size && option != null &&
                        PDFSchoolParser.key(token) !in named && (option.option.startsWith(token) || option.room.startsWith(token)) -> option.room
                    else -> single(token)
                }
                if (name == null) value + separator else {
                    resolved = true
                    value.takeWhile(Char::isWhitespace) + name + value.takeLastWhile(Char::isWhitespace) + separator
                }
            }.joinToString("")
            if (resolved || !knownOnly) rules[source] = result
        }
    }

    private class Builder(val input: Input, val check: () -> Unit) {
        private val lessons = (input.weekly + input.exam + input.returned).toSet()
        private val subjects = mutableMapOf<String, MutableSet<Subject>>()
        private val teachers = mutableMapOf<String, MutableMap<String, MutableSet<Teacher>>>()
        private val spellings = mutableSetOf<String>()
        private val aliases = mutableMapOf<String, MutableMap<String, String>>()
        private val weekly = Rooms(input.weeklyLegend, input.returnLegend, input.examLegend)
        private val rooms = weekly.entries()
        private val returned = mutableMapOf<String, String>()

        init {
            val classes = (lessons.map { it.className } + input.changes.map { it.className }).toSet()
            val ids = classes.associateWith { SchoolNameMatching.departmentIDs(it, input.schoolYear) }
            for (department in input.syllabus?.departments.orEmpty()) {
                if (department.openingYear != input.schoolYear) continue
                val eligible = classes.filter { department.departmentId in ids.getValue(it) }
                for (subject in department.subjects) {
                    check()
                    val staff = subject.teachers.map(::Teacher)
                    // School-wide spellings confirm suffixes only. They never supply a full name.
                    for (teacher in staff) spellings += listOf(teacher.writtenSurname, teacher.name)
                    for (cls in eligible) {
                        if (SyllabusLookup.grade(cls) !in subject.grades) continue
                        subjects.getOrPut(cls) { mutableSetOf() }.add(Subject(subject.name))
                        teachers.getOrPut(cls) { mutableMapOf() }
                            .getOrPut(MappingRules.comparable(subject.name)) { mutableSetOf() }.addAll(staff)
                    }
                }
            }
        }

        private fun match(cls: String, value: String, strict: Boolean = true) =
            SchoolNameMatching.subject(value, subjects[cls].orEmpty(), cls, strict)

        private fun teacher(cls: String, full: String, token: String) =
            SchoolNameMatching.teacher(token, teachers[cls]?.get(MappingRules.comparable(full)).orEmpty())

        fun build(): MappingRules {
            val returnRooms = Rooms(input.returnLegend, input.weeklyLegend, input.examLegend)
            for (lesson in lessons) {
                check()
                aliases.getOrPut(lesson.className) { mutableMapOf() }.getOrPut(lesson.subject) {
                    match(lesson.className, lesson.subject, strict = false) ?: lesson.subject
                }
            }
            for (value in lessons.map { it.teacher } + input.changeTeachers) spellings += parts(value)
            for (value in ((input.weekly + input.exam).map { it.room } + input.changeRooms).toSet()) weekly.add(value, rooms)
            for (value in input.returned.map { it.room }.toSet()) returnRooms.add(value, returned)
            // A change can also mention a return-only spelling. Resolve it in weekly order so a
            // conflicting or ambiguous weekly entry is never replaced by the return timetable.
            for (alias in returned.keys) if (alias !in rooms) weekly.add(alias, rooms)

            val initial = rules(lessons)
            if (input.changes.isEmpty()) return initial
            val fields = input.changes.toSet().mapNotNull { field ->
                check()
                val cls = field.className
                val names = if (field.isRoomChange) {
                    initial.separatingRoomChange(field.text, cls, input.schoolYear)
                } else {
                    initial.separatingChangeField(field.text, cls, input.schoolYear)
                }
                if (names.subject.isEmpty()) return@mapNotNull null
                // A prefix seen only in a correction must belong to the subject preceding it.
                val tail = suffix(names.subject)
                if (!field.isRoomChange && names.teacher.isEmpty() && tail != null && tail.subject.isNotEmpty() &&
                    match(cls, names.subject) == null) {
                    val full = match(cls, tail.subject)
                    val members = SchoolNameMatching.fields(tail.token)
                    if (full != null && members.all { teacher(cls, full, it.first) != null }) {
                        return@mapNotNull Lesson(cls, tail.subject, tail.token, names.room)
                    }
                }
                Lesson(cls, names.subject, field.teacher.ifEmpty { names.teacher }, names.room)
            }.toSet()
            // Only file lessons supply known aliases. One correction must not decide another by row order.
            val printed = aliases.mapValues { (_, own) ->
                own.entries.groupBy({ SchoolNameMatching.key(it.key) }, { it.value })
            }
            for (field in fields) {
                check()
                val own = aliases.getOrPut(field.className) { mutableMapOf() }
                if (field.subject !in own) {
                    val key = SchoolNameMatching.key(field.subject)
                    val known = printed[field.className]?.get(key)?.distinct()?.singleOrNull()
                    (known ?: match(field.className, field.subject))?.let { own[field.subject] = it }
                }
                spellings += parts(field.teacher)
                if (field.room !in rooms) weekly.add(field.room, rooms, knownOnly = true)
            }
            return rules(lessons + fields)
        }

        private fun rules(rows: Set<Lesson>): MappingRules {
            val contexts = mutableSetOf<TeacherContextRule>()
            fun add(cls: String, subject: String, token: String) {
                val full = teacher(cls, subject, token) ?: return
                contexts += TeacherContextRule(token, full, MappingRules.comparable(subject), cls, input.schoolYear)
            }
            for ((cls, own) in teachers) for ((subject, staff) in own) {
                check()
                for (member in staff) add(cls, subject, member.writtenSurname)
            }
            for (lesson in rows) {
                check()
                val subject = aliases[lesson.className]?.get(lesson.subject) ?: continue
                val printed = parts(lesson.teacher)
                for (part in printed) add(lesson.className, subject, part)
                // A plain art cell lists one teacher per option, whose full name is in the syllabus of that option.
                if (ArtElective.options(lesson.subject)?.isEmpty() == true) {
                    val options = input.weeklyLegend?.electives.orEmpty().map { it.option }.ifEmpty { ArtElective.entries.map { it.rawValue } }
                    if (options.size == printed.size) {
                        for ((part, option) in printed.zip(options)) add(lesson.className, ArtElective.title(listOf(option)), part)
                    }
                }
            }
            val subjectRules = mutableListOf<MappingRule>()
            for (cls in (subjects.keys + aliases.keys).sorted()) {
                val own = aliases[cls].orEmpty()
                val international = mutableSetOf<String>()
                val ordinary = mutableSetOf<String>()
                for ((alias, full) in own.toSortedMap()) {
                    val abroad = TimetableSchedule.isInternationalStudentSubject(alias)
                    if (abroad) international += full else ordinary += full
                    subjectRules += MappingRule(alias, full, listOf(cls), true.takeIf { abroad })
                }
                for (name in subjects[cls].orEmpty().map { it.name }.sorted()) {
                    if (name !in own && (name in ordinary || name !in international)) subjectRules += MappingRule(name, name, listOf(cls))
                }
            }
            fun list(values: Map<String, String>) = values.toSortedMap().map { (alias, full) -> MappingRule(alias, full) }
            return MappingRules(
                subjectRules, list(spellings.filter(String::isNotEmpty).associateWith { it }), list(rooms),
                contexts.sortedWith(compareBy({ it.className }, { it.subject }, { it.alias })),
                list(returned.filter { rooms[it.key] != it.value }), input.schoolYear, input.weeklyLegend?.electives.orEmpty(),
            )
        }
    }
}
