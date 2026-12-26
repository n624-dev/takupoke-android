package jp.n624.takupoke.android.shell

import androidx.compose.ui.graphics.Color
import jp.n624.takupoke.core.common.MainColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainColorTest {
    @Test fun explicitTintsRemainDistinctInBothAppearances() {
        for (dark in listOf(false, true)) {
            assertNull(MainColor.systemDefault.color(dark))
            val explicit = MainColor.entries.filter { it != MainColor.systemDefault }
            assertEquals(explicit.size, explicit.mapNotNull { it.color(dark) }.toSet().size)
            assertEquals(if (dark) Color(0xFF0A84FF) else Color(0xFF007AFF), MainColor.blue.color(dark))
            assertEquals(if (dark) Color(0xFF30D158) else Color(0xFF34C759), MainColor.green.color(dark))
            assertEquals(if (dark) Color(0xFFFF9F0A) else Color(0xFFFF9500), MainColor.orange.color(dark))
            assertEquals(if (dark) Color(0xFFFF453A) else Color(0xFFFF3B30), MainColor.red.color(dark))
            assertEquals(if (dark) Color(0xFFFF375F) else Color(0xFFFF2D55), MainColor.pink.color(dark))
            assertEquals(if (dark) Color(0xFFBF5AF2) else Color(0xFFAF52DE), MainColor.purple.color(dark))
            val darkLabels = setOf(MainColor.yellow, MainColor.orange, MainColor.green)
            for (color in MainColor.entries) {
                assertEquals(if (color in darkLabels) Color.Black else Color.White, color.filledLabelColor)
            }
            assertEquals(if (dark) Color(0xFFFFD60A) else Color(0xFFFFCC00), MainColor.yellow.color(dark))
        }
    }
}
