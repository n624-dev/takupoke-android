package jp.n624.takupoke.android.testing

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.unit.DpSize
import kotlin.math.roundToInt

/** Shows the content as on a screen of this size. The forced size alone leaves the configuration of the emulator. */
@OptIn(ExperimentalTestApi::class)
@Composable
fun ScreenSize(size: DpSize, content: @Composable () -> Unit) =
    DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
        val configuration = Configuration(LocalConfiguration.current).apply {
            screenWidthDp = size.width.value.roundToInt()
            screenHeightDp = size.height.value.roundToInt()
        }
        CompositionLocalProvider(LocalConfiguration provides configuration, content = content)
    }
