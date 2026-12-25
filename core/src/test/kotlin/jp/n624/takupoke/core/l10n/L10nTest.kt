package jp.n624.takupoke.core.l10n

import kotlin.test.*

class L10nTest {
    private fun en(key: String, vararg args: Any) = L10n.text(key, args.toList(), AppLanguage.ENGLISH)
    private fun ja(key: String, vararg args: Any) = L10n.text(key, args.toList(), AppLanguage.JAPANESE)

    @Test fun pluralsFollowTheCount() {
        assertEquals("1 item", en("%lld件", 1)); assertEquals("0 items", en("%lld件", 0)); assertEquals("3件", ja("%lld件", 3))
    }
    @Test fun eachPartHasItsOwnPlural() {
        assertEquals("1 class across 2 days", en("%lldクラス・%lld日分", 1, 2)); assertEquals("1クラス・2日分", ja("%lldクラス・%lld日分", 1, 2))
    }
    @Test fun argumentsAreInsertedLiterally() { assertEquals("架空%@$1", ja("%@", "架空%@$1")) }
    @Test fun unknownKeysStayReadable() { assertEquals("未登録の文言", en("未登録の文言")) }
    @Test fun languageFollowsThePreferenceOrder() {
        assertEquals(AppLanguage.ENGLISH, L10n.preferred(listOf("fr-FR", "en-US", "ja-JP"))); assertEquals(AppLanguage.JAPANESE, L10n.preferred(listOf("fr-FR")))
    }
}
