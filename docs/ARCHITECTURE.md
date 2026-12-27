# 模块边界（Android 版）

| 层 | 包 | 职责 |
|---|---|---|
| 应用入口 | `com.chinai3.android` (`App.kt`, `MainActivity.kt`) | 生命周期、悬浮窗、快捷磁贴、WebView 宿主 |
| Agent 核心 | `agent/` (`AgentRuntime`, `ToolTurn`, `ToolScheduler`, `ContextSlim`, `SystemPrompt`) | 多轮工具循环、上下文裁剪、流式响应、循环保护 |
| 设备能力 | `device/` (`AgentAccessibilityService`, `CallController`, `AndroidMic`, `ScreenCapture*`) | 截图、无障碍点击、电话、麦克风 |
| 文件与 Office | `fs/` | SAF / 全部文件访问、文档解析与生成 |
| 服务与存储 | `server/`, `fs/MemoryStore.kt` | 局域网发现与配对、历史与日程本地存储 |
| Web GUI | `app/web-android/` | 移动端界面、主题、交互脚本 |
| 测试 | `app/src/test/` | 21 组 JVM 单元测试（工具 schema、上下文、历史、UI 资源等） |

边界约定：设备层不直接发起模型请求；Agent 核心不依赖 Activity 上下文；Web GUI 仅通过 `ApiShim` 与本机服务通信。
