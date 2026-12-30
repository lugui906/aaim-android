# Aaim · Android (English | [中文](README.md))

**Aaim for Android**: a phone AI agent that sees the screen and taps buttons. Shares the `aim_*` tool lineage with [Aaim Desktop](https://github.com/lugui906/aaim-desktop), implemented in native Kotlin; all data stays on the device.

- UI: local WebView GUI, light/dark themes, mobile layout
- Forms: regular app + floating bubble + quick settings tile
- Platform: Android 8.0+ (minSdk 26), arm64-v8a
- Version: see `app/build.gradle.kts`

| Capability | Notes |
|---|---|
| Agent core | Multi-turn tool loop, streaming, reasoning, context slimming, local history |
| See screen | MediaProjection → vision model, ML Kit OCR fallback, optional Accessibility tree |
| Tap screen | Accessibility gestures, text/coordinate clicks, swipe, back/home/recents |
| Files & Office | All-files access or SAF, docx/xlsx/pptx read/write/generate |
| Web & apps | Fetch, Bing search, open apps, dial/answer calls, contacts |
| Memory & automation | `remember`/`recall`, scheduled jobs with screen-off alarms & notifications |
| Plugins & voice | Plugin tools/UI, voice input & TTS |
| LAN | UDP discovery + password pairing with desktop |

## Documentation
- [Contributing](CONTRIBUTING.en.md) · [中文](CONTRIBUTING.md)
- [Module boundaries](docs/ARCHITECTURE.en.md) · [中文](docs/ARCHITECTURE.md)
- [Testing](docs/TESTING.en.md) · [中文](docs/TESTING.md)
- [Full Chinese manual](README-ANDROID.md)

## License & copyright
Copyright (C) 2027 **TS Soft · BSSN AI Programming Club**.
Licensed under [GNU GPL v3.0](LICENSE) (GPL-3.0-only). See [`NOTICE`](NOTICE).
