package jp.n624.takupoke.android.testing

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import jp.n624.takupoke.core.common.HttpResponse
import jp.n624.takupoke.core.common.SchoolDate
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.common.addingDays
import jp.n624.takupoke.core.common.displayWeekStart
import jp.n624.takupoke.core.common.iso8601
import jp.n624.takupoke.core.common.schoolYear
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Made-up school data around the device's date, so that it always belongs to the current half year:
 * this week normal lessons with changes, next week exams, the week after the exam return.
 * The device tests run on Wednesday, 14 October 2026 (scripts/set-test-clock.sh).
 */
object SampleData {
    const val API = "https://takupoke-api.n624.jp"

    /** The class with the most cases; the others are 1_CN and [longNameClass]. */
    const val mainClass = "2_CN"
    const val longNameClass = "2_ES"

    val today: LocalDate get() = SchoolDate.today()

    /** The week that the timetable opens with. */
    val monday: LocalDate get() = today.displayWeekStart
    val examMonday: LocalDate get() = monday.addingDays(7)
    val returnMonday: LocalDate get() = monday.addingDays(14)

    /** Friday of the first week, taught as a Monday. */
    val swappedDay: LocalDate get() = monday.addingDays(4)

    private val era: Int get() = today.schoolYear - 2018
    private val weekdays = "月火水木金土日"
    private fun LocalDate.kanji() = weekdays[dayOfWeek.value - 1].toString()
    private fun letter(weekday: Int) = "ABCDE"[weekday - 1]

    // Materials

    /** Subject of periods 1 and 2 of [mainClass] on a weekday from 1 (Monday) to 5. */
    fun subject(weekday: Int, prefix: String = "架空科目") = prefix + letter(weekday)

    /**
     * Rows 1_CN, 2_CN and 2_ES. 2_CN has a double lesson, a single lesson, a free period and another
     * double lesson each day; 2_ES has long names and two parallel lessons on Mondays.
     */
    fun timetablePdf(prefix: String = "架空科目"): ByteArray {
        val page = SyntheticPage(width = 1760.0, height = 600.0)
        val period = 40.0
        val left = 100.0
        val right = left + 40 * period
        val term = if (SchoolDataPeriod.current().half == 1) "前期" else "後期"
        page.write("令和${era}年度${term}時間割", 300.0, 17.0)
        for (y in listOf(60.0, 80.0, 100.0, 160.0, 220.0, 280.0)) page.horizontal(y, 10.0, right)
        for (x in listOf(20.0, 50.0, left)) page.vertical(x, 60.0, 280.0)
        for (index in 0..40) page.vertical(left + index * period, 60.0, 80.0)
        for (index in 0 until 40) page.write("${index % 8 + 1}", left + index * period + 18, 67.0)
        listOf("1" to "CN", "2" to "CN", "2" to "ES").forEachIndexed { row, (grade, label) ->
            val top = 100.0 + row * 60
            page.write(grade, 30.0, top + 27)
            page.write(label, 70.0, top + 27)
            for (weekday in 1..5) {
                val start = left + (weekday - 1) * 8 * period
                // Periods 1-2, 3, 4, 5-6, 7, 8
                for (edge in listOf(0, 2, 3, 4, 6, 7)) page.vertical(start + edge * period, top, top + 60)
                fun lesson(firstPeriod: Int, vararg lines: String, step: Double = 4.0) = lines.forEachIndexed { index, line ->
                    page.write(line, start + (firstPeriod - 1) * period + 4, top + 9 + index * 18, step)
                }
                when (row) {
                    0 -> lesson(1, "架空基礎${letter(weekday)}", "架空教員S", "架空室10$weekday")
                    1 -> {
                        lesson(1, subject(weekday, prefix), "架空教員${letter(weekday)}", "架空室20$weekday")
                        lesson(3, "架空演習$weekday", "架空教員F", "架空室F")
                        lesson(5, "架空実習$weekday", "架空教員G", "架空室G")
                    }
                    else -> if (weekday == 1) {
                        lesson(1, "架空選択X・架空選択Y", "架空教員X・架空教員Y", "架空室X・架空室Y", step = 3.0)
                    } else {
                        lesson(1, "とても長い名前の架空科目と架空総合実験演習", "架空教員甲乙丙丁戊己庚辛壬癸", "架空総合実験棟三階大演習室", step = 3.0)
                    }
                }
            }
        }
        page.vertical(right, 100.0, 280.0)
        return syntheticPdf(page)
    }

    val examTimes = listOf("8:50~9:35", "9:50~10:35", "10:50~11:35", "11:50~12:35", "13:20~14:05", "14:20~15:05")

