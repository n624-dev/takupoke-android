package jp.n624.takupoke.core.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppReleaseTest {
    private val project = "https://github.com/n624-dev/takupoke-android"
    private fun body(tag: String, page: String = "$project/releases/tag/$tag") =
        """{"tag_name":"$tag","html_url":"$page","draft":false}"""

    @Test fun readsTheVersionAndItsPage() =
        assertEquals(AppRelease("0.2.0", "$project/releases/tag/v0.2.0"), AppRelease.parse(body("v0.2.0")))

    @Test fun comparesNumbersAndNotText() {
        assertTrue(AppRelease("0.10.0", "").isNewerThan("0.9.9"))
        assertTrue(AppRelease("1.0.1", "").isNewerThan("1.0"))
        assertFalse(AppRelease("1.0.0", "").isNewerThan("1.0"))
        assertFalse(AppRelease("0.1.1", "").isNewerThan("0.2.0"))
        assertFalse(AppRelease("0.2.0", "").isNewerThan("debug"))
    }

    @Test fun rejectsOtherResponses() {
        assertFails { AppRelease.parse(body("v0.2.0", "https://example.com/releases/tag/v0.2.0")) }
        assertFails { AppRelease.parse(body("v0.2.0", "$project/releases/tag/v0.3.0")) }
        assertFails { AppRelease.parse(body("latest")) }
        assertFails { AppRelease.parse("""{"tag_name":2}""") }
        assertFails { AppRelease.parse("[]") }
    }
}
