package jp.n624.takupoke.android.e2e

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import jp.n624.takupoke.android.testing.*
import jp.n624.takupoke.android.testing.SampleSyllabus.addSyllabusDepartments
import jp.n624.takupoke.android.testing.SampleSyllabus.removeSyllabusDepartments
import jp.n624.takupoke.core.common.JapaneseDateDisplay
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolYear
import jp.n624.takupoke.core.l10n.tr
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The Study tab, the syllabus pages and the way to them from a lesson, with the made-up syllabus of [SampleSyllabus]. */
class StudyScreenTest : ScreenFlow() {
    private val year = SampleData.today.schoolYear
    private val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
    private val nothing = tr("見つかりませんでした。")

    private fun tagged(tag: String) = compose.onNodeWithTag(tag)
    private fun subject(code: String) = "syllabus-subject-$code"
    private fun bounds(tag: String) = tagged(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    /** Starts without documents. The app obtains the syllabus by itself. */
    private fun openStudy(classes: String, department: String = "") {
        onMain {
            data.preferences.setupPresented.value = true
            data.preferences.timetableSelectedClasses.value = classes
            data.preferences.syllabusDepartmentID.value = department
        }
        launch()
        compose.tap("tab-study")
        compose.await("study-links")
    }

    private fun openSyllabus() {
        compose.tap("study-syllabus")
        compose.await("syllabus-page")
    }

    private fun screen(title: String) = compose.await(hasText(tr(title)) and heading)

    private fun search(tag: String, text: String) = tagged(tag).performTextReplacement(text)

    private fun refresh() = runBlocking { data.syllabusDepartment.refresh(force = true) }

    /** Only the links: no syllabus, no class and no word about it. */
    private fun onlyLinks() {
        compose.waitForIdle()
        tagged("study-links").assertIsDisplayed()
        tagged("study-syllabus").assertDoesNotExist()
        tagged("study-class").assertDoesNotExist()
        compose.onNodeWithText(tr("リンクを検索")).assertIsDisplayed()
        compose.onAllNodes(shows(tr("シラバス"))).assertCountEquals(0)
        compose.onAllNodes(shows(tr("追加クラスで学科を選んでください"))).assertCountEquals(0)
    }

    /** The timetable behind the sheet can hold the same name. */
    private fun inSubject(text: String) =
        compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag("syllabus-detail")), useUnmergedTree = true)
            .performScrollTo().assertIsDisplayed()

    private fun openLesson(offset: Int, period: Int) {
        compose.tap("tab-timetable")
        compose.await("timetable-list")
        compose.scrollList("timetable-list", hasTestTag("timetable-week-grid"))
        compose.tap("timetable-card-${SampleData.monday.addingDays(offset).iso8601}-$period")
        compose.await("timetable-detail")
    }

    @Test fun syllabusShowsTheOwnGradeAgainAfterAnotherOneWasChosen() {
        openStudy(SampleData.mainClass)
        compose.await("study-syllabus")
        tagged("study-class").assertDoesNotExist()
        tagged("study-syllabus").assert(hasText(tr("シラバス"))).assertHasClickAction()
        tagged("study-links").assert(hasText(tr("リンク"))).assertHasClickAction()
        compose.onNodeWithText(tr("科目・リンクを検索")).assertIsDisplayed()
        val syllabus = bounds("study-syllabus")
        val links = bounds("study-links")
        assertEquals(syllabus.top, links.top, 1f)
        assertEquals(syllabus.height, links.height, 1f)
        assertEquals(syllabus.width, links.width, 1f)
        assertTrue(syllabus.right < links.left)

        openSyllabus()
        screen("シラバス")
        compose.await(subject(SampleSyllabus.full))
        tagged(subject(SampleSyllabus.thirdYear)).assertDoesNotExist()
        tagged(subject(SampleSyllabus.firstYear)).assertDoesNotExist()
        tagged("syllabus-grade-2").assertIsSelected()
        for (grade in listOf(1, 3)) tagged("syllabus-grade-$grade").assertIsNotSelected()
        for (grade in listOf(4, 5)) tagged("syllabus-grade-$grade").assertDoesNotExist()
        compose.tap("syllabus-grade-3")
        compose.await(subject(SampleSyllabus.thirdYear))
        tagged("syllabus-grade-3").assertIsSelected()
        tagged(subject(SampleSyllabus.full)).assertDoesNotExist()

        back()
        openSyllabus()
        compose.await(subject(SampleSyllabus.full))
        tagged("syllabus-grade-2").assertIsSelected()
        tagged(subject(SampleSyllabus.thirdYear)).assertDoesNotExist()
    }

    @Test fun everySubjectPageShowsTheWholeOriginalText() {
        openStudy(SampleData.mainClass)
        openSyllabus()
        compose.tap(subject(SampleSyllabus.full))
        compose.await("syllabus-detail")
        screen("科目詳細")
        for (text in listOf(
            "架空科目A", SampleSyllabus.full, "必修", tr("%lld年", 2), "通年", "前期:2 後期:2", "講義", "架空教員 花子",
            "架空の概要です。\n二つ目の段落です。", "架空の教科書", JapaneseDateDisplay.schoolYear(year),
        )) visible(text)
        for (title in listOf("科目番号", "単位", "必修・選択", "学年", "開設期", "週時間数", "授業形態", "担当教員", "概要", "教科書")) {
            visible(tr(title))
        }
        visible("履修単位" + tr("・") + tr("%@単位", "2"))
        tagged("syllabus-site").performScrollTo().assertIsDisplayed().assert(hasText(tr("高専Webシラバスで開く")))

        compose.tap("syllabus-plan")
        screen("授業計画")
        for (text in listOf("架空の内容1\n架空の内容の続き", "架空の到達点1", "架空の内容8", "架空の内容30", "架空の到達点30")) visible(text)
        back()
        compose.tap("syllabus-evaluation")
        screen("評価")
        for (title in listOf("割合", "到達目標", "ルーブリック")) visible(tr(title))
        for (text in listOf(
            "架空の評価割合", "試験", "80", "100", "架空の基礎能力", "60", "1. 架空の目標\n2. 架空の応用", "架空の評価項目",
            "理想的な到達レベル", "架空の応用問題を自分の言葉で説明しながら解くことができる。\n別の解き方も示すことができる。",
            "架空の基本問題を解くことができない。",
        )) visible(text)
        back()
        compose.tap("syllabus-method")
        screen("進め方・注意点")
        for (text in listOf(tr("進め方"), "架空の進め方です。", tr("注意点"), "架空の注意点です。")) visible(text)
        back()
        compose.await("syllabus-detail")
    }

    @Test fun emptyFieldsLeaveNoTitleAndNoPage() {
        openStudy(SampleData.mainClass)
        openSyllabus()
        compose.tap(subject(SampleSyllabus.sparse))
        compose.await("syllabus-detail")
        visible("架空科目B")
        visible(tr("概要"))
        for (title in listOf("週時間数", "授業形態", "担当教員", "教科書")) compose.onNodeWithText(tr(title)).assertDoesNotExist()
        for (tag in listOf("syllabus-plan", "syllabus-evaluation", "syllabus-method")) tagged(tag).assertDoesNotExist()
        tagged("syllabus-site").performScrollTo().assertIsDisplayed()
    }

    @Test fun alteredNoteStandsOnlyUnderTheFieldsThatDiffer() {
        val note = tr("原文から一部を変更しています。「高専Webシラバスで開く」から原文を読めます。")
        fun below(text: String, field: String) {
            val shown = compose.onNodeWithTag("syllabus-altered-$field", useUnmergedTree = true).performScrollTo()
                .assertIsDisplayed().assertTextEquals(note).fetchSemanticsNode()
            val original = compose.onAllNodesWithText(text, useUnmergedTree = true).onLast().fetchSemanticsNode()
            assertTrue(shown.positionInRoot.y >= original.positionInRoot.y + original.size.height - 1)
            compose.onAllNodesWithText(note, useUnmergedTree = true).assertCountEquals(1)
        }
        fun none() = compose.onAllNodesWithText(note, useUnmergedTree = true).assertCountEquals(0)

        openStudy(SampleData.mainClass)
        openSyllabus()
        compose.await(subject(SampleSyllabus.full))
        none()
        compose.tap(subject(SampleSyllabus.full))
        compose.await("syllabus-detail")
        none()
        compose.tap("syllabus-plan")
        screen("授業計画")
        none()
        back()
        compose.tap("syllabus-evaluation")
        screen("評価")
        none()
        back()
        compose.tap("syllabus-method")
        screen("進め方・注意点")
        below("架空の注意点です。", "notes")
        back()
        back()

        compose.tap(subject(SampleSyllabus.altered))
        compose.await("syllabus-detail")
        below("架空の概要です。\n二つ目の段落です。", "overview")
        compose.tap("syllabus-plan")
        screen("授業計画")
        below("架空の到達点30", "plan")
        back()
        compose.tap("syllabus-evaluation")
        screen("評価")
        below("60", "evaluation")
        val goals = compose.onNode(hasText(tr("到達目標")) and heading, useUnmergedTree = true).fetchSemanticsNode()
        val shown = compose.onNodeWithTag("syllabus-altered-evaluation", useUnmergedTree = true).fetchSemanticsNode()
        assertTrue(shown.positionInRoot.y < goals.positionInRoot.y)
        back()
        compose.tap("syllabus-method")
        screen("進め方・注意点")
        none()
        back()
        back()

        // A field that was emptied keeps its title, so that the note says what is missing.
        compose.tap(subject(SampleSyllabus.emptied))
        compose.await("syllabus-detail")
        below(tr("教科書"), "textbook")
        compose.tap("syllabus-plan")
        screen("授業計画")
        compose.onNodeWithTag("syllabus-altered-plan", useUnmergedTree = true).assertIsDisplayed().assertTextEquals(note)
    }

    @Test fun searchFindsSubjectsOfEveryGradeByNameOnlyAndLinks() {
        openStudy(SampleData.mainClass)
        compose.await("study-syllabus")
        waitUntil("the links arrive") { data.links.state.value.current != null && !data.links.state.value.busy }
        search("study-search", "リンク")
        compose.await(subject(SampleSyllabus.thirdYear))
        tagged("study-syllabus").assertDoesNotExist()
        tagged("study-links").assertDoesNotExist()
        val subjects = compose.onNode(hasText(tr("科目")) and heading).assertIsDisplayed().fetchSemanticsNode().positionInRoot.y
        val links = compose.onNode(hasText(tr("リンク")) and heading).assertIsDisplayed().fetchSemanticsNode().positionInRoot.y
        assertTrue(subjects < tagged(subject(SampleSyllabus.thirdYear)).fetchSemanticsNode().positionInRoot.y)
        assertTrue(tagged(subject(SampleSyllabus.thirdYear)).fetchSemanticsNode().positionInRoot.y < links)
        compose.await(hasText("架空リンク1"))
        // Teachers, overviews and textbooks are not searched.
        for (word in listOf("花子", "概要", "教科書", "注意点")) {
            search("study-search", word)
            compose.await(hasText(nothing))
            for (title in listOf("科目", "リンク")) compose.onNode(hasText(tr(title)) and heading).assertDoesNotExist()
        }
        // A heading without results is left out.
        search("study-search", "sample1")
        compose.await(hasText("架空リンク1"))
        compose.onNode(hasText(tr("科目")) and heading).assertDoesNotExist()
        search("study-search", SampleSyllabus.ownName(SampleSyllabus.classDepartment))
        compose.await(subject(SampleSyllabus.own))
        compose.onNode(hasText(tr("リンク")) and heading).assertDoesNotExist()
        search("study-search", "")
        compose.await("study-links")

        openSyllabus()
        search("syllabus-search", "リンク")
        compose.await(subject(SampleSyllabus.thirdYear))
        compose.onNodeWithText("架空リンク1").assertDoesNotExist()
        search("syllabus-search", "花子")
        compose.await(hasText(nothing))
        search("syllabus-search", "リンク")
        compose.tap(subject(SampleSyllabus.thirdYear))
        compose.await("syllabus-detail")
        visible(SampleSyllabus.thirdYearName)
        visible(tr("%lld年", 3))
    }

    @Test fun missingClassAndHomeroomAloneLeadToTheClassUntilTheDepartmentIsKnown() {
        val note = hasText(tr("追加クラスで学科を選んでください"))
        fun choose(tag: String, name: String) {
            compose.tap(tag)
            val option = hasText(name) and hasAnyAncestor(isPopup())
            compose.await(option)
            compose.onNode(option).performScrollTo().performClick()
        }
        openStudy("")
        compose.await("study-class")
        tagged("study-class").assert(hasText(tr("クラス"))).assert(hasText(tr("未選択"))).assert(!note)
        tagged("study-syllabus").assertDoesNotExist()
        compose.onNodeWithText(tr("科目・リンクを検索")).assertIsDisplayed()

        compose.tap("study-class")
        screen("クラス")
        choose("class-primary", "1-1")
        back()
        compose.await(hasTestTag("study-class") and note, unmerged = false)
        tagged("study-class").assert(hasText("1-1")).assert(!hasText(tr("未選択")))
        tagged("study-syllabus").assertDoesNotExist()
        assertEquals(bounds("study-class").height, bounds("study-links").height, 1f)

        compose.tap("study-class")
        choose("class-additional", "1-ES")
        // The way here is gone by now, but the page stays until the user leaves it.
        waitUntil("the syllabus arrives") { data.syllabusDepartment.state.value.current != null }
        compose.waitForIdle()
        tagged("class-additional").assertIsDisplayed()
        back()
        compose.await("study-syllabus")
        tagged("study-class").assertDoesNotExist()
        openSyllabus()
        compose.await(subject(SampleSyllabus.firstYear))
        search("syllabus-search", "架空学科科目")
        compose.await(hasText(SampleSyllabus.ownName("50")))
        // What follows from the class is not written to the setting.
        assertEquals("", data.preferences.syllabusDepartmentID.value)
    }

    @Test fun chosenDepartmentWinsOverTheClassEvenWithoutItsGrade() {
        replies.addSyllabusDepartments(listOf("50"), grades = setOf(1, 3))
        openStudy(SampleData.mainClass, department = "36")
        openSyllabus()
        search("syllabus-search", "架空学科科目")
        compose.await(hasText(SampleSyllabus.ownName("36")))
        compose.onNodeWithText(SampleSyllabus.ownName(SampleSyllabus.classDepartment)).assertDoesNotExist()
        back()

        // This department has no subject for the second year, so nothing is listed until the user chooses.
        onMain { data.preferences.syllabusDepartmentID.value = "50" }
        waitUntil("the chosen department arrives") { data.syllabusDepartment.state.value.current?.data?.departmentId == "50" }
        openSyllabus()
        compose.await("syllabus-grade-1")
        for (grade in listOf(1, 3)) tagged("syllabus-grade-$grade").assertIsNotSelected()
        tagged("syllabus-grade-2").assertDoesNotExist()
        for (code in listOf(SampleSyllabus.firstYear, SampleSyllabus.thirdYear, SampleSyllabus.full)) {
            tagged(subject(code)).assertDoesNotExist()
        }
        compose.tap("syllabus-grade-1")
        compose.await(subject(SampleSyllabus.firstYear))
        back()

        // The second year of the advanced course is not the second year of the class.
        onMain { data.preferences.syllabusDepartmentID.value = "38" }
        waitUntil("the advanced course arrives") { data.syllabusDepartment.state.value.current?.data?.departmentId == "38" }
        openSyllabus()
        compose.await("syllabus-grade-2")
        tagged("syllabus-grade-2").assertIsNotSelected()
        tagged(subject(SampleSyllabus.full)).assertDoesNotExist()
    }

    @Test fun advancedCourseNamesItsOwnYears() {
        openStudy("AI_1")
        openSyllabus()
        compose.await(subject(SampleSyllabus.firstYear))
        for (grade in 1..2) tagged("syllabus-grade-$grade").assert(hasText(tr("専%lld", grade)))
        tagged("syllabus-grade-1").assertIsSelected()
        compose.tap(subject(SampleSyllabus.firstYear))
        compose.await("syllabus-detail")
        visible(tr("専%lld", 1))
    }

    @Test fun firstYearOfTheClassIsNotTheFirstYearOfTheAdvancedCourse() {
        replies.addSyllabusDepartments(listOf("38"), grades = setOf(1, 2))
        openStudy("1_1", department = "38")
        compose.await("study-syllabus")
        tagged("study-class").assertDoesNotExist()
        openSyllabus()
        compose.await("syllabus-grade-1")
        for (grade in 1..2) tagged("syllabus-grade-$grade").assert(hasText(tr("専%lld", grade))).assertIsNotSelected()
        tagged("syllabus-grade-3").assertDoesNotExist()
        for (code in listOf(SampleSyllabus.firstYear, SampleSyllabus.full)) tagged(subject(code)).assertDoesNotExist()

        compose.tap("syllabus-grade-1")
        compose.await(subject(SampleSyllabus.firstYear))
        tagged("syllabus-grade-1").assertIsSelected()
        tagged("syllabus-grade-2").assertIsNotSelected()
        tagged(subject(SampleSyllabus.full)).assertDoesNotExist()
        compose.tap(subject(SampleSyllabus.firstYear))
        compose.await("syllabus-detail")
        visible(tr("専%lld", 1))
        compose.onNodeWithText(tr("%lld年", 1)).assertDoesNotExist()
        back()

        // A found subject names its year in the same way.
        search("syllabus-search", "架空一年科目")
        compose.await(subject(SampleSyllabus.firstYear))
        tagged(subject(SampleSyllabus.firstYear)).assert(hasText(tr("専%lld", 1), substring = true))
            .assert(!hasText(tr("%lld年", 1), substring = true))
    }

    @Test fun withoutDataOnlyTheLinksAppearAndTheSyllabusComesAndStaysByItself() {
        replies.removeSyllabusDepartments()
        SampleData.fill(test)
        launch()
        compose.tap("tab-study")
        compose.await("study-links")
        onlyLinks()
        openLesson(offset = 0, period = 1)
        tagged("syllabus-open").assertDoesNotExist()
        compose.onNodeWithText(tr("シラバス")).assertDoesNotExist()
        compose.tap("timetable-detail-close")

        compose.tap("tab-study")
        onMain { data.preferences.timetableSelectedClasses.value = "" }
        refresh()
        onlyLinks()
        onMain { data.preferences.timetableSelectedClasses.value = SampleData.mainClass }
        replies.addSyllabusDepartments()
        refresh()
        compose.await("study-syllabus")
        replies.removeSyllabusDepartments()
        refresh()
        compose.waitForIdle()
        tagged("study-syllabus").assertIsDisplayed()
        // A failure is told only in Settings.
        replies.offline = true
        refresh()
        assertTrue(data.syllabusDepartment.state.value.failed)
        compose.waitForIdle()
        tagged("study-syllabus").assertIsDisplayed()
        compose.onAllNodes(shows(tr("シラバスの科目データを取得できませんでした。"))).assertCountEquals(0)
    }

    @Test fun theSyllabusOfLastYearIsNotUsed() {
        replies.addSyllabusDepartments(year = year - 1)
        SampleData.fill(test)
        launch()
        compose.tap("tab-study")
        compose.await("study-links")
        onlyLinks()
        openLesson(offset = 0, period = 1)
        tagged("syllabus-open").assertDoesNotExist()
        compose.tap("timetable-detail-close")
        compose.tap("tab-study")
        // Nor does it lead to choosing a class.
        onMain { data.preferences.timetableSelectedClasses.value = "" }
        refresh()
        onlyLinks()
        onMain { data.preferences.timetableSelectedClasses.value = SampleData.mainClass }
        replies.addSyllabusDepartments()
        refresh()
        compose.await("study-syllabus")
    }

    @Test fun lessonOpensItsSubjectOrCandidatesOrTheSubjectList() {
        SampleData.fill(test)
        launch()
        openLesson(offset = 0, period = 1)
        tagged("syllabus-open").performScrollTo().assert(hasText(tr("シラバスを開く")))
        compose.tap("syllabus-open")
        compose.await("syllabus-detail")
        inSubject("架空科目A")
        compose.tap("syllabus-plan")
        screen("授業計画")
        back()
        compose.await("syllabus-detail")
        back()
        compose.await("timetable-detail")
        compose.tap("timetable-detail-close")

        openLesson(offset = 1, period = 3)
        compose.tap("syllabus-open")
        compose.await(hasText(tr("開く科目を選択")))
        for ((_, name) in SampleSyllabus.electives) compose.onNodeWithText(name).assertIsDisplayed()
        val (code, name) = SampleSyllabus.electives.last()
        compose.onNodeWithText(name).performClick()
        compose.await("syllabus-detail")
        inSubject(name)
        inSubject(code)
        back()
        compose.await("timetable-detail")
        compose.tap("timetable-detail-close")

        openLesson(offset = 0, period = 5)
        tagged("syllabus-open").performScrollTo().assert(hasText(tr("科目一覧を開く")))
        visible(tr("この授業に当てはまる科目が見つからないため、学科の科目一覧を開きます。"))
    }
}