    /** Two exams a day for 2-CN and 2-ES. */
    fun examPdf(
        days: List<LocalDate> = (0L..3L).map { examMonday.plusDays(it) },
        prefix: String = "架空試験",
        additions: SyntheticPage.() -> Unit = {},
    ): ByteArray {
        val page = SyntheticPage(width = 850.0, height = 650.0)
        fun write(text: String, x: Double, y: Double) = page.write(text, x, y, step = 3.0, height = 4.0)
        val classes = listOf("2-CN", "2-ES")
        val right = 90.0 + classes.size * 240
        val bottom = 170.0 + days.size * 45
        write("令和${days.first().schoolYear - 2018}年度試験時間割", 20.0, 20.0)
        for ((column, name) in classes.withIndex()) {
            write(name, 200.0 + column * 240, 110.0)
            for (period in 0 until 6) write("${period + 1}", 108.0 + (column * 6 + period) * 40, 150.0)
        }
        for (index in 0..classes.size * 6) page.vertical(90.0 + index * 40, 170.0, bottom)
        page.vertical(0.5, 170.0, bottom)
        for (index in 0..days.size) page.horizontal(170.0 + index * 45, 0.5, right)
        for ((row, day) in days.withIndex()) {
            val y = 182.0 + row * 45
            write("${day.monthValue}月${day.dayOfMonth}日(${day.kanji()})", 12.0, y)
            for (column in classes.indices) for (period in listOf(1, 3)) {
                val x = 94.0 + (column * 6 + period - 1) * 40
                write("$prefix${row + 1}$period", x, y)
                write("架空教員T", x, y + 9)
                write("架空試験室", x, y + 18)
            }
        }
        examTimes.forEachIndexed { index, time -> write("${index + 1}時限目$time", 20.0, 500.0 + index * 16) }
        page.additions()
        return syntheticPdf(page)
    }

    /** The five days of a week for the seventeen classes; 2_CN has one lesson a day in period 1. */
    fun returnPdf(monday: LocalDate = returnMonday, prefix: String = "架空返却"): ByteArray {
        val page = SyntheticPage(width = 1800.0, height = 1000.0)
        fun write(text: String, x: Double, y: Double, step: Double = 4.0) = page.write(text, x, y, step, height = 4.0)
        val days = (0L..4L).map { monday.plusDays(it) }
        write("令和${monday.schoolYear - 2018}年度試験返却時間割", 20.0, 20.0)
        for ((index, day) in days.withIndex()) {
            write("${day.monthValue}/${day.dayOfMonth}", 150.0 + index * 320, 70.0)
            for (period in 0 until 8) write("${period + 1}", 150.0 + (index * 8 + period) * 40, 100.0)
        }
        val departments = listOf("CN", "ES", "IT")
        val groups = listOf("1" to listOf("1", "2", "3")) + (2..5).map { "$it" to departments } + ("AI" to listOf("1", "2"))
        var row = 0
        for ((grade, classes) in groups) {
            write(grade, 30.0, 132.0 + (row + classes.size / 2) * 25)
            for (name in classes) {
                if (grade == "2" && name == "CN") for (index in days.indices) {
                    val x = 142.0 + index * 320
                    val y = 120.0 + row * 25
                    write("$prefix${index + 1}", x, y + 3, step = 3.0)
                    write("架空教員R", x, y + 10, step = 3.0)
                    write("架空返却室", x, y + 17, step = 3.0)
                }
                write(name, 124.0, 132.0 + row++ * 25)
            }
        }
        for (index in 0..40) page.vertical(140.0 + index * 40, 110.0, 545.0)
        page.vertical(110.0, 110.0, 545.0)
        for (index in 0..17) page.horizontal(120.0 + index * 25, 0.5, 1740.0)
        write("${days[0].monthValue}月${days[0].dayOfMonth}日の時間割は以下のとおりです。", 1300.0, 650.0)
        write("${days[1].monthValue}月${days[1].dayOfMonth}日~${days[4].dayOfMonth}日は通常の授業日どおりの授業時間です。", 1300.0, 670.0)
        val times = listOf(
            "8:50~9:30", "9:40~10:20", "10:30~11:10", "11:20~12:00", "12:50~13:30", "13:40~14:20", "14:30~15:10", "15:20~16:00",
        )
        times.forEachIndexed { index, time -> write("${index + 1}時限目$time", 20.0, 775.0 + index * 15) }
        return syntheticPdf(page)
    }

    val changeHeaders = listOf("学 年", "学科・クラス", "月日", "曜日", "時限", "変更内容", "科目(担当教員)")

