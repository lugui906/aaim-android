# Aaim · Android · [中文](README.md) | [English](README.en.md)

**Aaim 安卓版**：会看屏幕、会点按钮的手机 AI Agent。和 [Aaim 桌面版](https://github.com/lugui906/aaim-desktop) 同源，使用原生 Kotlin 实现，所有配置与数据保存在本机。

- 界面：WebView 本地 Web GUI，支持浅色 / 深色与手机布局
- 形态：普通应用 + 悬浮小窗 + 快捷设置磁贴
- 平台：Android 8.0+（minSdk 26），arm64-v8a
- 当前版本：1.0.93（`app/build.gradle.kts`）

## 能力

| 能力 | 说明 |
|---|---|
| **通用 Agent 内核** | 多轮工具调用、流式回答、深度思考、上下文压缩与历史会话 |
| **看屏幕** | MediaProjection 截图 → 视觉模型；ML Kit 中文 OCR 兜底；AccessibilityService 节点树作为可选辅助 |
| **点屏幕** | 无障碍手势注入、按文字点击、坐标点击、滑动、返回 / 桌面 / 多任务、全局按键 |
| **文件** | 管理全部文件访问或 SAF 目录授权，读写、搜索、解析 Office / PDF |
| **Office** | docx / xlsx / pptx 读写与生成 |
| **网页** | 抓取正文、Bing 搜索 |
| **应用与电话** | 打开应用、拨号 / 接听 / 挂断、读取联系人 |
| **长期记忆** | `remember` / `recall`，保存本机 `memory.md` |
| **自动化** | 定时 / 日程任务，熄屏也可由闹钟唤醒执行并发送通知 |
| **插件** | 支持插件工具与 UI 扩展（`plugin.json` / `ui.css` / `ui.js` / `ui.html`） |
| **语音** | 语音输入（录音送识别接口）与朗读 |
| **局域网** | UDP 发现 + 密码配对，与桌面版互发消息 |
| **主题与悬浮窗** | 悬浮聊天小窗、快捷设置磁贴、任务通知 |

`aim_*` 工具名与桌面版保持一致，主要差异是桌面版的 Shell / 本地脚本插件在 Android 上改为设备能力（截图、无障碍、SAF、电话等）。

## 快速开始

### 安装 APK

在 [Releases](https://github.com/lugui906/aaim-android/releases) 或官网 <https://lugui906.github.io/aaima/> 获取最新 APK，安装后：

1. 首次打开填写模型接口地址、API Key 与模型名称；
2. 按引导开启**悬浮窗**、**无障碍**、**屏幕采集**权限；
3. 在输入框描述任务，或打开悬浮小窗让 Aaim 在当前应用上操作。

### 从源码构建

要求：JDK 17、Android SDK（compileSdk 35）、Gradle 8.x（Android Gradle Plugin 8.7.3，Kotlin 2.3.21）。

```bash
# 指向本机 Android SDK
echo "sdk.dir=/path/to/android-sdk" > local.properties

# 调试包 / 发布包
gradle :app:assembleDebug
gradle :app:assembleRelease

# 产物
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release.apk
```

说明：

- `release` 默认复用 debug 签名，方便直接安装体验；正式分发请替换为自己的签名配置。
- `app/web-src/` 保存桌面端同源的 Web 资源，构建时由 `syncWebAssets` 生成到 `app/build/generated/webassets/` 并随 APK 打包；`app/web-android/` 提供手机端布局与交互增强。
- DOM 测试使用 Node.js 与 jsdom：`npm install && npm test`（只用于 `tools/` 下的测试，不进包）。

## 项目结构

```text
app/src/main/java/com/chinai3/android/
  MainActivity.kt            主界面：WebView + 权限引导
  App.kt                     应用入口与全局状态
  agent/                     Agent 内核：工具循环、上下文、附件、记忆、提示词
  device/                    设备能力：截图、无障碍、悬浮窗、通知、麦克风、电话、局域网
  fs/                        文件访问、Office / PDF 解析与生成
  plugin/                    插件管理
  server/                    本地 API 服务、历史记录、Web 资源、更新检查
app/src/main/res/            图标、主题、字符串、无障碍配置
app/src/test/                单元测试
app/web-src/                 桌面端同源 Web 资源（构建时同步）
app/web-android/             手机端界面增强（CSS / JS）
tools/                       静态检查与 DOM 测试脚本
```

## 权限说明

Aaim 只在实现对应功能时使用这些权限，对话与配置仅保存在本机：

| 权限 | 用途 |
|---|---|
| 网络 | 请求你配置的模型接口与搜索接口 |
| 屏幕录制（MediaProjection） | 让 AI 看到当前屏幕，截图只在请求时采集 |
| 无障碍服务 | 代替你执行点击、滑动、返回等手势 |
| 悬浮窗 / 通知 | 悬浮小窗、任务进度通知、快捷开关 |
| 文件 / 联系人 / 电话 | 读写授权文件、拨打电话、读取联系人等工具 |
| 麦克风 | 语音输入与通话 |
| 精确闹钟 / 开机启动 | 定时任务按时执行 |

关闭无障碍后 Aaim 仍可截图和识别文字，只是无法自动点击。

## 数据与隐私

- 模型接口、API Key、历史对话、记忆、插件与设置全部保存在应用私有目录或你授权的目录；
- 不会把对话上传到 Aaim 自己的服务器，请求只发往你在设置中配置的模型接口；
- Key 使用 Android Keystore 加密保存（`SecureStore`）。

## 与桌面版的关系

- 桌面版：[lugui906/aaim-desktop](https://github.com/lugui906/aaim-desktop)（Linux / Windows）
- 安卓版与本仓库同源，共用一套 Web 界面与工具协议；桌面版独有的 Shell、本地进程、deskwright 虚拟屏在手机上由设备 API 替代
- 源码中包名沿用历史命名 `com.chinai3.android`，不影响使用与二次开发

## 许可证

[GPL-3.0-or-later](LICENSE)。

---

Copyright (C) 2027 **TS Soft · BSSN AI编程社** · 以 [GPL-3.0](LICENSE) 发布 · 详见 [NOTICE](NOTICE)。
