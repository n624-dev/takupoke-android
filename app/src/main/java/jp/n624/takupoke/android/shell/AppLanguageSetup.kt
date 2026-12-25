package jp.n624.takupoke.android.shell

import android.content.Context
import android.icu.text.DateTimePatternGenerator
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.L10n

/**
 * Takes the display language from the app language of the Android settings (Android 13) or the device
 * languages. Call it at start and when the configuration changes; the activity is then created again.
 */
fun applyAppLanguage(context: Context) {
    val locales = context.resources.configuration.locales
    L10n.language = L10n.preferred((0 until locales.size()).map { locales[it].toLanguageTag() })
    JapaneseDateDisplay.region = (0 until locales.size()).firstNotNullOfOrNull { locales[it].country.ifEmpty { null } }
    JapaneseDateDisplay.englishPattern = { skeleton, locale ->
        DateTimePatternGenerator.getInstance(locale).getBestPattern(skeleton)
    }
}