    fun changeRow(grade: String, classes: String, day: LocalDate, period: Int, kind: String, subject: String) =
        listOf(grade, classes, "${day.year}/${day.monthValue}/${day.dayOfMonth}", day.kanji(), "$period", kind, subject)

    /**
     * For 2_CN: another subject in periods 1 and 2 of [changedDay], a cancelled third period on the day after
     * and an extra lesson on Tuesday. One row names a sixth grade, which stays unconfirmed (確認待ち).
     */
    fun changesXlsx(changedDay: LocalDate = monday.addingDays(2), replacement: String = "架空代替科目"): ByteArray = syntheticWorkbook(
        listOf(
            changeHeaders,
            changeRow("2", "CN", changedDay, 1, "変更", "$replacement(架空教員H)"),
            changeRow("2", "CN", changedDay, 2, "変更", "$replacement(架空教員H)"),
            changeRow("2", "CN", changedDay.addingDays(1), 3, "休講", "架空演習${changedDay.addingDays(1).dayOfWeek.value}"),
            changeRow("2", "CN", monday.addingDays(1), 7, "補講", "架空補講科目(架空教員K)"),
            changeRow("6", "全", monday.addingDays(3), 1, "変更", "架空未確定科目"),
        ),
    )

    // Network

    /** Every public and signed-in response. Requests for anything else fail. */
    fun network(): ScriptedNetwork = ScriptedNetwork().apply {
        addEvents()
        addAccountData()
        addStatus()
    }

    fun revision(name: String) = (name.filter(Char::isLetterOrDigit) + "0".repeat(43)).take(43)
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun bytes(value: JsonElement) = value.toString().encodeToByteArray()
    private val json = mapOf("Content-Type" to "application/json")

    fun eventsJson(year: Int = today.schoolYear, title: String = "架空学校行事"): ByteArray = bytes(
        buildJsonObject {
            put("version", "v2")
            put("schoolYear", year)
            put("sourcePdfSha256", "a".repeat(64))
            putJsonArray("events") {
                if (year == today.schoolYear) {
                    event("sample-today", title, "行事（授業あり）", today)
                    event("sample-swap", "月曜日授業", "曜日振替", swappedDay, weekday = 1)
                    event("sample-exam", "架空試験期間", "テスト", examMonday, examMonday.addingDays(3))
                    event("sample-return", "架空試験返却", "テスト返却", returnMonday, returnMonday.addingDays(4))
                }
                event("sample-start", "架空始業行事", "行事メモ", LocalDate.of(year, 4, 1))
            }
        },
    )

    private fun JsonArrayBuilder.event(
        id: String, title: String, tag: String, start: LocalDate, end: LocalDate = start, weekday: Int? = null,
    ) = addJsonObject {
        put("eventId", id)
        put("title", title)
        put("tag", tag)
        putJsonArray("ranges") {
            addJsonObject {
                put("startDate", start.iso8601)
                put("endDate", end.iso8601)
            }
        }
        if (weekday != null) putJsonObject("timetable") {
            put("type", "weekday")
            put("weekday", weekday)
        }
    }

    fun ScriptedNetwork.addEvents(year: Int = today.schoolYear, title: String = "架空学校行事") {
        val body = eventsJson(year, title)
        val now = Instant.now()
        answer("$API/events?schoolYear=$year&format=v2", body, "W/\"${hash(body)}\"", json)
        val status = buildJsonObject {
            put("version", "v1")
            put("schoolYear", year)
            put("dataVersion", "sha256-" + hash(body))
            put("adoptedSourcePdfSha256", "a".repeat(64))
            put("status", "matched")
            put("lastSuccessfulStatus", "matched")
            put("lastSuccessAt", now.minusSeconds(3600).toString())
            put("lastAttemptAt", now.minusSeconds(3600).toString())
            put("nextAttemptAt", now.plusSeconds(86_400).toString())
            put("checking", false)
            put("stale", false)
        }
        answer("$API/events/source-status?schoolYear=$year&format=v2") {
            HttpResponse(200, json, bytes(status))
        }
    }

    /** Links to mark as favourites; "sample-hidden" is meant to be hidden in the test. */
    val favoriteLinks = listOf("sample-2", "sample-5")

    fun ScriptedNetwork.addAccountData() {
        revisionAndBody("mapping-revision", "mappings/current", "X-Mapping-Revision", mappingZip(), "application/zip",
            mapOf("X-Mapping-Version" to "sample-1"))
        for (access in listOf("public", "campus")) {
            val path = "v2/links/$access"
            revisionAndBody("$path/revision", path, "X-Links-Revision", linksJson(access))
        }
        revisionAndBody("timetable-times-revision", "timetable-times", "X-Timetable-Times-Revision", timesJson())
        revisionAndBody("v2/syllabus/revision", "v2/syllabus", "X-Syllabus-Revision", syllabusJson())
    }

