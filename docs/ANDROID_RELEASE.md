# Android APK リリース手順

このリポジトリは GitHub Actions (`.github/workflows/android-release.yml`) を使って Android APK をビルドし、GitHub Releases へ自動公開できる構成になっています。

## 1. 署名用 Keystore の準備（初回のみ）

ローカル環境でリリース署名用 Keystore を生成します。

```bash
keytool -genkeypair -v \
  -keystore openmausbot-release.jks \
  -alias openmausbot \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000
```

Base64 文字列に変換します（macOS / Linux）:

```bash
base64 -i openmausbot-release.jks | tr -d '\n'
```

## 2. GitHub Secrets の登録

GitHub リポジトリの **Settings > Secrets and variables > Actions** に以下を登録します:

| Secret 名 | 内容 |
| --- | --- |
| `SIGNING_KEY_BASE64` | Base64 エンコードした `.jks` ファイル |
| `KEYSTORE_PASSWORD` | Keystore のパスワード |
| `KEY_ALIAS` | 鍵のエイリアス名（例: `openmausbot`） |
| `KEY_PASSWORD` | 鍵のパスワード |

> **Note**: Secrets が未設定の場合でも、ワークフローは未署名の Release APK (`app-release-unsigned.apk`) を生成してテスト・リリース確認できます。

## 3. リリース方法

### 方法 A: タグをプッシュして自動リリース
```bash
git tag v0.1.0
git push origin v0.1.0
```
GitHub Actions が自動でテスト → Release APK ビルド → GitHub Releases 公開を実行します。

### 方法 B: GitHub Actions から手動実行
1. GitHub の **Actions** タブを開く
2. **Android APK Release** を選択
3. **Run workflow** をクリックし、`version_name` と `version_code` を指定して実行

## 4. ローカルビルド

```bash
./gradlew :core:test :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest --console=plain
./gradlew :app:lintVitalSideloadRelease :app:assembleSideloadRelease --console=plain
```

## 5. リリースビルド最小スモークテスト

R8（`isMinifyEnabled = true` / `isShrinkResources = true`）で難読化・縮小された
APK を公開前に実機で確認する。JVM 単体テストでは keep ルール漏れを検出できないため、
以下の最小手順を必ず実施する。

1. ビルド成果物をインストールする（署名済み: `app/build/outputs/apk/sideload/release/app-sideload-release.apk`、未署名: `app-sideload-release-unsigned.apk` を署名してから）。
   ```bash
   adb install -r app/build/outputs/apk/sideload/release/app-sideload-release.apk
   ```
2. アプリを起動し、PC 版とペアリングする（QR または接続 URL）。ロスターにボット・部署・ルームが表示されること。
3. ボットとのチャットを開き、1 通送信して返信が SSE ストリーム経由で表示されること（`SerializationException` が発生しないこと）。ルーム／部署チャットも 1 件開いて表示を確認する。
4. 設定 →「接続」が「接続済み」になり、「再接続」が動作すること。相対時刻（今日の時刻／昨日など）が画面表示中に更新されること。
5. 音声通話を開始し、`RECORD_AUDIO` を許可した場合に通話画面がクラッシュせず表示・終話できること。許可しない場合はクラッシュせず権限エラーが表示されること。
6. 設定 → Android Connector でカレンダー／連絡先を許可し、一覧取得が成功すること（キャンセル済み予定が表示されないこと、`%` / `_` を含む検索語でクラッシュしないこと）。
7. 問題発生時は `adb logcat -s OpenMausSse` で SSE デコード失敗の `kind`・例外クラス名だけを確認する（メッセージ本文や秘密情報は出力されない）。設定画面の「ストリーム診断」にも失敗件数と直近の種別が表示される。

## 6. ダウンロードした APK の検証（SHA-256）

GitHub Release には APK と `OpenMausBot-Android-<version>.apk.sha256` が添付され、
Release 本文にもチェックサムが記載される。インストール前に一致を確認する。

```bash
# Linux
sha256sum -c OpenMausBot-Android-0.11.22.apk.sha256

# macOS
shasum -a 256 -c OpenMausBot-Android-0.11.22.apk.sha256
```

チェックサムは `sha256sum <apk>` の形式（ハッシュ + スペース + ファイル名）で、
APK と同じディレクトリに置いて実行する。APK を改変・再署名した場合は一致しない。

## 7. AAB（Play Store 用）ビルドのメモ

`app/build.gradle.kts` には `bundle { language { enableSplit = false } }` を設定済み。
アプリ内の言語切替（日本語／英語）を Play の言語 split に奪われないように、
全言語を base モジュールに残す。

```bash
./gradlew :app:bundlePlayRelease --console=plain
# app/build/outputs/bundle/playRelease/app-play-release.aab
```

- 署名は APK と同じ `signingConfig`（keystore.properties / 環境変数）を使う。未設定なら未署名 AAB ができる。
- APK リリースワークフロー（`.github/workflows/android-release.yml`）は `assembleSideloadRelease` をビルドして GitHub Releases へ公開する。
- AAB を Play にアップロードする前に、上記 §5 のスモークテストを APK で実施し、`bundletool` で生成した APK でも同様に確認する。
