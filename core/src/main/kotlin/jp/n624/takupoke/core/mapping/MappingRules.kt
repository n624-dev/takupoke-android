package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.changes.ScheduleChange
import jp.n624.takupoke.core.pdf.PDFLesson
import jp.n624.takupoke.core.pdf.RoomLegend
import jp.n624.takupoke.core.special.SpecialScheduleKind
import jp.n624.takupoke.core.special.TimetableLessonNames
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.text.Normalizer

/** Name data. Indexes are rebuilt from the rules. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class MappingRules(
    val subjects: List<MappingRule>,
    val teachers: List<MappingRule>,
    val rooms: List<MappingRule>,
    @EncodeDefault val teacherContexts: List<TeacherContextRule> = emptyList(),
    val returnRooms: List<MappingRule> = emptyList(),
    val schoolYear: Int? = null,
    val electives: List<RoomLegend.Elective> = emptyList(),
) {
    enum class MetadataKind { teacher, room }

    private class SubjectMatch(val rule: MappingRule, val direct: Boolean, val canonicalName: String)

    private data class TeacherContextKey(val alias: String, val subject: String, val className: String, val schoolYear: Int)

    private class AliasIndex(rules: List<MappingRule>) {
        private val rules = rules.groupBy { comparable(it.alias) }

        fun match(alias: String, className: String?): String? {
            if (alias.isEmpty()) return null
            val eligible = rules[comparable(alias)].orEmpty().filter { it.appliesTo(className) }
            val preferred = eligible.filter { it.classes != null }.ifEmpty { eligible }
            return uniqueName(preferred.filter { same(it.alias, alias) }.ifEmpty { preferred }.map { it.fullName })
        }
    }

    init {
        if (subjects.size + teachers.size + rooms.size + teacherContexts.size + returnRooms.size > MAXIMUM_RULE_COUNT) {
            throw MappingError.InvalidPackage()
        }
    }

    @Transient private val subjectsByAlias = AliasIndex(subjects)

    @Transient private val teachersByAlias = AliasIndex(teachers)

    @Transient private val returnRoomsByAlias = AliasIndex(returnRooms)

    @Transient private val roomsByAlias = AliasIndex(rooms)

    @Transient private val subjectIndex: Map<String, List<SubjectMatch>> = buildMap<String, MutableList<SubjectMatch>> {
        for (rule in subjects) {
            val alias = comparable(rule.alias)
            val canonicalName = comparable(rule.fullName)
            val direct = setOf(alias, canonicalName)
            for (key in direct) getOrPut(key) { mutableListOf() } += SubjectMatch(rule, true, canonicalName)
            if (rule.internationalStudent == true && alias.startsWith(INTERNATIONAL_PREFIX)) {
                val short = alias.removePrefix(INTERNATIONAL_PREFIX)
                if (short !in direct) getOrPut(short) { mutableListOf() } += SubjectMatch(rule, false, canonicalName)
            }
        }
    }

    @Transient private val teacherContextIndex = teacherContexts.groupBy {
        TeacherContextKey(comparable(it.alias), comparable(it.subject), it.className, it.schoolYear)
    }

    fun applying(
        names: TimetableLessonNames, className: String, special: SpecialScheduleKind? = null, year: Int? = schoolYear,
    ): TimetableLessonNames = names.copy(
        subjectFullName = subjectsByAlias.match(names.subject, className) ?: names.subjectFullName,
        teacherFullName = metadataName(names.teacher, MetadataKind.teacher) {
            contextualTeacher(it, names.subject, className, year)
        } ?: names.teacherFullName,
        roomFullName = (if (special == SpecialScheduleKind.examReturn) returnRoomsByAlias.match(names.room, null) else null)
            ?: metadataName(names.room, MetadataKind.room) ?: names.roomFullName,
    )

    /**
     * Scope precedes spelling, as with ordinary mapping. Within that scope, direct source spelling
     * wins over width matches and an omitted 留 prefix.
     */
    private fun subjectCandidates(source: String, className: String): List<SubjectMatch> {
        val text = comparable(source)
        if (text.isEmpty()) return emptyList()
        val candidates = subjectIndex[text].orEmpty().filter { it.rule.appliesTo(className) }
        val scoped = candidates.filter { it.rule.classes != null }.ifEmpty { candidates }
        return scoped.filter { same(it.rule.alias, source) || same(it.rule.fullName, source) }
            .ifEmpty { scoped.filter { it.direct } }
            .ifEmpty { scoped }
    }

    /** Resolve a class-specific canonical subject without changing source text. */
    fun canonicalSubject(source: String, className: String): String? =
        subjectCandidates(source, className).map { it.canonicalName }.distinct().singleOrNull()

    fun shortSubject(change: ScheduleChange, lessons: List<PDFLesson>): String? {
        val year = change.schoolYear
        val className = change.displayClassName
        val source = if (change.isRoomChange) {
            separatingRoomChange(change.afterSubject, className, year)
        } else {
            separatingChangeField(change.afterSubject, className, year)
        }
        val canonical = canonicalSubject(source.subject, className) ?: return null
        return uniqueName(
            lessons.filter { it.className == className && canonicalSubject(it.names.subject, className) == canonical }
                .map { it.names.cellSubject },
        )
    }

    fun isInternationalStudentSubject(alias: String, className: String): Boolean {
        val candidates = subjectCandidates(alias, className)
        return candidates.isNotEmpty() && candidates.all { it.rule.internationalStudent == true }
    }

    fun contextualTeacher(alias: String, subject: String, className: String, schoolYear: Int?): String? {
        val canonical = canonicalSubject(subject, className) ?: return null
        val key = TeacherContextKey(comparable(alias), canonical, className, schoolYear ?: return null)
        val candidates = teacherContextIndex[key] ?: return null
        return uniqueName(candidates.filter { same(it.alias, alias) }.ifEmpty { candidates }.map { it.fullName })
    }

    /** Keeps the source separators and unregistered names. Whole-field aliases precede splitting a list of names. */
    fun metadataName(source: String, kind: MetadataKind, contextual: (String) -> String? = { null }): String? {
        val fields = SchoolNameMatching.fields(source)
        // Locally observed teacher spellings only confirm a suffix. Resolve each member in its own lesson.
        if (kind != MetadataKind.teacher || schoolYear == null || fields.size == 1) {
            resolve(source, kind, contextual)?.let { return it }
        }
        if (fields.size < 2) return null
        var resolved = false
        val result = fields.joinToString("") { (value, separator) ->
            val name = resolve(value, kind, contextual) ?: return@joinToString value + separator
            resolved = true
            value.takeWhile { it.isWhitespace() } + name + value.takeLastWhile { it.isWhitespace() } + separator
        }
        return result.takeIf { resolved }
    }

    /**
     * Used only to identify a trailing XLSX field. Every nonempty member must be known before
     * treating a subject suffix as teacher/room data.
     */
    fun confirmsMetadata(source: String, kind: MetadataKind, contextual: (String) -> String? = { null }): Boolean {
        if (resolve(source, kind, contextual) != null) return true
        val fields = SchoolNameMatching.fields(source)
        return fields.size > 1 && fields.all { (value, _) -> resolve(value, kind, contextual) != null }
    }

    private fun resolve(value: String, kind: MetadataKind, contextual: (String) -> String?): String? {
        val index = if (kind == MetadataKind.teacher) teachersByAlias else roomsByAlias
        contextual(value.trim())?.let { return it }
        val match = index.match(value, className = null) ?: return null
        return if (kind == MetadataKind.teacher && schoolYear != null) value.trim() else match
    }

    companion object {
        const val MAXIMUM_RULE_COUNT = 10_000
        internal const val INTERNATIONAL_PREFIX = "留 "

        /** No name data: used to read a 教室変更 row before names are ready. */
        val empty = MappingRules(emptyList(), emptyList(), emptyList())

        fun comparable(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()

        /** Swift compares strings by canonical equivalence. */
        internal fun canonical(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

        private fun same(first: String, second: String): Boolean = first == second || canonical(first) == canonical(second)

        private fun uniqueName(names: List<String>): String? = names.distinctBy(::canonical).singleOrNull()

        private fun MappingRule.appliesTo(className: String?): Boolean =
            classes == null || (className != null && className in classes)
    }
}
