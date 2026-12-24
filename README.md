# OpenMausBot Android

English | [日本語](README.ja.md)

Native Android client (Kotlin + Jetpack Compose) for **OpenMausBot**.  
Pair with your PC OpenMausBot or cloud host to use chat, approval cards, question cards, voice calls, PC/browser control, routines, and connected apps from your smartphone.

## Fork & License Notice

This repository is an independent fork of [milind-soni/OpenMausBot](https://github.com/milind-soni/OpenMausBot), distributed under the **Apache License 2.0** (see [LICENSE](LICENSE)).

Key modifications in this fork compared to upstream:
- Aligned UI, themes, bot avatars, department roster ordering, and chat interactions with the PC client
- Added Japanese localization alongside English and language-aware pairing/settings screens
- Enabled R8 release minification with ProGuard/R8 keep rules and automated signed APK release workflows

## Screenshots

| Home (Light) | Home (Dark) | Chat (Light) | Chat (Dark) |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/roster-light.png" width="200" alt="Home screen in light mode"> | <img src="docs/screenshots/roster-dark.png" width="200" alt="Home screen in dark mode"> | <img src="docs/screenshots/chat-light.png" width="200" alt="Chat screen in light mode"> | <img src="docs/screenshots/chat-dark.png" width="200" alt="Chat screen in dark mode"> |

_Rendered from `ScreenshotTest` using synthetic sample data._

## Features

- **Chat & Threads**: Real-time SSE streaming, thread management, file attachments, and markdown/code rendering
- **Interactive Cards**: Approval cards, question cards, and action proposals
- **Voice & Calls**: Voice input and voice call support
- **Device & App Integration**: PC/browser control, routines, and connected app management
- **Connection & Background Sync**: QR code pairing, mDNS (NSD) local discovery, connection profile management, and persistent foreground service

## Module Structure

- `:core` — Network communication (REST / SSE), connection failover, pairing parser, and state management (`MausStore`)
- `:app` — Jetpack Compose UI, Android Keystore encrypted token storage, DataStore connection profile management, mDNS (NSD) discovery, persistent Foreground Service, QR code scanning, local notifications, and share target

## Build & Test

```bash
./gradlew :core:test :app:testPlayDebugUnitTest :app:testSideloadDebugUnitTest
./gradlew :app:assembleSideloadDebug :app:assemblePlayDebug
./gradlew :app:assembleSideloadRelease
./gradlew :app:bundlePlayRelease
```

For release builds and signing configuration, see [docs/ANDROID_RELEASE.md](docs/ANDROID_RELEASE.md).

## License

Licensed under the [Apache License 2.0](LICENSE).
