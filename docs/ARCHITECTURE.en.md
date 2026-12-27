# Module boundaries (Android)

| Layer | Package | Responsibility |
|---|---|---|
| App entry | `com.chinai3.android` (`App.kt`, `MainActivity.kt`) | Lifecycle, floating window, tile, WebView host |
| Agent core | `agent/` (`AgentRuntime`, `ToolTurn`, `ToolScheduler`, `ContextSlim`, `SystemPrompt`) | Tool loop, context slimming, streaming, loop guard |
| Device | `device/` | Screenshots, accessibility gestures, calls, microphone |
| Files / Office | `fs/` | SAF / all-files access, document parsing & generation |
| Services / storage | `server/`, `fs/MemoryStore.kt` | LAN discovery & pairing, local history & schedules |
| Web GUI | `app/web-android/` | Mobile UI, themes, interaction scripts |
| Tests | `app/src/test/` | 21 JVM unit test suites |

Boundaries: device layer never calls the model directly; agent core holds no Activity reference; Web GUI talks only through `ApiShim`.