    private fun ScriptedNetwork.revisionAndBody(
        revisionPath: String, path: String, header: String, body: ByteArray, type: String = "application/json",
        extra: Map<String, String> = emptyMap(),
    ) {
        val revision = revision(revisionPath)
        answer("$API/$revisionPath", ByteArray(0), "\"$revision\"")
        answer("$API/$path", body, "\"${hash(body)}\"", mapOf("Content-Type" to type, header to revision) + extra)
    }

    private fun mappingZip(): ByteArray {
        fun JsonArrayBuilder.rule(alias: String, fullName: String) = addJsonObject {
            put("alias", alias)
            put("fullName", fullName)
        }
        val mappings = buildJsonObject {
            putJsonArray("subjects") { rule("架空演習3", "架空総合演習") }
            putJsonArray("teachers") { rule("架空教員F", "架空教員 花子") }
            putJsonArray("rooms") { rule("架空室F", "架空演習室（架空棟2階）") }
            putJsonArray("teacherContexts") {}
        }.toString()
        val manifest = buildJsonObject {
            put("schemaVersion", 2)
            put("version", "sample-1")
            put("publishedAt", "2026-04-01T00:00:00Z")
            putJsonObject("mappings") {
                put("sha256", hash(mappings.encodeToByteArray()))
                put("bytes", mappings.encodeToByteArray().size)
            }
        }.toString()
        return syntheticZip("manifest.json" to manifest, "mappings.json" to mappings)
    }

    private fun linksJson(access: String): ByteArray {
        val colors = listOf("sky", "emerald", "amber", "rose", "indigo", "teal")
        fun JsonArrayBuilder.link(id: String, category: String, label: String, order: Int) = addJsonObject {
            put("id", id)
            put("categoryId", category)
            put("label", label)
            put("href", "https://example.invalid/$id")
            put("color", colors[order % colors.size])
            put("visible", true)
            put("sortOrder", order)
            put("recommended", order <= 2)
            put("recommendationOrder", order)
            putJsonArray("searchAliases") { add("架空別名$order") }
            put("searchTerms", "$label|sample$order")
        }
        return bytes(
            buildJsonObject {
                put("version", "v2")
                put("access", access)
                put("linksVersion", "sha256-" + "a".repeat(64))
                putJsonArray("categories") {
                    listOf("sample-study" to "架空の学習", "sample-life" to "架空の生活").forEachIndexed { index, (id, label) ->
                        if ((index == 0) != (access == "public")) return@forEachIndexed
                        addJsonObject {
                            put("id", id)
                            put("label", label)
                            put("sortOrder", index)
                            putJsonArray("buttons") {
                                val first = index * 3 + 1
                                link(if (index == 0) "status" else "sample-$first", id, "架空リンク$first", first)
                                link("sample-${first + 1}", id, "架空リンク${first + 1}", first + 1)
                                if (index == 0) link("sample-3", id, "とても長い名前を持つ架空の学習支援サービスの入口", 3)
                                else link("sample-hidden", id, "架空の非表示リンク", 6)
                            }
                        }
                    }
                }
            },
        )
    }

    /** Different from the printed 45 minutes, so that a test can tell where a time came from. */
    private fun timesJson(): ByteArray = bytes(
        buildJsonObject {
            put("schemaVersion", 1)
            putJsonArray("days") {
                for (offset in 0..4) addJsonObject {
                    put("date", monday.addingDays(offset).iso8601)
                    putJsonArray("periods") {
                        for (period in 1..8) addJsonObject {
                            put("period", period)
                            put("start", "%02d:51".format(7 + period))
                            put("end", "%02d:36".format(8 + period))
                        }
                    }
                }
            }
        },
    )

    private fun syllabusJson(): ByteArray = bytes(
        buildJsonObject {
            put("schemaVersion", 2)
            put("schoolId", 39)
            putJsonArray("departments") {
                addJsonObject {
                    put("departmentId", "49")
                    put("openingYear", today.schoolYear)
                    putJsonArray("subjects") {
                        for (weekday in 1..5) addJsonObject {
                            put("subjectCode", "900$weekday")
                            put("linkParameter", "subject_code")
                            put("name", subject(weekday))
                            put("category", "専門")
                            put("requirement", "必修")
                            putJsonArray("grades") { add(2) }
                            putJsonArray("quarters") { add("3Q") }
                            put("linkYear", today.schoolYear)
                            putJsonArray("teachers") { add("架空教員 花子") }
                        }
                    }
                }
            }
        },
    )

