package jp.n624.takupoke.android.shell

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import jp.n624.takupoke.core.common.MainColor

/** Colours with a fixed meaning, independent of the main colour. */
data class StatusColors(val warning: Color, val success: Color)

private val lightStatus = StatusColors(warning = Color(0xFF9A5200), success = Color(0xFF1B7A34))
private val darkStatus = StatusColors(warning = Color(0xFFFFB366), success = Color(0xFF7DDB92))
val LocalStatusColors = staticCompositionLocalOf { lightStatus }

/** The chosen colour itself, or null for the default (the device's dynamic colours). */
fun MainColor.color(dark: Boolean): Color? = when (this) {
    MainColor.systemDefault -> null
    MainColor.blue -> if (dark) Color(0xFF0A84FF) else Color(0xFF007AFF)
    MainColor.green -> if (dark) Color(0xFF30D158) else Color(0xFF34C759)
    MainColor.yellow -> if (dark) Color(0xFFFFD60A) else Color(0xFFFFCC00)
    MainColor.orange -> if (dark) Color(0xFFFF9F0A) else Color(0xFFFF9500)
    MainColor.red -> if (dark) Color(0xFFFF453A) else Color(0xFFFF3B30)
    MainColor.pink -> if (dark) Color(0xFFFF375F) else Color(0xFFFF2D55)
    MainColor.purple -> if (dark) Color(0xFFBF5AF2) else Color(0xFFAF52DE)
}

/** Text on a shape filled with the colour: white is unreadable on the bright ones. */
val MainColor.filledLabelColor: Color
    get() = when (this) {
        MainColor.yellow, MainColor.green, MainColor.orange -> Color.Black
        else -> Color.White
    }

/** The main colour for custom shapes and marks. */
@Composable
fun MainColor.displayColor(): Color = color(isSystemInDarkTheme()) ?: MaterialTheme.colorScheme.primary

val LocalMainColor = staticCompositionLocalOf { MainColor.systemDefault }

@Composable
fun TakupokeTheme(mainColor: MainColor = MainColor.systemDefault, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val base = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    val chosen = mainColor.color(dark)
    CompositionLocalProvider(
        LocalMainColor provides mainColor,
        LocalStatusColors provides if (dark) darkStatus else lightStatus,
    ) { MaterialTheme(colorScheme = if (chosen == null) base else base.accented(chosen, dark), content = content) }
}

/** `primary` is also used for text, so it is darkened (or lightened) until it is readable on the surface. */
private fun ColorScheme.accented(accent: Color, dark: Boolean): ColorScheme {
    val target = if (dark) Color.White else Color.Black
    val readable = (0..20).asSequence().map { lerp(accent, target, it / 20f) }.first { contrast(it, surface) >= 4.5f }
    val container = accent.copy(alpha = if (dark) 0.32f else 0.2f).compositeOver(surface)
    return copy(
        primary = readable,
        onPrimary = if (contrast(Color.White, readable) >= 4.5f) Color.White else Color.Black,
        primaryContainer = container,
        onPrimaryContainer = onSurface,
        secondaryContainer = container,
        onSecondaryContainer = onSurface,
        secondary = readable,
        tertiary = readable,
    )
}

private fun contrast(first: Color, second: Color): Float {
    val a = first.luminance() + 0.05f
    val b = second.luminance() + 0.05f
    return maxOf(a, b) / minOf(a, b)
}
