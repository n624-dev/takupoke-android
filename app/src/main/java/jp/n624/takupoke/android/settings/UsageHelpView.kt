package jp.n624.takupoke.android.settings

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import jp.n624.takupoke.android.shell.FormScreen
import jp.n624.takupoke.android.shell.ListRow
import jp.n624.takupoke.android.shell.LocalNavigator
import jp.n624.takupoke.android.shell.NavigationRow
import jp.n624.takupoke.android.shell.Section
import jp.n624.takupoke.core.l10n.tr

@Suppress("EnumEntryName")
enum class UsageHelpTopic {
    gettingStarted, timetable, links, updates, troubleshooting;

    val title: String
        get() = when (this) {
            gettingStarted -> tr("はじめに")
            timetable -> tr("時間割を見る")
            links -> tr("リンクを使う")
            updates -> tr("更新と通知")
            troubleshooting -> tr("困ったとき")
        }
}

@Composable
fun UsageHelpView() {
    val navigator = LocalNavigator.current
    FormScreen(tr("使い方")) {
        Section {
            UsageHelpTopic.entries.forEach { topic ->
                NavigationRow(topic.title) { navigator.push("settings/help-topic") { UsageHelpTopicView(topic) } }
            }
        }
    }
}

@Composable
fun UsageHelpTopicView(topic: UsageHelpTopic) = FormScreen(topic.title) {
    when (topic) {
        UsageHelpTopic.gettingStarted -> GettingStarted()
        UsageHelpTopic.timetable -> Timetable()
        UsageHelpTopic.links -> Links()
        UsageHelpTopic.updates -> Updates()
        UsageHelpTopic.troubleshooting -> Troubleshooting()
    }
}

@Composable
private fun HelpSection(title: String, vararg texts: String) = Section(title) {
    texts.forEach { ListRow { Text(it) } }
}

@Composable
private fun GettingStarted() {
    Section {
        ListRow { Text(tr("「設定」→「初期設定」を開くと、次の1〜6をその場で順番に進められます。")) }
    }
    HelpSection(
        tr("1. データを取得する"),
        tr("リンク一覧とシラバスは自動で取得します。学内限定のデータは、学内ネットワークに接続しているときに取得します。"),
        tr("授業時刻は、たくポケの「設定」→「リンク・シラバス・授業時刻」で「学校アカウントで取得」を押して取得します。"),
        tr("科目・教員・教室の略称は、時間割ファイルとシラバスから正式名称がわかる場合に、正式名称で表示します。"),
    )
    Section(tr("2. OneDriveを準備する")) {
        ListRow { Text(tr("学習タブの「リンク」で「デンパポータル ファイル一覧」を開き、「ドキュメント」の右にある「⋯」から「OneDrive へのショートカットの追加」を選びます。追加先は「ショートカット」と「マイ ファイル」のどちらでも構いません。")) }
        OneDriveDeviceInstructions()
    }
    HelpSection(
        tr("3. 時間割ファイルを選ぶ"),
        tr("「設定」→「時間割ファイル」で通常時間割のPDFと時間割変更のExcelファイルを選びます。選択後、自動で解析します。"),
        tr("試験時間割・試験返却時間割のPDFは、手元にある場合に選んでください。"),
    )
    HelpSection(
        tr("4. クラスを選ぶ"),
        tr("「設定」→「クラス」で表示するクラスを選びます。時間割タブの「クラス」からも変更できます。"),
        tr("1年生は追加クラスと、芸術の選択科目も選べます。留学生向けの授業を見る場合は「留学生向けの授業も表示」をオンにします。"),
    )
    HelpSection(
        tr("5. 通知をオンにする"),
        tr("時間割変更や試験の更新を知らせてほしい場合は、「設定」→「通知」でオンにします。"),
    )
    HelpSection(
        tr("6. 学校行事を取得する"),
        tr("「設定」→「学校行事」で年度を確認し、「学校行事を取得」を押します。年度が空欄なら現在の学校年度を使います。"),
    )
}

@Composable
private fun Timetable() {
    HelpSection(
        tr("今日の予定"),
        tr("ホームに今日の授業と行事を表示します。授業を押すと詳細を確認できます。"),
        tr("「時間割を見る」を押すと、今日を含む週を開きます。終了した授業も表示されます。"),
    )
    HelpSection(
        tr("週の時間割"),
        tr("「前週」「翌週」で週を移動します。週の日付を押すと、カレンダーから移動先を選べます。"),
        tr("授業カードを押すと、科目・教員・教室・時刻を確認できます。連続する授業は1つのカードにまとめます。"),
    )
    HelpSection(
        tr("時間割変更"),
        tr("「変更」をオンにすると、時間割変更を反映して表示します。ホームの今日の予定にはいつも反映します。"),
        tr("週の時間割の下に変更一覧があります。「今日以降」「この週」「全件」で絞り込めます。"),
    )
    HelpSection(
        tr("個人予定"),
        tr("「設定」→「個人予定」で連携をオンにしてカレンダーを選ぶと、端末のカレンダーの予定を時間割に重ねて表示します。"),
        tr("授業と重なる予定は、時間に合わせた四角で上に重なります。始まりと終わりが授業とちょうど同じ予定は、授業を枠で囲みます（複数の授業にまたがる予定も同じです）。「個人予定」をオフにすると、授業の上には細い枠だけが残ります。四角や日付の下の予定を押すと、その日の予定をすべて確認できます。"),
        tr("始まりと終わりが授業とちょうど同じ予定は、「設定」→「個人予定」の「授業とぴったりの予定」で、枠の代わりに塗りつぶしにもできます。「ウィジェット」をオンにすると、「今日の予定」と「今週の時間割」のウィジェットにも表示します。"),
    )
}

