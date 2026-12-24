# OpenMausBot Android Client

[English](README.md) | 日本語

**OpenMausBot** の Android ネイティブクライアント（Kotlin + Jetpack Compose）です。  
PC 版 OpenMausBot / クラウドホストとペアリングし、チャット・承認カード・質問カード・音声通話・PC/ブラウザ操作・ルーチン・連携アプリをスマートフォンから操作できます。

## フォーク・ライセンスについて

本リポジトリは [milind-soni/OpenMausBot](https://github.com/milind-soni/OpenMausBot) の独自フォークであり、**Apache License 2.0**（[LICENSE](LICENSE)）のもとで公開されています。

フォーク元からの主な変更点：
- UI・テーマ・ボットアバター・部署並び順・チャット操作を PC 版と統一
- 日本語ローカライズ（英語との切替対応）および設定・ペアリング画面の改善
- R8 リリース最適化（難読化・縮小）および署名済み APK の自動リリースワークフロー整備

## スクリーンショット

| ホーム（ライト） | ホーム（ダーク） | チャット（ライト） | チャット（ダーク） |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/roster-light.png" width="200" alt="ホーム画面（ライトモード）"> | <img src="docs/screenshots/roster-dark.png" width="200" alt="ホーム画面（ダークモード）"> | <img src="docs/screenshots/chat-light.png" width="200" alt="チャット画面（ライトモード）"> | <img src="docs/screenshots/chat-dark.png" width="200" alt="チャット画面（ダークモード）"> |

_※ `ScreenshotTest` のテスト用サンプルデータから生成した画面です（実際の会話・個人データは含まれません）。_

## 主な機能

- **チャット・スレッド**: SSE によるリアルタイム応答、スレッド管理、ファイル添付、Markdown 表示
- **インタラクティブカード**: 承認カード・質問カード・アクション提案の操作
- **音声通話・音声入力**: 通話および音声入力のサポート
- **連携機能**: PC/ブラウザ操作、ルーチン、連携アプリの管理
- **接続・常時同期**: QR コードペアリング、mDNS（NSD）ローカル探索、接続プロファイル管理、常時接続 Foreground Service

## モジュール構成

- `:core` — ネットワーク通信（REST / SSE）、接続フェイルオーバー、ペアリングパーサー、状態管理（`MausStore`）
- `:app` — Jetpack Compose UI、Android Keystore 暗号化トークン保存、DataStore 接続プロファイル管理、mDNS（NSD）探索、常時接続 Foreground Service、QR コードスキャン、ローカル通知、共有受信

## ビルド・テスト

```bash
./gradlew :core:test :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest
./gradlew :app:assembleSideloadDebug :app:assemblePlayDebug
./gradlew :app:assembleSideloadRelease
./gradlew :app:bundlePlayRelease
```

詳細なリリース手順・署名設定は [docs/ANDROID_RELEASE.md](docs/ANDROID_RELEASE.md) を参照してください。

## ライセンス

[Apache License 2.0](LICENSE) に準拠します。
