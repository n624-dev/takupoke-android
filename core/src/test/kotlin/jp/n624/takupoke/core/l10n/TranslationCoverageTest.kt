package jp.n624.takupoke.core.l10n

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Checks every `tr("...")` in the sources of both modules against the English tables. */
class TranslationCoverageTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "settings.gradle.kts").isFile }
    private val sourceRoots = listOf("core/src/main/kotlin", "app/src/main/java", "app/src/main/kotlin")
    private val tables = File(root, "core/src/main/resources/l10n")
    private val japaneseTable = table("ja")
    private val iosEnglish = table("en")
    private val areaTables = L10n.areas.associateWith { table("en-$it") }
    private val english = areaTables.values.fold(iosEnglish) { all, area -> all + area }

    private fun table(name: String): Map<String, JsonElement> =
        Json.parseToJsonElement(File(tables, "$name.json").readText()).jsonObject

    private fun sources(): List<File> = sourceRoots.map { File(root, it) }.filter { it.isDirectory }
        .flatMap { directory -> directory.walkTopDown().filter { it.extension == "kt" }.sorted().toList() }

    private fun place(file: File, line: Int) = "${file.relativeTo(root).invariantSeparatorsPath}:$line"

    private fun calls(): List<Pair<String, TrCall>> =
        sources().flatMap { file -> trCalls(file.readText()).map { place(file, it.line) to it } }

    private fun report(problems: List<String>) =
        assertTrue(problems.isEmpty(), problems.joinToString("\n", prefix = "\n") { "error: $it" })

    @Test fun everyDisplayedKeyHasAnEnglishText() = report(
        calls().flatMap { (place, call) ->
            call.keys.filter { needsTranslation(it) && it !in english }.map { "$place no English text for \"$it\"" }
        }
    )

    /** Values of the events data, compared with the server's answer and never shown as keys. */
    private val schoolData = setOf(
        "曜日振替", "行事（授業なし）", "行事（授業あり）", "行事", "行事（時間割変更）", "テスト", "テスト返却", "行事メモ",
        "曜日授業", "月火水木金",
    )

    /** `enum class Kind(private val key: String) { a("...") }` with `tr(key)`: the key stands elsewhere in the file. */
    @Test fun keysPassedInVariablesHaveAnEnglishText() = report(
        sources().flatMap { file ->
            val source = file.readText()
            if (trCalls(source).none { it.keys.isEmpty() }) return@flatMap emptyList()
            literals(source).filter { (_, text) -> text.isNotBlank() && hasJapanese(text) && text !in english && text !in schoolData }
                .map { (line, text) -> "${place(file, line)} no English text for \"$text\"" }
        }
    )

    @Test fun everyKeyIsAConstant() = report(
        calls().filter { (_, call) -> call.hasTemplate }.map { (place, _) -> "$place insert values with %@ / %lld, not \$" }
    )

    @Test fun everyCallPassesTheArgumentsOfItsText() = report(
        calls().flatMap { (place, call) ->
            val count = call.argumentCount ?: return@flatMap emptyList()
            call.keys.map { it to (placeholders(japanese(it)).keys.maxOrNull() ?: 0) }
                .filter { (_, expected) -> expected != count }
                .map { (key, expected) -> "$place passes $count arguments, \"$key\" needs $expected" }
        }
    )

    @Test fun translationsUseTheSamePlaceholders() = report(
        english.flatMap { (key, entry) -> placeholderProblems(key, entry) } +
            japaneseTable.flatMap { (key, entry) -> placeholderProblems(key, entry, ownText = true) }
    )

    @Test fun androidTextsDoNotReplaceOtherTexts() = report(
        areaTables.flatMap { (area, table) ->
            table.filter { (key, value) ->
                (key in iosEnglish && iosEnglish[key] != value) ||
                    areaTables.any { (other, values) -> other != area && key in values && values[key] != value }
            }.map { (key, _) -> "en-$area.json gives another text for \"$key\"" }
        }
    )

    @Test fun displayedTextsNameNoAppleOnlyFeatures() {
        val apple = Regex("iOS|iPhone|iPad|AltStore|Safari|Liquid Glass|VoiceOver|App Store|Appの|「ファイル」で")
        report(calls().flatMap { (place, call) ->
            call.keys.filter { apple.containsMatchIn(japanese(it)) || apple.containsMatchIn(english[it].toString()) }
                .map { "$place needs an Android wording: \"$it\"" }
        })
    }

    @Test fun callsAreFoundInKotlinSource() {
        val source = """
            // tr("コメント")
            /* tr("コメント") */
            val a = tr("架空%@", name(1, 2)); val b = str("対象外")
            val c = tr(if (ok) "架空A" else "架空\"B\"")
            val d = tr("架空${'$'}name", *values)
            val e = "文字列 tr(架空)"
            val f = tr("架空C",
                { x, y -> x + y },
            )
        """.trimIndent()
        val calls = trCalls(source)
        assertEquals(listOf(listOf("架空%@"), listOf("架空A", "架空\"B\""), listOf("架空\$name"), listOf("架空C")), calls.map { it.keys })
        assertEquals(listOf(1, 0, null, 1), calls.map { it.argumentCount })
        assertEquals(listOf(false, false, true, false), calls.map { it.hasTemplate })
        assertEquals(listOf(3, 4, 5, 7), calls.map { it.line })
    }

    private fun japanese(key: String) = (japaneseTable[key] as? JsonPrimitive)?.content ?: key

    private fun needsTranslation(key: String) =
        hasJapanese(japanese(key)) || Regex("[a-z]\\w*(\\.\\w+)+( %\\S+)*").matches(key)

    private fun placeholderProblems(key: String, entry: JsonElement, ownText: Boolean = false): List<String> {
        val expected = placeholders(if (ownText) key else japanese(key))
        // Identifier keys carry no placeholders of their own.
        if (ownText && !hasJapanese(key)) return emptyList()
        return variants(entry).mapNotNull { (form, actual) ->
            // "1 item" may leave its number out.
            val matches = if (form == "one") expected.filterValues { it != "number" } == actual.filterValues { it != "number" }
            else expected == actual
            if (matches) null else "\"$key\" and its text ($form) use different placeholders: $expected, $actual"
        }
    }

    private fun variants(entry: JsonElement): List<Pair<String, Map<Int, String>>> {
        if (entry is JsonPrimitive) return listOf("text" to placeholders(entry.content))
        val forms = entry.jsonObject
        val parts = forms["parts"]?.jsonObject
            ?: return forms.map { (form, text) -> form to placeholders(text.jsonPrimitive.content) }
        val value = forms.getValue("value").jsonPrimitive.content
        val named = Regex("%(?:\\d+\\$)?#@(\\w+)@").findAll(value).associate {
            parts.getValue(it.groupValues[1]).jsonObject.getValue("arg").jsonPrimitive.int to "number"
        }
        return listOf("text" to placeholders(value) + named)
    }
}

