package jp.n624.takupoke.android.shell

import android.app.LocaleManager
import android.content.Context
import android.icu.text.DateTimePatternGenerator
import android.os.Build
import android.os.LocaleList
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.l10n.L10n
import java.util.Locale

/**
 * Takes the display language from the app language of the Android settings (Android 13) or the device
 * languages. Call it at start and when the configuration changes; the activity is then created again.
 */
fun applyAppLanguage(context: Context) {
    val locales = appLocales(context) + context.resources.configuration.locales.toList()
    L10n.language = L10n.preferred(locales.map { it.toLanguageTag() })
    JapaneseDateDisplay.region = locales.firstNotNullOfOrNull { it.country.ifEmpty { null } }
    JapaneseDateDisplay.englishPattern = { skeleton, locale ->
        DateTimePatternGenerator.getInstance(locale).getBestPattern(skeleton)
    }
}

/**
 * The app language of the Android settings. The configuration of a process that runs only for background work or a
 * widget can still have the device languages, because no activity has started in it.
 */
private fun appLocales(context: Context): List<Locale> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return emptyList()
    return context.getSystemService(LocaleManager::class.java).applicationLocales.toList()
}

private fun LocaleList.toList() = (0 until size()).map { get(it) }
