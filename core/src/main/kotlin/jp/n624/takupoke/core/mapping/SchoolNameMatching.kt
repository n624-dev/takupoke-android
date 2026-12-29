package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.pdf.PDFSchoolParser
import jp.n624.takupoke.core.syllabus.SyllabusLookup

internal object SchoolNameMatching {
    private val departments = listOf("CN", "ES", "IT")
    private val roman = mapOf("I" to "1", "II" to "2", "III" to "3", "IV" to "4", "V" to "5")
    private val letters = Regex("[A-Za-z]+")
    private val variants = "﨑嵜髙德濵濱邊邉齋齊澤".zip("崎崎高徳浜浜辺辺斎斉沢").toMap()

    fun departmentIDs(className: String, schoolYear: Int): Set<String> {
        val grade = SyllabusLookup.grade(className) ?: return emptySet()
        val entry = schoolYear - grade + 1
        if (className.startsWith("AI_")) return setOf(if (entry >= 2024) "38" else "27")
        val group = when {
            entry >= 2026 -> listOf("49", "50", "51")
            entry >= 2019 -> listOf("35", "36", "37")
            else -> listOf("17", "18", "19")
        }
        if (grade == 1) return group.toSet()
        return setOfNotNull(group.getOrNull(departments.indexOf(className.substringAfter('_'))))
    }

    // Only a complete run of Latin letters is a numeral. AI stays AI.
    fun key(value: String) = letters.replace(PDFSchoolParser.key(value).replace("・", "")) { roman[it.value] ?: it.value }

    private fun subsequence(short: String, full: String): Boolean {
        var index = 0
        for (character in full) {
            if (character == short[index]) index++
            if (index == short.length) return true
        }
        return false
    }

    data class Subject(val name: String) {
        val key = SchoolNameMatching.key(name)
        val numbered = key.any(Char::isDigit)
    }

    fun subject(short: String, names: Collection<Subject>, className: String, strict: Boolean = false): String? {
        var alias = key(short).removePrefix("留")
        if (alias.isEmpty()) return null
        fun only(found: List<Subject>) = found.minOfOrNull { it.name }?.takeIf { found.all { it.key == found.first().key } }
        var found = names.filter { it.key == alias }
        if (found.isEmpty() && className.startsWith("1_") && alias.length > 2 && alias.takeLast(2) in departments) {
            alias = alias.dropLast(2)
            found = names.filter { it.key == alias }
        }
        if (found.isNotEmpty()) return only(found)
        if (alias.length < 2) return null
        found = names.filter {
            it.numbered == alias.last().isDigit() && (!strict || it.key.firstOrNull() == alias.first()) && subsequence(alias, it.key)
        }
        if (found.isEmpty() && !strict && alias == "工学セミナー") found = names.filter { it.key.endsWith("セミナー") }
        return only(found)
    }

    private fun personKey(value: String) = buildString {
        for (ch in PDFSchoolParser.key(value)) if (ch != '.' && ch != '・') append(variants[ch] ?: ch)
    }

    data class Teacher(val name: String) {
        val key = personKey(name)
        private val parts = MappingRules.comparable(name).split('(')
        val writtenSurname = parts.first().takeWhile { !it.isWhitespace() }
        val surname = personKey(writtenSurname)
        val nicknames = parts.drop(1).map { personKey(it.substringBefore(')')) }
    }

    fun teacher(short: String, names: Collection<Teacher>): String? {
        val alias = personKey(short)
        if (alias.isEmpty()) return null
        val found = names.filter { it.surname == alias }
            .ifEmpty { names.filter { alias in it.nicknames } }
            .ifEmpty { names.filter { it.key.startsWith(alias) } }
        return found.minOfOrNull { it.name }?.takeIf { found.all { it.key == found.first().key } }
    }

    /** A separator belongs to the preceding member. Parentheses can contain lists of their own. */
    fun fields(source: String): List<Pair<String, String>> = buildList {
        var start = 0
        var depth = 0
        source.forEachIndexed { index, character ->
            when (character) {
                '(', '（' -> depth++
                ')', '）' -> depth = maxOf(0, depth - 1)
                in "・･/／,，、" -> if (depth == 0) {
                    add(source.substring(start, index) to character.toString())
                    start = index + 1
                }
            }
        }
        add(source.substring(start) to "")
    }

    fun parts(source: String) = fields(source).map { it.first.trim() }.filter(String::isNotEmpty)
}
