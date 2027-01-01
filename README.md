# たくポケ Android

時間割・変更・学校行事を確認する非公式Androidアプリです。学校の公式サービスではありません。重要な予定は学校の原資料でも確認してください。

## 機能

- 通常時間割・試験・試験返却のPDFと時間割変更のXLSXを、端末内で解析します。
- クラス別の今日の予定と週間時間割に、変更・試験・学校行事・個人予定を重ねて表示します。
- カウントダウン、ホーム画面ウィジェット、更新と予定の通知があります。
- 「学習」タブで、自分の学科と学年のシラバスを見たり、科目とリンクをまとめて検索したりできます。
- リンク一覧とシラバスはログインなしで自動取得し、授業時刻は学校アカウントで取得します。
- 科目・教員・教室の正式名称を、シラバスと時間割PDFの注記から端末内で調べて表示します。
- 日本語と英語に対応しています。

すべての機能とiOS版との違いは[機能一覧とiOSとの対応](FEATURES.md)にあります。

Android 10（API 29）以降が必要です。ファイルはAndroid標準のファイル選択から、OneDriveなどの提供元を通して読み取ります。クラウドの更新が届くまで遅れることがあります。元のファイルは編集・削除しません。

## インストール・更新

[最新版の配布ページ](https://github.com/n624-dev/takupoke-android/releases/latest)から署名済みAPKを取得し、端末で開いて案内に従ってください。以前の版に上書きして更新できます。配布ページにはSHA-256確認用ファイルもあります。

初めて入れる方、警告が出た方は、[インストールと更新の手順](INSTALL.md)をご覧ください。

配布前に、単体テスト、lint、Android 10と16のエミュレータでのテスト、最適化した配布用ビルドの起動確認を行っています。学校アカウント・OneDrive・通知・バックグラウンド更新は、実機では確認していません。

## 開発・テスト

Kotlin / Jetpack Compose。JDK 21、Android SDK 36、Gradle Wrapperを使用します。Android Studioでこのディレクトリを開くか、SDKを設定して実行してください。

```sh
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :app:connectedDebugAndroidTest
./gradlew :app:assembleRelease
```

リリースビルドは環境変数 `TKPK_KEYSTORE`、`TKPK_STORE_PASSWORD`、`TKPK_KEY_ALIAS`、`TKPK_KEY_PASSWORD` を設定した場合だけ配布用鍵で署名します。未設定なら未署名です。鍵・パスワードをコミットしないでください。バージョンは `TKPK_VERSION_NAME`、`TKPK_VERSION_CODE` で指定できます。

手動の「Signed Android release」Actionsは、同じコミットの全検証成功を確認してから署名APKとSHA-256をGitHub Releasesへ公開します。配布ページの説明には `RELEASE_NOTES.md` を使うので、先に更新してください。署名情報はGitHub Secretsで管理し、実行後の一時ファイルを削除します。配布鍵は将来の更新にも必要なので、リポジトリ外で安全にバックアップしてください。

GitHub Actionsで単体テスト、lint、debug/releaseビルド、API 29 / 36のエミュレータテストを実行します。最適化したreleaseビルドも、通信を切ったエミュレータで起動して主な画面を開きます。テスト資料はコードで生成した架空データです。テスト用アプリはHTTP通信を拒否するトランスポートへ置き換え、学校サイト・本番API・実アカウントへ接続しません。

Actionsの永続キャッシュと成果物のアップロードは使用しません。ジョブ中のGradleファイルはrunnerの一時領域に置き、成功・失敗時とも削除します。実行ログとテスト要約はGitHubの標準実行履歴で確認できます。

手動の「Android screenshots」Actionsで、架空の資料を入れたオフラインのテスト用アプリの画面とウィジェットを撮影できます。学校資料や学校アカウントは使いません。

画像はチェックサム付きの分割Base64として実行ログだけに出力します。永続キャッシュやartifactを作らず、runner上の画像も終了時に削除します。画像の復元は撮影ジョブのログを取得して `node scripts/screenshot-transfer.mjs decode JOB_LOG PRIVATE_OUTPUT_DIRECTORY` で行えます。画像と取得ログはリポジトリ外またはGit除外した `private/` 以下へ保存してください。

## 認証

OIDC public client `takupoke-android`、callback `jp.n624.takupoke.android:/oauth/callback`、PKCE S256、scopeは `openid` と、取得する項目に応じた `mapping.read`・`links.read` を使用します。認証サービス側にこのクライアント登録が必要です。アプリにクライアント秘密鍵や学校パスワードを含めません。

## データとライセンス

学校資料・リンク・授業時刻・シラバス・通知履歴はAndroidバックアップ対象外のアプリ専用領域へ保存し、4月・10月の切り替え後の実行時に削除します。読み取り権限も解除します。個人設定・公開学校行事・提供元の原本は保持します。

学校資料、内部文書、認証情報、署名鍵は公開ソースに含めません。プロジェクト自体のライセンスは未選定です。依存ライブラリのライセンスとNOTICEはアプリの「このアプリについて」で確認できます。
