package jp.n624.takupoke.core.events

import jp.n624.takupoke.core.pdf.PDFEventClassification
import jp.n624.takupoke.core.pdf.PDFEventClassification.EventType
import jp.n624.takupoke.core.pdf.PDFSchoolEvent

/** The events in the form the timetable uses; every date range becomes one entry. */
val SchoolEventsPayload.projectedEvents: List<PDFSchoolEvent>
    get() = events.map { item ->
        val classification = when (item.tag) {
            "授業なし" -> PDFEventClassification(EventType.noClass)
            "行事（授業なし）" -> PDFEventClassification(EventType.schoolEventNoClass)
            "補講日" -> PDFEventClassification(EventType.supplementary)
            "曜日振替" -> PDFEventClassification(
                EventType.weekdayOverride,
                scheduleDay = SchoolEventsPayload.replacementWeekday(item.title, item.timetable),
            )
            else -> PDFEventClassification(EventType.special)
        }
        val severalDays = item.endDate != item.startDate
        PDFSchoolEvent(
            date = item.startDate, scope = "全クラス", title = item.title, page = 0,
            endDate = item.endDate.takeIf { severalDays },
            periodEvidence = "学校行事API".takeIf { severalDays },
            classification = classification, apiTag = item.tag,
        )
    }