@Composable
private fun Links() {
    HelpSection(
        tr("シラバス"),
        tr("学習タブの「シラバス」で、クラスの学科と学年の科目を確認できます。ほかの学年は上の切り替えで選びます。"),
        tr("時間割やホームの授業を押して「シラバスを開く」を選ぶと、その科目を開きます。"),
        tr("学科はクラスから決まります。「設定」→「シラバスの学科」で選んだ学科があれば、そちらを優先します。1年生は追加クラスで学科を選べます。"),
    )
    HelpSection(
        tr("リンクを開く"),
        tr("学習タブの「リンク」を開き、リンクを押します。検索欄から名前を探せます。"),
        tr("「設定」→「リンクの開き方」で、アプリ内かデフォルトのブラウザかを選びます。"),
        tr("リンクを長押しすると、設定と逆の開き方も選べます。アプリ内で開けるのはHTTPSのリンクです。"),
        tr("「設定」→「シラバスの学科」で入学年度に合う学科を選ぶと、高専Webシラバスをその学科・当年で開きます。選択しなければ元のリンクを開きます。"),
    )
    HelpSection(
        tr("お気に入り・色・非表示"),
        tr("リンクを長押しして「お気に入りに追加」「色を変更」「非表示」を選びます。お気に入りはホームにも表示されます。"),
        tr("非表示にしたリンクは、「リンク」の画面右上の非表示アイコンから「再表示」で戻せます。"),
    )
}

@Composable
private fun Updates() {
    HelpSection(
        tr("ファイルと学校行事"),
        tr("選択済みファイルは、起動時・アプリへ戻ったとき・表示中に変更が届いたときに確認します。内容が変わると自動で解析します。"),
        tr("取得済み年度の学校行事も自動で更新を確認します。"),
    )
    HelpSection(
        tr("リンク・シラバス・授業時刻"),
        tr("リンク一覧とシラバスは自動で更新します。授業時刻は、更新があるとホームに案内が出ます。案内を押し、「更新を確認」から学校アカウントで取得します。"),
    )
    HelpSection(
        tr("通知"),
        tr("「設定」→「通知」で、種類ごとにオン・オフを切り替えます。"),
        tr("時間割変更：今日以降の、選択中クラスに関係する変更を通知します。"),
        tr("試験・返却：選択済みPDFが更新され、解析に成功すると通知します。"),
        tr("初回の取り込みは通知せず、その後の変更を通知します。"),
    )
    HelpSection(
        tr("バックグラウンドの確認"),
        tr("アプリを開いていない間も更新を確認します。実行時期はAndroidが決めます。通信できないときや電池残量が少ないときは、確認が遅れます。"),
    )
    HelpSection(
        tr("4月・10月の切り替え"),
        tr("4月1日・10月1日の切替後、端末に保存した学校ファイル・解析結果・リンク一覧・シラバスの科目データ・授業時刻を削除します。"),
        tr("ファイルを選び直し、学校アカウントで授業時刻を取得し直してください。リンク一覧とシラバスは自動で取得し直します。クラスやお気に入りなどの個人設定は引き継ぎます。"),
    )
    HelpSection(
        tr("アプリの更新"),
        tr("「設定」→「このアプリについて」の「アプリの更新を確認」で、新しいバージョンがあるか調べます。"),
        tr("「配布ページを開く」からAPKファイルをダウンロードし、開いてインストールします。確認が出たら、ダウンロードに使ったアプリからのインストールを許可します。"),
        tr("そのまま上書きでインストールします。先にアンインストールすると、端末内のデータと設定が消えます。"),
    )
}

@Composable
private fun Troubleshooting() {
    HelpSection(
        tr("ファイルが更新されない"),
        tr("1. OneDriveを開いて、対象ファイルの同期状況を確認します。"),
        tr("2. OneDriveアプリで対象ファイルを一度開き、たくポケへ戻ります。"),
        tr("3. 読み取れない場合は「設定」→「時間割ファイル」で選び直します。"),
        tr("最新版が届く時期はOneDriveの同期状況によって異なります。"),
    )
    HelpSection(
        tr("解析に失敗する"),
        tr("「時間割ファイル」の「詳細を見る」でエラーを確認します。ファイルを確認した後、「解析する」を押してください。"),
        tr("失敗した場合も選択したファイルを保持し、前回の正常な結果があれば使い続けます。"),
    )
    HelpSection(
        tr("時間割変更の日付がおかしい"),
        tr("「時間割ファイル」→「時間割変更」の「詳細を見る」で補完年度を確認します。年のない日付に使う学校年度です。"),
        tr("空欄なら現在の学校年度を使います。2026年度の場合、1〜3月の日付は2027年として扱います。"),
        tr("年度を変更したら「解析する」を押します。"),
    )
    HelpSection(
        tr("ファイル選択が消えた"),
        tr("4月1日・10月1日の半期切替後は、ファイルの再選択が必要です。"),
        tr("「設定」→「初期設定」から、データの取得とファイルの選択をやり直せます。途中で「あとで設定」を押して終了できます。"),
    )
    HelpSection(
        tr("通知が届かない"),
        tr("1. 「設定」→「通知」で、受け取りたい種類がオンか確認します。"),
        tr("2. Androidの「設定」→「アプリ」→「たくポケ」で、通知を許可し、バックグラウンドの使用を制限していないことを確認します。"),
    )
}