    /** The links service is unavailable; everything else works. */
    fun ScriptedNetwork.addStatus(incidentService: String? = null) {
        fun JsonObjectBuilder.affected(state: String) = putJsonArray("affected_resources") {
            addJsonObject {
                put("status_page_resource_id", requireNotNull(incidentService))
                put("status", state)
            }
        }
        fun JsonArrayBuilder.reference(id: String, type: String) = addJsonObject {
            put("id", id)
            put("type", type)
        }

        fun page(): ByteArray = bytes(
            buildJsonObject {
                putJsonObject("data") {
                    put("id", "267223")
                    put("type", "status_page")
                    putJsonObject("attributes") { put("aggregate_state", "operational") }
                    putJsonObject("relationships") {
                        putJsonObject("resources") { putJsonArray("data") { resource("9028864"); resource("9028865") } }
                        if (incidentService != null) putJsonObject("status_reports") {
                            putJsonArray("data") {
                                reference("active", "status_report")
                                reference("ended", "status_report")
                            }
                        }
                    }
                }
                putJsonArray("included") {
                    if (incidentService != null) {
                        for ((id, state) in listOf("active" to "downtime", "ended" to "resolved")) {
                            addJsonObject {
                                put("id", id)
                                put("type", "status_report")
                                putJsonObject("attributes") {
                                    put("title", if (id == "active") "架空障害A" else "架空障害B")
                                    put("aggregate_state", state)
                                    put("starts_at", "2026-04-01T00:00:00Z")
                                    affected(state)
                                }
                                putJsonObject("relationships") {
                                    putJsonObject("status_updates") {
                                        putJsonArray("data") {
                                            reference("$id-start", "status_update")
                                            if (id == "ended") reference("$id-end", "status_update")
                                        }
                                    }
                                }
                            }
                            for (phase in if (id == "ended") listOf("start", "end") else listOf("start")) {
                                addJsonObject {
                                    put("type", "status_update")
                                    put("id", "$id-$phase")
                                    putJsonObject("attributes") {
                                        val resolved = phase == "end"
                                        put("message", if (resolved) "架空復旧B" else if (id == "active") "架空停止A" else "架空停止B")
                                        put("published_at", if (resolved) "2026-04-01T00:06:00Z" else "2026-04-01T00:00:00Z")
                                        affected(if (resolved) "resolved" else "downtime")
                                    }
                                }
                            }
                        }
                    }
                    for ((id, name) in listOf("9028864" to "架空API", "9028865" to "架空認証")) resource(id) {
                        putJsonObject("attributes") {
                            put("resource_type", "Monitor")
                            put("public_name", name)
                            put("status", "operational")
                            put("availability", 0.9987)
                            putJsonArray("status_history") {
                                for (back in 29 downTo 0) addJsonObject {
                                    put("day", today.addingDays(-back).iso8601)
                                    put("status", if (back == 6) "recovered" else "operational")
                                    put("downtime_duration", if (back == 6) 360 else 0)
                                }
                            }
                        }
                    }
                }
            },
        )
        val type = mapOf("Content-Type" to "application/json")
        answer("https://status.n624.jp/index.json") { HttpResponse(200, type, page()) }
        functional("$API/status", "takupoke-api", listOf("events", "links", "mappings", "timetable-times"), unavailable = "links")
        functional("https://takuma-gakunin.n624.jp/status", "takunin", listOf("database", "oidc"))
    }

    private fun JsonArrayBuilder.resource(id: String, more: JsonObjectBuilder.() -> Unit = {}) = addJsonObject {
        put("id", id)
        put("type", "status_page_resource")
        more()
    }

    private fun ScriptedNetwork.functional(url: String, service: String, features: List<String>, unavailable: String? = null) =
        answer(url) {
            val now = Instant.now()
            val body = buildJsonObject {
                put("schemaVersion", 1)
                put("service", service)
                put("checkedAt", now.minusSeconds(30).toString())
                put("validUntil", now.plusSeconds(600).toString())
                putJsonArray("features") {
                    for (feature in features) addJsonObject {
                        put("id", feature)
                        put("state", if (feature == unavailable) "unavailable" else "ok")
                        put("checkedAt", now.minusSeconds(30).toString())
                        put("validUntil", now.plusSeconds(600).toString())
                    }
                }
            }
            HttpResponse(200, mapOf("Content-Type" to "application/json"), bytes(body))
        }
}