private fun hasJapanese(text: String) = text.any {
    it in '\u3040'..'\u30ff' || it in '\u3400'..'\u9fff' || it in '\u3000'..'\u303f' || it in '\uff01'..'\uffef'
}

/** Argument position to kind; plain placeholders count up as in [L10n]. */
private fun placeholders(text: String): Map<Int, String> {
    var next = 0
    return Regex("%(?:(\\d+)\\$)?(@|lld|ld|d|%)").findAll(text).filter { it.groupValues[2] != "%" }.associate {
        val position = it.groupValues[1].toIntOrNull() ?: ++next
        position to if (it.groupValues[2] == "@") "text" else "number"
    }
}

/** [argumentCount] is null when a spread argument hides it. */
private data class TrCall(val line: Int, val keys: List<String>, val argumentCount: Int?, val hasTemplate: Boolean)

private fun trCalls(source: String): List<TrCall> {
    val found = mutableListOf<TrCall>()
    var at = 0
    while (at < source.length) {
        val next = skipToken(source, at)
        if (next > at) { at = next; continue }
        val starts = source.startsWith("tr(", at) && (at == 0 || !(source[at - 1].isJavaIdentifierPart() || source[at - 1] == '.'))
        // The declaration `fun tr(` is not a call.
        if (starts && !source.substring(0, at).endsWith("fun ")) found += readCall(source, at)
        at++
    }
    return found
}

