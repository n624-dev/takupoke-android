package jp.n624.takupoke.core.common

import jp.n624.takupoke.core.l10n.tr

@Suppress("EnumEntryName")
enum class MainColor(val rawValue: String, private val key: String) {
    systemDefault("default", "デフォルト"),
    blue("blue", "青"),
    green("green", "緑"),
    yellow("yellow", "黄色"),
    orange("orange", "オレンジ"),
    red("red", "赤"),
    pink("pink", "ピンク"),
    purple("purple", "紫");

    val title: String get() = tr(key)

    companion object {
        const val storageKey = "mainColor"
        fun of(rawValue: String?): MainColor = entries.firstOrNull { it.rawValue == rawValue } ?: systemDefault
    }
}
