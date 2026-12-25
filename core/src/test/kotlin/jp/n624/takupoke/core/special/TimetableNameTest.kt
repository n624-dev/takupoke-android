package jp.n624.takupoke.core.special

import jp.n624.takupoke.core.l10n.AppLanguage
import jp.n624.takupoke.core.l10n.L10n
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class TimetableNameTest {
    @Test
    fun accessibleLessonKeepsFullNamesAndFieldMeanings() {
        val names = TimetableLessonNames(
            subject = "架空ｻﾝ科A", teacher = "架空教員A", room = "架空室A",
            subjectFullName = "架空サンプル科目Aの正式名称", teacherFullName = "架空教員Aの正式名称",
            roomFullName = "架空教室Aの正式名称",
        )
        assertEquals(
            "補講、科目、架空サンプル科目Aの正式名称、時刻、08:50〜10:30、教員、架空教員Aの正式名称、教室、架空教室Aの正式名称",
            TimetableDisplayText.lessonAccessibilityLabel(names, time = "08:50〜10:30", kind = "補講"),
        )
        assertEquals("架空ｻﾝ科A", names.cellSubject)
        assertEquals(
            "科目、架空科目B、時刻未確認",
            TimetableDisplayText.lessonAccessibilityLabel(TimetableLessonNames("架空科目B"), time = null),
        )
    }

    @Test
    fun changeSubjectTriesOneLineSpellingBeforeWrappingWithoutTruncation() {
        val source = "架空サンプル科目A"
        val short = "架空サン科A"
        val tried = mutableListOf<String>()
        val selected = TimetableDisplayText.changeCardSubject(source, short) { tried.add(it); it == short }
        assertEquals(short, selected)
        assertEquals(listOf(source, "架空ｻﾝﾌﾟﾙ科目A", short), tried)
        assertEquals("架空ｻﾝ科A", TimetableDisplayText.changeCardSubject(source, short) { false })
        assertEquals(source, TimetableDisplayText.changeCardSubject(source, null) { false })
    }

    @Test
    fun cardSpellingsAreListedOnceInTheOrderTheyAreTried() {
        fun change(source: String, short: String?) = TimetableDisplayText.changeCardSpellings(source, short)
        assertEquals(
            listOf("架空サンプル科目A", "架空ｻﾝﾌﾟﾙ科目A", "架空サン科A", "架空ｻﾝ科A"),
            change("架空サンプル科目A", "架空サン科A"),
        )
        assertEquals(listOf("架空サン科目A", "架空ｻﾝ科目A", "架空サン科目A"), change("架空サン科目A", null))
        assertEquals(listOf("架空科目A"), change("架空科目A", null))
        assertEquals(listOf("架空セミナー室", "架空ｾﾐﾅｰ室"), TimetableDisplayText.roomSpellings("架空ｾﾐﾅｰ\n室"))
        assertEquals(listOf("架空室A"), TimetableDisplayText.roomSpellings("架空室A"))
        assertEquals(listOf(""), TimetableDisplayText.roomSpellings(""))
        fun shorter(full: String, vararg short: String) = TimetableDisplayText.shorterSpellings(full, short.toList())
        assertEquals(listOf("架空サン科", "架空ｻﾝ科"), shorter("架空サンプル科目", "架空サン科"))
        assertEquals(listOf("架空ｾﾐﾅｰ室"), shorter("架空セミナー室", "架空セミナー室", "架空ｾﾐﾅｰ室"))
        assertNull(shorter("架空室A", "架空室A"))
        assertNull(shorter("", ""))
    }

    @Test
    fun periodTimeUsesThreeCenteredLines() {
        for (mark in listOf("〜", "～", "~")) {
            assertEquals("08:50\n〜\n09:35", TimetableDisplayText.periodTime("08:50${mark}09:35"))
        }
        assertEquals("時刻なし", TimetableDisplayText.periodTime("時刻なし"))
    }

    @Test
    fun periodLabelsFollowTheDisplayLanguage() {
        fun labels() = listOf(
            TimetableDisplayText.periodLabel(3), TimetableDisplayText.periodLabel(3, 4),
            TimetableDisplayText.periodListLabel(listOf(1, 2, 3)), TimetableDisplayText.periodListLabel(listOf(1, 3)),
            TimetableDisplayText.periodListLabel(emptyList()), TimetableDisplayText.clockRange("08:50〜09:35"),
        )
        assertEquals(listOf("3限", "3〜4限", "1・2・3限", "1・3限", "", "08:50〜09:35"), labels())
        val previous = L10n.language
        try {
            L10n.language = AppLanguage.ENGLISH
            assertEquals(
                listOf("Period 3", "Periods 3–4", "Periods 1–3", "Periods 1, 3", "", "08:50–09:35"), labels(),
            )
        } finally {
            L10n.language = previous
        }
    }

    @Test
    fun halfwidthKatakanaChangesOnlyAtPresentationBoundary() {
        assertEquals("架空ガッコウ・第2室(ABC)／パピプペポ", TimetableDisplayText.kana("架空ｶﾞｯｺｳ・第2室(ABC)／ﾊﾟﾋﾟﾌﾟﾍﾟﾎﾟ"))
        assertEquals("架空ガッコウ", TimetableDisplayText.continuous("架空\nｶﾞｯｺｳ"))
        assertEquals("架空科目A／架空教室B", TimetableDisplayText.kana("架空科目A／架空教室B"))
        assertEquals("1-ES", TimetableDisplayText.className("1_ES"))
        assertEquals("AI-2", TimetableDisplayText.className("AI_2"))
        assertEquals("1-1・1-ES", TimetableDisplayText.classNames(listOf("1_1", "1_ES")))
        assertEquals("架空ﾃｽﾄ室A", TimetableDisplayText.halfwidthKana("架空テスト室A"))
        assertEquals("架空ｶﾞｯﾂ室A", TimetableDisplayText.halfwidthKana("架空ｶﾞｯﾂ室A"))
        assertEquals("ｦｧｨｩｪｫｬｭｮｯｰ･ｳﾞﾎﾟ", TimetableDisplayText.halfwidthKana("ヲァィゥェォャュョッー・ヴポ"))
    }

    @Test
    fun bothFormsSurviveSavingAndDisplayWithoutChangingSource() {
        val names = TimetableLessonNames(
            subject = "  架空科目QⅣ  ", teacher = "（架空教員Q）", room = " 架空室Z ",
            subjectFullName = "架空科目Qの正式名称Ⅳ", teacherFullName = "架空教員Qの正式名称",
            roomFullName = "架空室Zの正式名称（架空南棟7階）",
        )
        val restored = Json.decodeFromString<TimetableLessonNames>(Json.encodeToString(names))
        assertEquals(names, restored)
        assertEquals("架空科目QⅣ", restored.cellSubject)
        assertEquals("架空教員Q", restored.cellTeacher)
        assertEquals("架空室Z", restored.cellRoom)
        assertEquals("架空科目Qの正式名称Ⅳ", restored.detailSubject)
        assertEquals("架空教員Qの正式名称", restored.detailTeacher)
        assertEquals("架空室Zの正式名称（架空南棟7階）", restored.detailRoom)
        assertEquals("  架空科目QⅣ  ", restored.subject)
    }

    @Test
    fun partialMappingFallsBackIndependentlyForEachField() {
        // A source-only record can be decoded without any full-name keys.
        val names = Json.decodeFromString<TimetableLessonNames>(
            """{"subject":"架空科目R","teacher":"架空教員R","room":"架空室Y"}""",
        )
        assertNull(names.subjectFullName)
        assertEquals(listOf("架空科目R", "架空教員R", "架空室Y"), names.details())
        val partiallyMapped =
            names.copy(subjectFullName = " \n", teacherFullName = "架空教員Rの正式名称", roomFullName = "")
        assertEquals(listOf("架空科目R", "架空教員Rの正式名称", "架空室Y"), partiallyMapped.details())
    }

    @Test
    fun independentLessonsKeepMissingMetadataAfterRoundTrip() {
        val lessons = listOf(
            TimetableLessonNames("架空科目X", room = "架空室X"),
            TimetableLessonNames("架空科目Y", teacher = "架空教員Y"),
            TimetableLessonNames("架空科目Z", room = "架空室W", roomFullName = "架空室Wの正式名称（架空北棟8階）"),
        )
        val restored = Json.decodeFromString<List<TimetableLessonNames>>(Json.encodeToString(lessons))
        assertEquals(lessons, restored)
        assertEquals(listOf("架空室X", "", "架空室W"), restored.map { it.cellRoom })
        assertEquals(listOf("架空室X", "", "架空室Wの正式名称（架空北棟8階）"), restored.map { it.detailRoom })
        assertEquals(listOf("", "架空教員Y", ""), restored.map { it.detailTeacher })
    }

    private fun TimetableLessonNames.details() = listOf(detailSubject, detailTeacher, detailRoom)
}