/** Every constant string with its line. */
private fun literals(source: String): List<Pair<Int, String>> {
    val found = mutableListOf<Pair<Int, String>>()
    var at = 0
    while (at < source.length) {
        val next = skipToken(source, at)
        if (next > at && source[at] == '"') {
            val (text, dynamic) = literal(source.substring(at, next))
            if (!dynamic) found += source.substring(0, at).count { it == '\n' } + 1 to text
        }
        at = maxOf(next, at + 1)
    }
    return found
}

private fun readCall(source: String, start: Int): TrCall {
    val keys = mutableListOf<String>()
    var template = false
    var spread = false
    var arguments = 0
    var hasText = false
    var depth = 0
    var at = start + 3
    while (at < source.length) {
        val next = skipToken(source, at)
        if (next > at) {
            if (source[at] == '"') {
                hasText = true
                if (arguments == 0) {
                    val (text, dynamic) = literal(source.substring(at, next))
                    keys += text
                    template = template || dynamic
                }
            }
            at = next
            continue
        }
        val char = source[at]
        when {
            char in "([{" -> depth++
            char in ")]}" && depth == 0 -> break
            char in ")]}" -> depth--
            char == ',' && depth == 0 -> { arguments++; hasText = false; at++; continue }
            char == '*' && depth == 0 && !hasText -> spread = true
        }
        if (!char.isWhitespace()) hasText = true
        at++
    }
    // A trailing comma adds no argument.
    val count = if (hasText) arguments else arguments - 1
    return TrCall(source.substring(0, start).count { it == '\n' } + 1, keys, count.takeUnless { spread }, template)
}

/** The end of a comment, string or character literal at [at], or [at] itself. */
private fun skipToken(source: String, at: Int): Int {
    fun after(end: String, from: Int) = source.indexOf(end, from).let { if (it < 0) source.length else it + end.length }
    return when {
        source.startsWith("//", at) -> source.indexOf('\n', at).let { if (it < 0) source.length else it }
        source.startsWith("/*", at) -> after("*/", at + 2)
        source.startsWith("\"\"\"", at) -> after("\"\"\"", at + 3)
        source[at] == '"' -> stringEnd(source, at)
        source[at] == '\'' -> if (source.getOrNull(at + 1) == '\\') after("'", at + 3) else after("'", at + 2)
        else -> at
    }
}

private fun stringEnd(source: String, start: Int): Int {
    var at = start + 1
    while (at < source.length && source[at] != '"') {
        when {
            source[at] == '\\' -> at += 2
            source.startsWith("\${", at) -> {
                var depth = 1
                at += 2
                while (at < source.length && depth > 0) {
                    val next = skipToken(source, at)
                    if (next > at) { at = next; continue }
                    if (source[at] == '{') depth++ else if (source[at] == '}') depth--
                    at++
                }
            }
            else -> at++
        }
    }
    return minOf(at + 1, source.length)
}

private fun literal(token: String): Pair<String, Boolean> {
    val raw = token.startsWith("\"\"\"")
    val body = if (raw) token.removeSurrounding("\"\"\"") else token.substring(1, token.length - 1)
    val dynamic = Regex("(?<!\\\\)\\$[{A-Za-z_]").containsMatchIn(body)
    if (raw) return body to dynamic
    val text = Regex("\\\\(u[0-9a-fA-F]{4}|.)").replace(body) { match ->
        val escape = match.groupValues[1]
        when {
            escape.length == 5 -> escape.drop(1).toInt(16).toChar().toString()
            escape == "n" -> "\n"
            escape == "t" -> "\t"
            escape == "r" -> "\r"
            escape == "b" -> "\b"
            else -> escape
        }
    }
    return text to dynamic
}
