package jp.n624.takupoke.core.links

import java.text.Normalizer
import java.util.Locale

object LinkSearch {
    data class Hit(val item: LinkItem, val category: String) {
        val id get() = item.id
    }

    /** Search terms prepared once per saved list. `check` may throw to stop the work. */
    class Index(categories: List<LinkCategory>, check: () -> Unit = {}) {
        private class Entry(val hit: Hit, val terms: List<String>)

        private val entries = categories.flatMap { category ->
            category.buttons.filter { it.visible }.map { item ->
                check()
                Entry(Hit(item, category.label), prepareTerms(item.searchTerms))
            }
        }

        fun search(normalizedQuery: String, excluding: Set<String>, check: () -> Unit = {}): List<Hit> {
            if (normalizedQuery.isEmpty()) return emptyList()
            return entries.filter { it.hit.id !in excluding }
                .map { entry ->
                    check()
                    entry.hit to score(entry.terms, normalizedQuery)
                }
                .filter { it.second >= 0 }
                .sortedByDescending { it.second } // stable: equal scores keep the list order
                .map { it.first }
        }
    }

    private val kana: Map<String, String> = listOf(
        "あ:a い:i う:u え:e お:o か:ka き:ki く:ku け:ke こ:ko さ:sa し:shi す:su せ:se そ:so",
        "た:ta ち:chi つ:tsu て:te と:to な:na に:ni ぬ:nu ね:ne の:no は:ha ひ:hi ふ:fu へ:he ほ:ho",
        "ま:ma み:mi む:mu め:me も:mo や:ya ゆ:yu よ:yo ら:ra り:ri る:ru れ:re ろ:ro わ:wa を:o ん:n",
        "が:ga ぎ:gi ぐ:gu げ:ge ご:go ざ:za じ:ji ず:zu ぜ:ze ぞ:zo だ:da ぢ:ji づ:zu で:de ど:do",
        "ば:ba び:bi ぶ:bu べ:be ぼ:bo ぱ:pa ぴ:pi ぷ:pu ぺ:pe ぽ:po ぁ:a ぃ:i ぅ:u ぇ:e ぉ:o ゔ:vu",
        "きゃ:kya きゅ:kyu きょ:kyo しゃ:sha しゅ:shu しょ:sho ちゃ:cha ちゅ:chu ちょ:cho",
        "にゃ:nya にゅ:nyu にょ:nyo ひゃ:hya ひゅ:hyu ひょ:hyo みゃ:mya みゅ:myu みょ:myo",
        "りゃ:rya りゅ:ryu りょ:ryo ぎゃ:gya ぎゅ:gyu ぎょ:gyo じゃ:ja じゅ:ju じょ:jo",
        "びゃ:bya びゅ:byu びょ:byo ぴゃ:pya ぴゅ:pyu ぴょ:pyo うぇ:we うぃ:wi うぉ:wo てぃ:ti でぃ:di",
        "ふぁ:fa ふぃ:fi ふぇ:fe ふぉ:fo",
    ).flatMap { it.split(' ') }.associate { it.substringBefore(':') to it.substringAfter(':') }

    private val ignored = setOf(
        CharCategory.CONNECTOR_PUNCTUATION, CharCategory.DASH_PUNCTUATION, CharCategory.START_PUNCTUATION,
        CharCategory.END_PUNCTUATION, CharCategory.INITIAL_QUOTE_PUNCTUATION, CharCategory.FINAL_QUOTE_PUNCTUATION,
        CharCategory.OTHER_PUNCTUATION, CharCategory.MATH_SYMBOL, CharCategory.CURRENCY_SYMBOL,
        CharCategory.MODIFIER_SYMBOL, CharCategory.OTHER_SYMBOL,
    ).map { it.value }.toSet()

    /** Compatibility-normalized, lower case, katakana as hiragana. */
    private fun hiragana(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .map { if (it in '\u30A1'..'\u30F6') it - 0x60 else it }.joinToString("")

    private fun canonicalRomaji(value: String) =
        value.replace("shi", "si").replace("chi", "ti").replace("tsu", "tu").replace("fu", "hu").replace("ji", "zi")

    private fun isIgnored(code: Int) =
        (code <= 0xFFFF && LinkText.isSpace(code.toChar())) ||
            Character.getType(code) in ignored

    fun normalize(value: String): String {
        val result = StringBuilder()
        hiragana(value).codePoints().forEach { if (!isIgnored(it)) result.appendCodePoint(it) }
        return canonicalRomaji(result.toString())
    }

    fun romaji(value: String): String {
        val source = hiragana(value)
        val result = StringBuilder()
        var doubled = false
        var index = 0
        while (index < source.length) {
            val character = source[index]
            if (character == 'っ') {
                doubled = true
                index++
                continue
            }
            if (character == 'ー') {
                result.lastOrNull()?.takeIf { it in "aeiou" }?.let { result.append(it) }
                index++
                continue
            }
            val combined = if (index + 1 < source.length) kana[source.substring(index, index + 2)] else null
            val syllable = combined ?: kana[character.toString()] ?: character.toString()
            index += if (combined != null) 2 else 1
            if (doubled && syllable.first() in 'a'..'z') result.append(syllable.first())
            doubled = false
            result.append(syllable)
        }
        return canonicalRomaji(result.toString())
    }

    fun score(terms: String, query: String): Int {
        val normalized = normalize(query)
        return if (normalized.isEmpty()) -1 else score(prepareTerms(terms), normalized)
    }

    internal fun prepareTerms(terms: String): List<String> =
        terms.split('|').filter { it.isNotEmpty() }.flatMap { term ->
            if (hiragana(term).none { it in '\u3041'..'\u3096' }) return@flatMap listOf(normalize(term))
            val value = normalize(romaji(term))
            listOf(normalize(term), value, value.replace("ou", "o").replace("uu", "u").replace("oo", "o"))
        }

    /** The kind of match outranks the position of the term, even for a late term. */
    internal fun score(prepared: List<String>, query: String): Int {
        var best = -1
        prepared.forEachIndexed { index, term ->
            val penalty = minOf(index, 199)
            val score = when {
                term == query -> 1000 - penalty
                term.startsWith(query) -> 800 - penalty
                query in term -> 500 - penalty
                else -> -1
            }
            best = maxOf(best, score)
        }
        return best
    }
}
