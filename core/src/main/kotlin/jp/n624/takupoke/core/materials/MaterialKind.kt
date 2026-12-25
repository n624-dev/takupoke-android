package jp.n624.takupoke.core.materials

import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.Serializable

@Serializable
enum class MaterialKind {
    timetable, events, changes;

    val rawValue: String get() = name
    val title: String
        get() = when (this) {
            timetable -> tr("通常時間割")
            events -> tr("学校行事")
            changes -> tr("時間割変更")
        }
    val fileExtension: String get() = if (this == changes) "xlsx" else "pdf"
}
