# ChinAI3 · Android

把 `~/chinai3-win` 这个 Windows 桌面 AI 助手，做成一个 **ARM64 Android APK**。

---

## 一、为什么不能直接移植 opencode

`opencode` 是 Bun/node 的 CLI，只有 `linux/darwin/win` 构建，**没有 android-arm64**，Bun 也不支持 Android 目标。
更致命的是：**APK 沙箱里没有 shell / PTY**，即便二进制能跑，它的 `bash` / `edit` / `patch` 工具也全是死路。

所以按备选方案：**自研原生 Kotlin agent 框架**，但**不自造轮子**——agent 循环、工具协议、OCR、HTTP 全部基于成熟开源项目。

---

## 二、为什么不用 AT-SPI

AT-SPI 是 Linux 的桌面无障碍协议，Android 上**根本不存在**（没有 dbus、没有 atk、没有 tine 那种可执行文件）。

原桌面版是 **树优先**：`tine tree` 拿控件树 → 按 ID 点击。
本方案在 Android 上改成 **视觉优先**：

| 环节 | 桌面版 (Windows/Linux) | 本 APK |
|---|---|---|
| 屏幕理解 | AT-SPI 控件树 (`tine tree`) | **MediaProjection 截图 → 视觉模型**，ML Kit OCR 兜底 |
| 点击 | `tine click <ID>` | **优先按文字** `tap_text()`（自 OCR 定位），坐标 `tap()` 为辅 |
| 截图+OCR | `tine screenshot --ocr` | MediaProjection + **ML Kit 中文识别** |
| 按键 | `tine key <组合键>` | `performGlobalAction`（返回/桌面/多任务）+ 焦点输入框 `ACTION_SET_TEXT` |
| 剪贴板 | `wl-copy` | `ClipboardManager` |
| 文件 | 直接路径读写 | **SAF 授权目录** + `DocumentsContract`（scoped storage） |
| 界面上下文 | `/api/ctx-tine` = AT-SPI 树 | `/api/ctx-tine` = **AccessibilityService 节点树**（仅作可选辅助） |

**设计取向的差别（重要）**：
桌面版把控件树当"眼睛"，本方案只把它当**可选辅助**。
- 眼睛 = 视觉模型（能看懂画布、游戏、视频这类"没有无障碍元数据的界面"）
- 手 = AccessibilityService（Android 上唯一无 root、无 instrumentation 的触摸注入途径）

因此**关掉无障碍权限后**，agent 还能看截图、能理解屏幕，只是点不了——而不是整个瞎掉。鲁棒性比 1:1 移植更强。

---

## 三、架构（全部基于成熟开源项目）

```
WebView  ←  原样复用 chinai3 桌面前端 (index.html / app.js / style.css)
   │  http://127.0.0.1:8731
   ▼
Ktor CIO 内嵌 HTTP 服务         ← io.ktor 3.6.0
   │  /api/chat  流式 aim_think / aim_tool / aim_usage 协议
   ▼
LangChain4j agent 循环          ← dev.langchain4j 1.22.0
   │  tool-calling / 消息簿记 / 参数转换 全由框架负责
   ▼
DeepSeek (api.deepseek.com)     ← 你的 OpenAI 兼容配置，零改造
   │
   ▼
DeviceTools (@Tool)
   ├─ look()        截屏 + OCR，并把图像 splice 进下一轮多模态消息
   ├─ tap_text()    按文字点击（主力）
   ├─ tap()/swipe()/scroll()/longPress()
   ├─ press()       back/home/recents/...
   ├─ typeText()    焦点输入框 ACTION_SET_TEXT
   ├─ listApps()/launchApp()/openUrl()
   ├─ clipboardGet/Set()
   └─ readFile/writeFile/appendFile/listDir/mkdir/deleteFile
```

### 关键取舍：LangChain4j 在 Android 上的坑

`langchain4j-open-ai` 默认依赖 **`langchain4j-http-client-jdk`，它用 `java.net.http` —— Android 根本没有这个模块**，直接用会在类加载时崩。

已在 `app/build.gradle.kts` 里排除并换成 OkHttp 传输：

```kotlin
implementation("dev.langchain4j:langchain4j-open-ai:1.22.0") {
    exclude(group = "dev.langchain4j", module = "langchain4j-http-client-jdk")
}
implementation("dev.langchain4j:langchain4j-http-client-okhttp:1.22.0-beta32")
```
（`beta32` 虽然带 beta 后缀，但它依赖的 core/http-client 正是稳定的 `1.22.0`，版本是对齐的。）

---

## 四、接口兼容

前端 `app.js` 有约 50 个接口，本方案只实现 **Android 有意义的子集**，其余返回空壳，让 UI 优雅降级而不是满屏报错。

真正实现的：`/api/chat`（流式）、`/api/stop`、`/api/reset`、`/api/models`、`/api/apps`、`/api/launch`、`/api/activity`、`/api/screenshot`、`/api/clipboard/*`、`/api/config`、`/api/history*`、`/api/conversations`、`/api/ctx-tine*`。
新增 Android 专有：`/api/android/status`、`/api/android/tree`、`/api/android/prompt`。

### 流式协议（前端 `parseSegments()` 逐行解析）
```
普通文本行
{"aim_think":"...","ms":123}
{"aim_tool":{"tool":"look","input":{},"output":"...","status":"ok","ms":420}}
{"aim_usage":{"input_tokens":0,"output_tokens":0,"total_tokens":0}}
```
后端逐行 emit，前端**零改动**即可渲染思考/工具/正文时间线。

---

## 五、插件（Android 版）

Android 沙箱里没有可用的 `python3` / `bash`，所以 Android 插件工具使用 **HTTP**：

```json
{
  "name": "回声插件",
  "version": "1.0.0",
  "tools": [
    {
      "name": "echo",
      "description": "把 text 原样返回",
      "http": {
        "url": "http://127.0.0.1:8731/api/plugins/echo",
        "method": "POST"
      },
      "parameters": {
        "text": { "type": "string", "required": true }
      }
    }
  ]
}
```

- 设置 → 插件：可启用/停用、删除、安装示例、从 zip 下载地址安装；
- 插件工具名为 `plugin_<插件>_<工具>`，自动进入模型工具清单；
- 插件也可以带 `ui.css` / `ui.js` / `ui.html`，用与桌面版相同的 `AaimPlugins` API 修改界面；
- `agent.instructions` 会追加到 Android 系统提示；
- 不支持桌面版的本地脚本插件（没有 Python/PTY），但可以把脚本放到一个 HTTP 服务后面。

## 六、构建

- 工具链：`/home/l/android/toolchain`（实体硬盘，持久）
- 工程：`/home/l/android/ChinAI3-Android`
- 产物：`/home/l/android/ChinAI3-1.0.28-arm64.apk`（release，已签名可装）

```bash
source /home/l/android/toolchain/env.sh
cd $PROJECT
gradle :app:assembleDebug    # 30MB
gradle :app:assembleRelease  # 27MB
```

全新机器重装工具链：`bash /home/l/android/install-toolchain.sh`

### 构建环境的两个坑（已解决）
1. **GitHub 被墙**。`api.adoptium.net` 和 `services.gradle.org` 都会 302 到 github.com。
   → JDK 走清华 TUNA 镜像，Gradle 走腾讯镜像。
2. **官方 Maven 反复卡顿**（20 分钟只下 300MB，大量 CLOSE-WAIT）。
   → `settings.gradle.kts` 里把**阿里云镜像放在第一位**，秒级响应。

---

## 七、测试情况（重要，请勿跳过）

### 已实测通过的 ✅
`/home/l/android/agent-smoketest` 是一个**对着真实 DeepSeek API 跑 agent 循环**的 JVM 测试，跑的是和 APK 里
`AgentRuntime.runTurn()` 完全相同的 LangChain4j 版本、相同的 OkHttp 传输、相同的 tool-calling 接法、相同的 `aim_*` 流式输出。

```
base = https://api.deepseek.com  model = deepseek-v4-flash-vision-exp
{"aim_tool":{"tool":"look","input":{},"output":"screen=1080x2400 ...","status":"ok","ms":4}}
{"aim_tool":{"tool":"press","input":{"arg0":"home"},"output":"pressed home","status":"ok","ms":1}}
...
tool loop ran      : 4 turn(s)
look() was called  : true
tokens             : in=820 out=208
SMOKE TEST PASSED
```
说明：DeepSeek 连通、工具调用循环、多模态接线、`aim_tool` 流式协议格式 **均已验证**。

### 这个测试抓到并修掉的两个真 bug
1. **`DefaultToolExecutor.builder().object(x).build()` 会抛 `originalMethod cannot be null`**
   → 换成 `DefaultToolExecutor(tools, request)` 构造函数。
   不测的话，APK 里**每一次工具调用都会崩**。
2. **Kotlin 默认不生成 `MethodParameters`**，模型看到的参数名是 `arg0`/`arg1`
   → `build.gradle.kts` 加 `javaParameters.set(true)`；已用 `javap` 验证参数名恢复为 `text` / `x1 y1 x2 y2`。

### 真机实测（截图）发现的第三个 bug：整个界面没样式
第一次装到手机上是**一堆巨大的黑色图标 + 灰色方块**。

原因：桌面版 `templates/index.html` 是 **Flask/Jinja2 模板**：
```html
<link rel="stylesheet" href="{{ url_for('static', filename='style.css') }}">
<script src="{{ url_for('static', filename='app.js') }}"></script>
```
原样复制进 assets 后，WebView 去请求字面路径 `{{ url_for(...) }}` → CSS 和 JS **双双 404**
→ 只剩下浏览器默认的 `<button>` 灰底，和无 CSS 约束撑满容器的 `<svg>`。

修法（**不是手改，是可复现的构建步骤**）：`web-src/` 存桌面原始文件（唯一真源），
Gradle 任务 `syncWebAssets` 在构建时把 Jinja 表达式渲染成相对路径再放进 assets。
以后从桌面版重新同步，这个转换会自动生效。

### 接口覆盖自检
写脚本比对了 `app.js` 里出现的所有请求路径 vs 服务端注册的路由：
```
前端调用 43 条 | 已覆盖 43 条 | 缺失 0 条 ✅
```
过程中补齐了 7 条原本会 404 的接口，其中 4 条是**真实现**而不是空壳：
- `GET/POST/DELETE /api/aim/*` → 映射到 App 自身的模型/Key 配置（安卓上 agent 就是那个模型）
- `GET /api/context` → 返回当前前台应用（桌面版是窗口跟踪器，这里对应"现在在用哪个 App"）
- `GET /api/memory` + `POST /api/memory/update` → **真的实现了长期记忆**：
  让模型把最近对话总结成 `{habits, profession, common_apps, notes}` 存到 App 私有目录，
  再注入进 system prompt。这是桌面版的核心功能，不是 stub。
- `POST /api/conversation/switch-session`、`POST /api/memory/interval` → 诚实的空操作

### ⚠️ 致命 bug：Android 14 以下对话直接崩溃
真机上发消息只回一行：`出错: dev.langchain4j.agent.tool.ToolSpecifications`

这不是异常消息，是 **ART 抛的 `ExceptionInInitializerError` 的 message**——静态初始化失败的
那个类名。根因：

```java
// langchain4j-core 1.20.0+ 的 ToolSpecifications
private static final ClassValue<AtomicBoolean> ALREADY_WARNED_ABOUT = new ClassValue<>() {...};
```

**`java.lang.ClassValue` 是 API 34 (Android 14) 才加入 Android 的**（查 `platforms/android-35/data/api-versions.xml`
得到 `since="34"`）。你的手机低于 14，类加载就炸，每次对话必崩。

修法：**降到 1.18.1**——逐版本扫描确认 `ClassValue` 是 1.20.0 引入的，1.18.1 是最后一个干净版本，
且我用的 API（`@P.name`、`ChatRequest.toolSpecifications`、`DefaultToolExecutor(Object, ToolExecutionRequest)`…）全都在。

> 顺带说一句：这跟 `langchain4j-open-ai` 默认依赖 `langchain4j-http-client-jdk`（用 `java.net.http`）是
> 同一类问题——**这个库的很多默认假设在 Android 上不成立**，必须逐个验证。

### 系统性排查，而不是一个个踩雷
写了个脚本：把 APK 里 dex 引用的**所有** `java.*/javax.*/sun.*` 类，逐个对照
`api-versions.xml` 的引入版本，列出所有 `since > minSdk(26)` 的：

```
类引用 23627 条；不兼容 26 条
```

逐条分类后，**绝大多数是库内部的防御性引用**，永远不会被加载（`AgentPremain`、`ConfigBeanImpl`、
Jackson 的可选路径、`sun.misc.Unsafe` ≈ Android 有）。真正需要注意的只有两处 LangChain4j 的：

| 类 | 引入版本 | 引用方 | 状态 |
|---|---|---|---|
| `java.lang.ClassValue` | API 34 | ~~`ToolSpecifications`~~ → 现在只剩 kotlinx 内部 | ✅ 已修复 |
| `java.util.HexFormat` | API 34 | `dev.langchain4j.internal.Utils` | ⚠️ 潜在雷 |

`HexFormat` 只在 `Utils.generateUUIDFrom()` 里用，而它只被 `JsonSchemaElementUtils` 在**给自定义 POJO 类型生成 `$ref`** 时调用。
我们的工具参数全是 `String/Int/Boolean`，生成的是 `JsonStringSchema`，走不到那条路。
`desugar_jdk_libs` 到最新的 2.1.5 都**不脱糖** `HexFormat`，`java.*` 又没法自己塞类。

所以加了回归测试 `DeviceToolsSchemaSafetyTest` 守住它：任何 `@Tool` 参数出现非标量类型就直接测试失败，
并告诉你"请改传 JSON 字符串"。

### 这一轮的真机问题（截图反馈）与修复

| # | 现象 | 根因 | 修法 |
|---|---|---|---|
| 1 | 模型检测不到 | `/api/models` 返回了 `{id,label}` 对象数组，前端要的是**字符串数组**（`models.includes(saved)` 永远 false） | 返回纯字符串 |
| 2 | 要删掉"活动记录" | 桌面版读 `~/.activity` 窗口/文件日志；Android 没有窗口管理器可记录，面板永远空 | 构建时从 HTML 移除菜单项+弹窗（脚本有断言，上游改版会报错） |
| 3 | 切换对话不刷新 | `/api/history` 的 `time` 是 epoch 数字、`messages` 是**字符串**、还缺 `id`；前端要 `yyyy-MM-dd HH:mm:ss` + 真数组 + id | 新写 `HistoryStore`，严格复刻桌面契约并持久化 |
| 4 | 添加文件点击无效 | WebView **没有实现 `onShowFileChooser`**，`<input type=file>` 根本没有默认选择器；`/api/upload` 还是空壳 | 加原生文件选择器 + 真实现 multipart 上传；`allowContentAccess` 必须为 true 否则 WebView 读不了选中的 `content://` |
| 5 | AI 应用显示 undefined | 两个错：字段名是 `label` 而非 `name`；更根本的是**概念错位**——桌面版"AI 应用"是 AI 引擎程序，我却返回了手机已安装应用列表 | 返回唯一引擎（本 agent），并把 `/api/config` 的 `engine` 对齐，否则点它会误弹"切换引擎"确认 |
| 6 | 看图片 | 前端只把附件拼成**文本路径**塞进消息，图从没给过视觉模型，所以"看图片"静默失效 | `/api/chat` 从消息里回收 `（/绝对/路径）`，读文件按 MIME 以 `ImageContent` 真正拼进多模态消息 |

**这 6 个里有 3 个（1、3、5）是同一个病根**：我对着前端"猜"接口返回结构。后来直接去读
`~/chinai3-win/src/chindows/chinai3/server.py` 拿到了权威契约，才彻底修对。

### 单元测试（17 个，全绿）
`gradle :app:testDebugUnitTest` —— 不是走过场，锁的正是上面踩过的坑：

- `HistoryStoreTest`（7）：`time` 必须匹配 `yyyy-MM-dd HH:mm:ss`（`histGroup()` 要用）、
  `messages` 必须是 JSON 数组（`loadHistory()` 要用）、partial 保存要按 id **upsert 而不是追加**（否则每次流式刷新都多一条记录）
- `AttachmentsTest`（8）：附件路径文法、非图片要忽略、大小写、重复去重、不误吞普通中文括号
- `DeviceToolsSchemaSafetyTest`（2）：守住 `HexFormat` 雷

### ⚠️ 第二个致命 bug：`Class.isSealed()` 也要 API 34
降级到 1.18.1 后，错误变成了：

```
No virtual method isSealed()Z in class Ljava/lang/Class;
    ... declaration of 'java.lang.Class' appears in /apex/com.android.art/javalib/core-oj.jar
```

`java.lang.Class` 这个**类**从 API 1 就有——**只有 `isSealed()` 这个方法是 API 34 才加的**。
所以我第一次的"类级"扫描漏掉了它。真凶在源码里一目了然：

```java
// dev/langchain4j/internal/PolymorphicTypes.java  (1.14.0 引入)
line 37:  if (type.getAnnotation(JsonSubTypes.class) != null || type.isSealed()) {
line 61:  if (type.isSealed()) {
line 62:      for (Class<?> permitted : type.getPermittedSubclasses()) {
```

而 `JsonSchemaElementUtils` **对每一个工具参数**都会调用 `PolymorphicTypes`——
所以不管参数是 `String` 还是 `Int`，只要生成工具 schema 就崩。

**最后一个干净的版本是 1.13.1**（1.14.0 才引入 `PolymorphicTypes`）。已切过去，
并逐条核对过它没有：`isSealed` / `getPermittedSubclasses` / `ClassValue` /
`ServiceLoader.stream` / `Path.of` / `arrayType`。我需要的 API 一个不缺。

### 把排查工具固化下来：`gradle checkAndroidApi`
第一轮我"一个个踩雷"，这不行。现在有了方法级扫描器 `tools/check-android-api.py`：

- 从 dex 里抽出**所有** `java.*/javax.*` **方法**引用（2951 条）
- 逐个查 `api-versions.xml` 的方法级 `since`（**方法级**，不是类级——这正是漏掉 `isSealed` 的原因）
- 带一份**逐条写明理由的白名单**，未列入的直接让构建失败

```
$ gradle checkAndroidApi
findings : 0 unaccepted / 34 allowlisted
```

> 踩坑记录：`dexdump` 的 `ClassDescriptor` 会把 R8/D8 生成的
> `$$ExternalSyntheticApiModelOutline` 类**去重合并**，所以有些引用会挂到
> 某个不相干的库名下。静态归属法不可靠，最终是靠**读源码**定位到 `PolymorphicTypes` 的。

### 一句话总结这个库
**LangChain4j 面向 Java 17，完全没考虑 Android。** 目前确认的雷：

| 版本 | 雷 | 后果 |
|---|---|---|
| 1.14.0+ | `PolymorphicTypes` 用 `Class.isSealed()` (API 34) | 生成工具 schema 即崩 |
| 1.19.0+ | `ToolSpecifications` 用 `ClassValue` (API 34) | 类静态初始化失败 |
| 1.20.0+ | `ServiceLoader.stream/findFirst` (API 34/35)、更多 `Path.of` | 潜在 |

所以`app/build.gradle.kts` 里的版本注释写得很长——**谁手贱升级它，构建会红**。

### 真机反馈第二轮：录屏、文档、文件管理、联网

| # | 现象 | 根因 | 修法 |
|---|---|---|---|
| 3 | **录屏授权了却仍显示未开启** | 见下方"两处顺序问题" | 取投影挪进 `ProjectionService`，并在 `startForeground()` 之后执行；前台服务类型在 API 29+ 一律显式传入 |

### 录屏为什么必须两处都改对
报错始终是同一句，但它有两个独立成因：

```
Media projections require a foreground service of type
ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
```

**成因一：前台服务还没跑起来就取投影。**
`startForegroundService()` 是**异步**的——它只是"安排"启动。原来在 Activity 的授权回调里紧接着调
`getMediaProjection()`，必输这个竞态；异常被 catch 吞掉，而 toast 却无条件报"已开启"，
所以表现是"授权了但没生效"。已把取投影移进 `ProjectionService`，在 `startForeground()` 返回之后执行。

**成因二：前台服务以"无类型"注册了。** 这个更隐蔽：

```kotlin
// 错：API 29–33 传进去的是 0
startForeground(NOTIF_ID, n,
    if (SDK_INT >= UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
```

`FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` 这个常量 **API 29 就有了**，我却只在 34+ 才传。
而 `startForeground(id, n, 0)` 是**显式声明"没有类型"**，并不会继承 manifest 里的
`android:foregroundServiceType="mediaProjection"`，于是服务以无类型注册 → `getMediaProjection()` 拒绝。
**现在 API 29+ 一律显式传入该类型。**

顺带把失败信息做成可自证的：toast 和「权限/设置」面板都会显示**具体错误 + Android 版本/API 级别**，
不再只有一句"未开启"。取投影还会短暂重试（4 次 × 400ms），以覆盖前台服务注册状态可见性的延迟。

### 扫描器抓到我自己写的 bug
| 1 | 文档（ppt/word/图片）读不了 | `readFile` 把字节当字符串返回，二进制文件就是乱码；聊天附件也只送文本路径 | 新增 `DocumentReader`：`.docx/.pptx/.xlsx` 解 zip 抽 OOXML 文本（**不引 Apache POI**）、PDF 用 pdfbox-android、纯文本直读；聊天附件里文档抽出的文本直接拼进消息，图片仍走视觉模型 |
| 2 | 不能重命名/移动/复制文件 | `Storage` 只有 read/write/mkdir/delete | 加 `rename`（SAF 优先 `DocumentsContract`，失败退化为 copy+delete）和 `copy`（含目录递归），暴露为 `renameFile`/`copyFile` 工具 |
| 4 | 需要网页抓取和搜索 | 没有 | 新增 `WebTools`：`webSearch`（必应 RSS）+ `fetchUrl`（HTTP 抓取 + HTML 正文提取） |

**联网工具刻意用 `HttpURLConnection`**，不用 OkHttp：OkHttp 已在 classpath 上（LangChain4j 传递依赖），但显式声明依赖会引发重复类；而 JDK 的 `HttpClient` 在 Android 上根本不存在。`HttpURLConnection` 是 Android 自带的，没什么可出错的。

搜索引擎选型是**实测**的：Google / DuckDuckGo / 维基全被墙（`000`），
`cn.bing.com` / `www.bing.com` / 百度可用。最终用**必应 RSS**（`&format=rss`）——
返回结构化的标题/链接/摘要，比任何搜索结果 HTML 都稳定。

**PDF 依赖的取舍**：`pdfbox-android` 会拖进 **BouncyCastle（5436 个类，+8MB）**，
它只用于打开**加密 PDF**，却引用了 Android 上不存在的 JNDI（`javax.naming.directory.*`）。
已排除 BouncyCastle，APK 从 34M 回落到 29M。

### 扫描器抓到我自己写的 bug
排掉 PDFBox 的干扰后，`checkAndroidApi` 只剩一条未接受项，而它**正是我这一轮新写的代码**：

```
API 33  java/io/ByteArrayOutputStream.toString(Ljava/nio/charset/Charset;)
        <- com/chinai3/android/agent/WebTools
```

WebTools 里用 `ByteArrayOutputStream.toString(charset)` 解码网页响应——那是 **API 33**，
在 Android 12 及以下会直接崩。已改为 `String(bytes, charset)`。
**工具第一次就抓到了它没写的代码之外的东西。**

### 单元测试（40 个，全绿）

新增两组，都不是走过场：

- `DocumentReaderTest`（11）：测试用**真实 OOXML 压缩包**做夹具（测试里现场 `ZipOutputStream` 造 docx/pptx/xlsx），
  验证段落换行不丢、`<w:br/>` 保留、实体解码、pptx 逐页抽取且跳过 media、
  xlsx 能读内联字符串和共享字符串表、图片/旧版 .doc/损坏压缩包/空文件都**优雅返回 null 而不是抛异常**
- `WebToolsTest`（12）：`<script>`/`<style>` 绝不能漏进正文、块级标签要转换行、实体解码、注释丢弃、
  必应 RSS 的 CDATA 与 `&amp;` 解码、条数上限

### 多目录授权

原来 `Storage` 只支持**一个** SAF 根目录，而且那个 URI 只存在内存里——**重启 App 就"忘了"用户已经授权过的文件夹**（系统那边权限还在，只是 App 不知道是哪个 URI），得重新授权一遍。

现在：
- 可添加**任意多个**目录（SAF 的目录选择器一次只返回一个，所以「＋ 添加文件夹」按钮授权后可继续点）
- 每个根目录有个**短名字**（从 `DocumentFile.name` 取，如 `Download`），重名自动加后缀 `Download(2)`
- 路径寻址：`Download/报告.docx`（显式）；不带前缀时**先在所有根目录里找已存在的**，找不到才落到第一个根目录（这样旧的单目录习惯仍然能用）
- 面板里逐个显示已授权目录，各带「移除」；另有「清空全部授权」
- **启动时会从 `contentResolver.persistedUriPermissions` 回补**——既修了"重启就忘"，也能捡回本次改动之前已经授权过的目录

`StorageRootNameTest` 守住重名逻辑：重名必须产生唯一名字，否则一次写入可能悄悄落到错误的目录。

### 真机反馈第三轮：两个"静默"的 bug

录屏修好后，`look()` 终于真的抓到屏幕了（`screen=2200x1440`）。但截图暴露了两个**不报错**的 bug：

**1. 截图是全黑的（`ocr_hits=0` 的真正原因）**

```kotlin
val buf = plane.buffer
val bytes = ByteArray(rowStride * h)
buf.get(bytes, 0, minOf(bytes.size, buf.remaining()))
val offset = buf.position()        // ← get() 已经把 position 推到末尾了
val rowBase = offset + y * rowStride   // 行偏移全部越界 → 每个像素走 fallback → 全黑
```

`ByteBuffer.get(dst, off, len)` **会把 position 前移**。我却在那之后取 `position()` 当行起点，
于是每一行的偏移都在数组之外，所有像素都命中"越界就填黑"的分支。
**结果是：OCR 报"未识别到文字"，视觉模型收到一张纯黑图——而日志一切正常。**

修法：`buffer.rewind()` 后再读，行起点相对帧首计算。并把像素转换抽成**纯函数**
`ScreenPixels.toArgb()`，用 6 个用例钉死布局数学（含"行末 padding 不能错位"、
"截断的缓冲区要变黑而不是读出垃圾"，以及一个**显式复现旧 bug** 的用例）。

**2. 消息顺序违反了 OpenAI 协议**

```
An assistant message with 'tool_calls' must be followed by tool messages responding
to each 'tool_call_id'. (insufficient tool messages following tool_calls message)
```

我把 `look()` 的截图作为一条 `UserMessage` **插在了 `assistant(tool_calls)` 和 `tool` 结果之间**。
协议要求这两者必须紧邻，插任何东西都整条请求被拒。

抽出 `ToolTurn.append()` / `ToolTurn.validate()`：顺序只在一个地方定义，并可在测试里断言。
运行时也在每次请求前校验一次——把远端那句晦涩的 400 变成**本地可读的报错**。

**校验器上线后立刻抓到它自己的第二次违例**，这次的错误信息直接给出了位置：

```
内部错误：消息序列不合法，已中止本轮。
index 10: assistant asked for 1 tool call(s); index 11 must be a tool message but is AiMessage
```

原因是我改得不彻底：循环里 `msgs.add(aiMsg)` 加了一次，`ToolTurn.append()` 内部**又加了一次**，
于是两条 assistant 消息连着出现。现在 **`ToolTurn` 是唯一添加 assistant 消息的地方**，
并补了三个回归用例，其中一个**显式复现"调用方先加、append 又加"的旧写法**并断言校验器会拒绝。

顺带让 OCR 失败不再冒充"屏幕上没有文字"：`Ocr.lastError` 会被带进 `look()` 的返回文本。

### 后台运行：通知 + 一键切回 + 取消步数上限

**问题**：agent 的活儿就是驱动**别的 App**，所以 ChinAI3 必然长期在后台。
用户既看不出"它还在不在干活"，也没有回到 ChinAI3 的入口。

**做法**：

1. **`TaskNotifier`**：任务运行期间挂一条 ongoing 通知，内容是**当前步骤**
   （"正在：点击「发送」"），静默、不可划掉、不打扰。任务结束后换成一条可自动消失的结果通知
   （完成 / 中止 / 出错，文案区分）。点通知回到 ChinAI3——这是**唯一 100% 可靠的**返回方式，
   因为 Android 10+ 禁止后台 App 随意启动 Activity，但**通知里的 PendingIntent 是明确豁免的**。
2. **自动切回**：任务完成且用户不在前台时，主动把 ChinAI3 切回前台。
   靠的是应用已启用无障碍服务这一豁免项；失败也不影响（通知仍在）。
   可在「权限/设置」里关掉，默认开启。
3. **Android 13+ 通知权限**：`POST_NOTIFICATIONS` 在 `onResume` 请求一次；没授权也不影响任务运行
   （`notify` 包在 `runCatching` 里）。
4. 回到前台时自动清掉任务通知（用户已经看到了）。

**顺带按你的要求取消了步数上限。** 但直接删掉上限会留下另一个隐患：agent 卡住时
（比如点击没生效、界面没变化）会无限循环烧 token。所以换成了**循环检测** `LoopGuard`：

- 判据是**连续相同**的工具调用（同名 + 同参数）——真正卡住的特征
- 连续 3 次：警告一次
- 连续 6 次：中止，并说明原因
- 参数不同就不算循环，所以"滚动浏览一长串列表"这类**合法的长任务永远不会被截断**

这比硬性 40 步在两个方向上都更对：不会砍掉合法的长任务，也不会让卡死的任务把预算烧完才发现。
`LoopGuardTest` 用 8 个用例钉死，其中包含"连续 500 个不同步骤必须全部放行"。

### 偶发"没有录屏权限"：抓帧机制本身有竞态

症状是**偶发、重试就恢复**——说明投影是好的，坏的是抓帧那一瞬间。原因在这一行：

```kotlin
// Nudge the producer so a frame is actually in flight.
mainHandler.post { r.acquireLatestImage()?.close() }
```

`acquireLatestImage()` **会取走并丢弃最新的那一帧**。而屏幕静止时 MediaProjection 不产生新帧，
于是每次 grab 都重新注册的监听器永远等不到回调 → `GRAB_TIMEOUT` → 而 `look()` 把这个失败
**一律报成"请让用户授予屏幕录制权限"**，把 agent 引向完全错误的方向（去要一个本来就有的权限）。

**重写为"常驻监听器 + 最新帧缓存"**：

- 整个会话**只注册一个**监听器，不断把最新一帧解码进缓存。没有监听器替换、没有抢帧。
- `grabBlocking(wantFreshMs)` 先短暂等待**比缓存更新**的帧（这样"操作完再看一眼"能看到变化），
  等不到就**直接把缓存那一帧给你**——屏幕没变，上一帧本来就是对的，不该报错。
- 只有在**从未拿到过任何一帧**时才报 `NO_FRAME_YET`。
- `ensureDisplay()` 失败时清理干净半成品（reader/display），下次调用能干净重试。

**并且把错误信息拆开**：只有 `NO_CONSENT_DATA` / `NOT_PROJECTING` 才会说"请授予录屏权限"；
其他情况说的是"这次没抓到画面，直接再调用一次 look() 重试即可，**不要**要求用户重新授权"。
这正是 agent 自己就能恢复的场景，不该去打扰用户。

`ScreenCaptureErrorTest` 钉住这个区分（含"未知错误一律不归咎于权限"——宁可少提示，
也不要让用户去重新授权一个本来有效的权限）。

顺带把"整帧同色"的判定抽成纯函数 `ScreenPixels.isUniform()` 并加了**性能护栏**：
2200×1440 的帧做 200 次判定必须在 500ms 内完成，防止有人不小心写成 O(n) 全量扫描。

### 移除 APK 里写死的厂商信息

先确认一件事：**APK 里从来没有硬编码过 API Key**。扫描整个 APK 的 `sk-` 凭证为 0——
Key 只存在你手机的 SharedPreferences 里，从未进过 APK。写死的只有**厂商端点和模型名**。

现在全部移除，应用**不认识任何厂商**：

| 位置 | 原状 | 现在 |
|---|---|---|
| `build.gradle.kts` | `DS_BASE_URL` / `DS_MODEL` / `DS_MODEL_FAST` 三个 BuildConfig 字段 | 已删除，无任何内置默认值 |
| `AgentRuntime.baseUrl/modelName` | 回落到 DeepSeek 端点与模型 | 默认为空，**完全由用户填写** |
| `isConfigured` | 只看 Key 是否非空 | 需要地址 + Key + 模型三者齐全，并用 `configProblem()` 说清**差哪一项** |
| `/api/models` | 返回写死的两个模型名 | 返回用户配置厂商的**真实模型列表** |
| `/api/aim/models` | 同上 | 调 `GET {baseUrl}/models`（OpenAI 兼容）**实时检测** |
| `/api/aim/apikeys` 的 provider | 写死 `"deepseek"` | 从配置的 host 推导 |
| 设置面板提示语 | 预填 DeepSeek 端点/模型 | 通用示例，首次进入直接提示"配置未完成：还没有填写接口地址" |

`/api/models` 在页面加载时被调用，所以走**缓存**立即返回、避免卡住首屏；
真正的实时检测放在设置面板里由用户主动触发（那里本来就有加载态）。

**顺带修掉一个 UI 误导**：桌面版有个"多厂商 Key"面板（opencode/deepseek/openai/… 九个快捷按钮），
但本应用**只有一个** Key——点 openai 再点 deepseek 只会覆盖同一个 Key。已在构建转换里删掉那排按钮
并换成如实说明。整个 APK（含 web 资源）现在 `deepseek` 命中数为 **0**。

### 转换步骤自己的 bug：一个哨兵检查
给 app.js 做替换时，我把 Kotlin 原始字符串的引号数数错了：

```kotlin
Rewrite("""aim_model: "opencode/deepseek-v4-flash-free"""", """aim_model: \"""")
//                                                                    ^ 生成 `aim_model: \"`，非法 JS
```

这会**让整个前端挂掉，而所有日志都正常**——和之前那个"全黑截图"是同一类静默故障。
除了修正写法，还加了两道构建期断言：替换后 `app.js` 必须包含 `aim_model: ""`，
且**不得出现任何转义引号**。并用 `node --check` 验证过生成的 JS 语法。

- **WebView 加载**：真机上已确认页面能加载、内嵌服务能响应（截图就是证据），
  但**这次修完 CSS/JS 路径后还没有在真机上复验**。
- **MediaProjection 截屏 / AccessibilityService 手势注入 / ML Kit OCR**：依赖真实 Android 运行时，
  本机无 adb 设备、无 KVM 模拟器环境，故**只做了静态验证（编译通过、权限/组件/APK 结构正确），未做运行时验证**。

装到手机上后，如果哪里不对，最有效的排查方式是用 `adb logcat` 看标签 `MainActivity`（含 `[web]` 控制台输出）和 `ApiServer`。

### 去掉原生底栏，设置并入界面

原来底部有一条原生黑栏（"ChinAI3 · Android" + 「权限/设置」按钮），占掉一整条屏幕高度，
而且和界面里已有的 ⋯ 菜单重复。

现在：
- **原生底栏删除**，WebView 占满整个屏幕。
- 「权限 / 设置」作为 **⋯ 菜单的第一项**注入（构建时插入，带 `i-settings` 图标），
  通过 JS 桥 `ChinAI3.openSetup()` 打开原生面板——那里才有录屏 / 无障碍 / 文件夹 / 模型 API。
- 用 `onclick="try{ChinAI3.openSetup()}catch(e){}"` 包住：**同一份 HTML 在桌面浏览器里打开不会报错**。
- 注入带断言（`check(rewritten.contains("androidSetupBtn"))`），上游菜单结构变了构建会红，
  不会静默丢掉入口。
- "本地服务未启动"的兜底页也加了同一个入口——否则服务没起来时用户会被困住，连权限都没法授。

### 真机反馈第四轮：8 项

#### 1–4 · 四个"不可用"的功能

| # | 现象 | 根因 | 修法 |
|---|---|---|---|
| 1 | 朗读不可用 | `/api/tts` 是空壳 | 接 Android 自己的 `TextToSpeech`（`Speaker`）：语言跟随系统、回落中文→英文，引擎**异步初始化**（初始化失败不能卡住请求线程），长文本截断到 3000 字避免念不完 |
| 2 | 收藏不可用 | `GET /api/favorites` 返回 `{items:[]}`，而前端要的是**裸数组**（`Array.isArray` 检查），所以永远显示空 | 真实现 + `JsonListStore` 持久化；`POST` 支持按 id upsert |
| 3 | 长期记忆不可用 | 模型输出里带 markdown 代码块或前后解释时 JSON 解析失败，却只回 `saved:false`，UI 显示"内容未变"——**看起来像没坏** | 重试一次 + 剥掉 ```json 围栏；**两次都解析不了就把原始摘要存进 `notes`**，而不是假装"无事发生"；未配置模型时如实说明 |
| 4 | 日程不可用 | 全是空壳 | 真实现 CRUD + **立即执行**（把任务文本喂给 agent 并把结果记回条目），外加一个**每分钟的定时器** |

日程的定时器我做了但**有限制，必须说清楚**：只支持 `{"type":"time","when":"HH:mm"}`，
且**只在 App 进程存活时生效**——没有接 AlarmManager/WorkManager，所以设了 09:00 而 App 没在跑就不会触发。
cron/事件类型的条目**不会自动触发**，`ScheduleTiming.describe()` 会在界面上明说"仅手动执行"，
而不是静默地永远不响。触发时间用**"到点即触发"**而非"恰好那一分钟"，否则 09:00 的日程在 09:07 打开 App 就永远错过了。

#### 5 · 无法删除单条对话 —— 一个"桌面专属"残留

```js
const hMultiBtn = $("#hMultiBtn");   // 已移入右键菜单，侧栏不再有按钮
if (hMultiBtn) hMultiBtn.addEventListener("click", ...)
```

桌面版把多选入口挪进了**右键菜单**，而这份 WebView **拦截了右键**，`#hMultiBtn` 元素也已删除
→ **没有任何途径进入多选 → 无法删除任何一条对话**。

JS 早就写好了，只是缺那个元素。构建时把它注入回历史记录 ⋯ 菜单即可，无需改一行 JS。

#### 6 · 去掉截图 / 活动上下文 / 控件树

顶栏那三个按钮（`shotBtn` / `ctxBtn` / `ctxTineBtn`）在桌面版有意义，在 Android 上是多余的：
agent 自己会用 `look()` 截图、自己读无障碍树。已从顶栏移除。

#### 7 · 眼睛设计：无障碍优先，Look 保底

之前是**视觉优先**，现在按你说的倒过来：

- **主眼 `read_screen()`** —— 读无障碍控件树。返回**应用自己的文字**（没有识别误差）和
  **真实控件坐标**，几百字节而不是一张截图加一次视觉往返。
- **副眼 `look()`** —— 只在 `read_screen()` 报告"这个界面几乎没有无障碍信息"时用（游戏/视频/自绘界面）。
  树的可信度由 `ScreenReading.isInformative` 判定（文字数/可点数阈值），并把这个判断**明确告诉模型**。
- **`tap_text()` 也改成树优先**：先在树里精确定位（含"最近的**可点祖先**"，因为标签常常挂在不可点的子节点上），
  找不到再用 OCR。这是准确率的实质提升。

#### 8 · AI 偷懒 —— 光靠提示词不够

两件事：

1. **提示词**加了一节铁律：只有工具调用才算做事；不要写"现在我点击了搜索框……"这类旁白；
   做不到就直说；没有读屏/截图的返回就不要假装看到了。
2. **运行时可检测的守卫** `LazinessCheck`。判定条件是三者的**合取**：

   - 这一轮**零**工具调用，且
   - **用户请求**像是要在手机上操作（打开/发送/点击/截图…），且
   - **回复**声称"已完成"

   只看回复不行——`"我已经帮你写好了这段话"` 是诚实的，`"已发送消息给张三"` 又不含任何关键词。
   用**用户请求**做判别器，写作/翻译类任务天然不会命中，误报被压到很低。命中时直接在回复后附上警告，
   提示用户核对屏幕并让它"用工具重做一遍"。

#### 日程定时器：从"进程活着才跑"改成 AlarmManager 唤醒

之前是**进程内轮询**——App 没在跑，设了 09:00 也不会响。这等于没有日程。

现在改成 **AlarmManager 精确闹钟**：

- `ScheduleTiming.nextTriggerAt()` 算出**下一次该触发的时刻**（纯函数，可测），
  `ScheduleAlarmScheduler.reschedule()` 只挂**一个**闹钟。任何增删改/切换/执行后都会重排，幂等。
- 闹钟到点唤醒 `ScheduleAlarmReceiver` → 拉起前台服务 `ScheduleRunService` 执行。
  **从精确闹钟启动前台服务，正是 Android 12+ 后台启动限制的豁免项之一**——这就是必须用
  AlarmManager 而不是自建定时器的原因。
- 前台服务类型用 `dataSync`（不是 `shortService`：后者 3 分钟上限，一次 agent 任务可能更久）。
- 开机后 `BOOT_COMPLETED` 会重排闹钟（重启会清掉）。
- 应用内还留了一个 **5 分钟的兜底轮询**，覆盖"精确闹钟被系统拒绝/延迟"的情况。
  **不会重复执行**：`runScheduleItem` 会写下 `last_run_day`，`isDue()` 拒绝同一天第二次。
- 面板里显示精确闹钟是否可用，不可用时给一个跳转系统设置授权的按钮；
  实在不行会退化成不精确闹钟（有偏差但不会永不触发）。

**三个诚实的能力边界**（都写进了代码注释）：

1. **App 被杀掉后，MediaProjection 也没了。** 所以唤醒后执行的定时任务**只能用无障碍树**
   （`read_screen` / `tap_text` / `launch_app`…），`look()` 会如实报告"需要重新授予录屏"，
   而不是假装看到了。大多数文本类任务是没问题的。
2. `type=time, when="HH:mm"` 是唯一支持自动触发的条件。**cron / 事件类型不会自动触发**，
   面板上会明说"仅手动执行"，而不是静默地永远不响。
3. 触发语义是**"到点即触发"**而非"恰好那一分钟"——否则 09:00 的日程在 09:07 打开 App 就永远错过了。

#### 反偷懒守卫已移除

按你的要求只保留**提示词**部分（"只有工具调用才算做事""不要写旁白""做不到就直说"），
`LazinessCheck` 及其测试已完全删除。提示词在第 8 节仍在生效。

### 长期记忆：仿照 opencode 插件的逻辑重做

来源是 `~/4/1/root/root/.config/opencode/plugins/memory.ts`（194 行）。它的核心不是"结构化字段"，
而是四件事：

1. **记忆就是文件本身** —— 一个 markdown 文件，一行一条、带日期，人能读也能手改：
   ```
   # Memory（ChinAI3 长期记忆）
   
   - [2026-10-15] 用户偏好用系统通知而不是弹窗
   - [2026-10-15] [习惯] 习惯用中文回复
   ```
2. **三个工具，由模型主动维护** —— `remember` / `forget` / `memories`
   （插件原样同名，`forget` 按关键词做包含匹配，所以给一个词就能删掉所有提到它的条目）。
3. **每轮对话注入系统提示** —— 条目原文 + 一段**告诉模型何时该写记忆**的规则。
   插件那句话点破了要害：光有一堆没人看的记忆是没用的，**没人往里写**的记忆更没用。
4. **进度汇报规则** —— 开工先说打算怎么做、每完成一步汇报、卡住立刻说、结束给总结、别写空话。

**之前的实现是桌面版 ChinAI3 的路子**（结构化 JSON + 一个"更新记忆"按钮让模型总结），
跟插件逻辑不一样，也不是你要的。现在**整份换掉**：

- 新增 `MemoryStore`：扁平条目 + 日期 + 可选标签，原子写入；旧的 `agent-memory.json` 彻底删除。
- 新增 3 个工具（`remember` / `forget` / `memories`），工具总数 29。
- 系统提示改为插件同构的段落：`# 身份设定` → 记忆条目原文 → 记忆使用规则 → 进度汇报规则。
  身份那一行按你的要求保持 **ChinAI**，没有跟着插件改成 TSAI。
- 设置面板的四个字段变成**这份条目列表的视图**：按可选标签 `[习惯]` / `[职业]` / `[App]` 分组，
  **没标签的条目全部落在「备注」里，绝不会因为没标签就被藏起来**。
- 面板的「整理记忆」按钮也改成输出**条目**（不是 JSON），提示词明确要求 `- [YYYY-MM-DD] 内容` 格式；
  解析器容忍 JSON 数组 / 项目符号 / 纯文本行三种写法——模型答得稍微跑偏也应该产出可用的记忆，
  而不是回一句"内容未变"。

**插件里没有 Android 对应物的部分**：它区分 global / project 两级作用域。手机上没有"项目"这个概念，
所以只保留一级；这一条是如实删掉，而不是硬凑一个假的 project 作用域。

`MemoryStoreTest`（18 个用例）盯的正是"文件和人对不上"的那类问题，其中**抓到一个真 bug**：
`splitTag` 把日期前缀 `[2026-10-15]` 当成了标签，导致**每一条带日期的记忆都按日期分组**，
真正标了 `[习惯]` 的条目反而落到了「备注」。已修正为"日期形状的方括号一律不是标签"。

### 呈现层：把小任务折叠起来 + 一条实时状态

原来一次请求里的每个工具调用都独占一行（`Look · 0.5s`、`Tap · 0.3s`…），十个调用就把对话淹了。
现在由**独立的 `android-ui.js`（Android 专属，构建时注入）**接管呈现：

**① 小任务折叠** —— 连续的多个工具/思考节点折成一行，读起来像一个任务：

```
▸ 我先看一下当前屏幕，然后打开设置。        4 步 · 1.4s
```

点击展开，里面还是原来的逐条审计日志（输入/输出都在）。标签**优先用模型自己那句话**
（它动手前通常会说一句要做什么），没有就用动作兜底（`打开「微信」 → 点击「搜索」`）。

**② 实时状态条** —— 输入框上方一行，运行期间一直更新：

```
● 正在操作：设置 → 开发人员选项 → 内存（已耗时 12s）
```

路径从"导航类"工具推导（`launchApp`/`tapText`/`typeText`/`openUrl`/`webSearch`），
`look`/`readScreen`/`wait` 这类不是"去了哪里"，不进路径。用户躺着瞥一眼就知道没死机。

**耗时是"小任务总耗时"**：跨度的起点取第一个工具**开始执行**的时刻、终点取最后一个工具**结束**的时刻——
所以模型在两次调用之间的思考时间也算进去，否则你会看着它跑了 15 秒、却显示"1.4s"。
跨度用节点**到达**时打的墙钟戳（写在 seg 对象上，`app.js` 按引用存进 `messages`，所以**存进历史后依然准确**）；
墙钟不可信时（例如历史记录里所有节点是同一时刻渲染的）退回"工具耗时之和"。取两者较大值。

**为什么是单独一个文件**：桌面版 UI 仍是唯一真源，一行不改。`web-android/` 只放 Android 专属的
`android-ui.js` + `android-ui.css`，构建时 `syncWebAssets` 拷进 assets 并在 `</head>`/`</body>` 前注入。
注入带断言，`index.html` 结构一变构建就红。

#### 这段 DOM 代码用真实浏览器测过（21 个用例）

折叠会把节点**移出** `.body`，所以任何"按索引找对应 segment"的映射在一折之后就会错位。
这个坑不是理论——`tools/test-android-ui.js` 里 C 组就是它：文字节点两侧各折一组，
断言**第二组的标签必须是第二句旁白，而不是第一句**。

```
$ node tools/test-android-ui.js app/web-android/android-ui.js
  21 passed, 0 failed
```

跑法：`npm i jsdom` 后 `gradle checkAndroidUi`（缺 jsdom 时该任务**优雅跳过并提示**，
不让 Android 构建依赖 JS 工具链）。

测试里也**抓到一个真 bug**：`stamp()` 会给所有节点打上同一时刻的戳，
导致墙钟耗时恒为 ~0、小任务时间只显示最后一个调用的耗时（3.5s 显示成 0.5s）。
已改成"取工具耗时之和与观测跨度的较大值"。

### 出错即崩：`String.formatted` 把**所有**错误都掩盖了

真机截图里的错误：

```
No virtual method formatted([Ljava/lang/Object;)Ljava/lang/String; in class Ljava/lang/String;
```

`String.formatted` 是 **API 34**。之前我把它加进了白名单，理由是"只在工具搜索/护栏的报错路径里，用不到"。
**这个判断是错的**，而且错得很关键：

```java
// dev.langchain4j.internal.Exceptions
public static IllegalArgumentException illegalArgument(String format, Object... args) {
    return new IllegalArgumentException(format.formatted(args));   // ← API 34
}
```

`Exceptions` 是 LangChain4j 里**到处都在用的**——任何校验失败、工具异常、重试提示都会走它。
所以**每一次真正的报错，都会被它二次砸死**，把真实原因换成一句 `NoSuchMethodError`。
模型前面说的"前两次启动微信都报了个内部错误"，很可能就是同一个东西。

排查过程：
1. 扫了所有依赖 jar，确认引用方是 **3 个**：`langchain4j-core`（`Exceptions`、`RetryUtils`、`ChatRequest`、
   `ChatResponse` 等 9 个类）、`langchain4j`（4 个类）、`slf4j-simple`（`SimpleLogger`）。
2. 确认 core-library desugaring **救不了**：`desugar_jdk_libs` 里确实带 `java/lang/String` 的
   `formatted` 实现，但 D8 **没有**为它生成 `j$.lang.*` 重定向（对比 `j$/util/stream` 是有的）。

**修法**：`"fmt".formatted(args)` 与 `String.format(fmt, args)` **语义等价、栈形状完全一致**
（接收者就是第一个参数），所以是**纯字节码替换**：

```
INVOKEVIRTUAL java/lang/String.formatted([Ljava/lang/Object;)Ljava/lang/String;
  ->  INVOKESTATIC java/lang/String.format(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;
```

由 Gradle 任务 `patchStringFormatted`（ASM）在构建期改写已解析的 jar，幂等、每次构建都跑。
没有用"排除模块 + 重新声明依赖"的办法，因为那意味着手工维护它们的整条传递依赖链。

**并且把 `String.formatted` 从白名单里删掉了**——`checkAndroidApi` 现在会在它复活时**直接让构建失败**，
而不是又一次悄悄发布一个会崩的包。当前：

```
$ gradle checkAndroidApi
findings : 0 unaccepted / 36 allowlisted

$ (扫描 APK 的 dex)
APK 内 String.formatted 调用点: 0   ✅
APK 内 String.format 调用点: 658
```

### 同族问题：`CharSequence.isEmpty()` 是 API 35

`StringBuilder` / `StringBuffer` 从 `CharSequence` 继承了 `isEmpty()`，而它**到 API 35 才有**
（`core-oj.jar` 里没有，`String.isEmpty()` 那种 API 9 的老方法另说）。langchain4j 的 SSE 解析器
`DefaultServerSentEventParser` 对**每一行**都调一次，于是 Android 12 上：

```
NoSuchMethodError: No virtual method isEmpty()Z in class Ljava/lang/StringBuilder;
  at DefaultServerSentEventParser.parse(...)      <- OkHttp Dispatcher 线程
```

它死在 OkHttp 的 dispatcher 线程里，应用的 try/catch 完全管不着，进程直接没了——所以表现就是
「一发消息就闪退，且没有任何日志」。

修法和 `formatted` 同一套路：栈形状不变，改成调用本地兜底

```
INVOKEVIRTUAL java/lang/StringBuilder.isEmpty()Z
  ->  INVOKESTATIC com/chinai3/android/agent/ApiShim.isEmpty(Ljava/lang/CharSequence;)Z
```

`StringBuffer` 那条也要改（`OpenAiStreamingResponseBuilder` 拼流式工具调用时用），
否则修好解析器之后会在收尾阶段再崩一次。

**这个 bug 为什么之前没被 `checkAndroidApi` 抓到**（已修）：旧版脚本只收带 `since=` 属性的
`<method>`，而 api-versions.xml 里「跟着类一起出现」的方法是**不带** `since` 的；它也只沿
`extends` 链找，不看 `implements`，所以声明在 `CharSequence` 接口上的方法永远查不到。
两处都补上之后，这类「类很老、方法很新」的问题会当场失败。


### 出错后自动发「继续」

用户在这种时候的下一个动作几乎一定是打「继续」，那就替它做。逻辑放在 `android-ui.js`：

- 只在**本轮已结束**且最后一条回复含 `出错` 时触发；
- **致命错误不重试**（配置未完成 / 未授权 / 权限 / 未找到应用 / 消息序列不合法）——
  这些重试一百次也没用，只会刷屏；
- **最多自动重试 2 次**，超出就提示"已连续自动重试 2 次，仍出错，请手动处理"；
- 手动发送会**重置**重试预算；
- 同一条消息**不会重复触发**；
- 状态条上会显示"执行出错，已自动发送「继续」（1/2）"，不让它偷偷发生。

DOM 测试从 21 个扩到 **26 个**，新增的三组正是上面这三条规则（会重试 / 致命不重试 / 有上限且手动重置）。

### 🔴 真正的原因：整个前端增强层一直在 404

你说"几个问题都没有变化"——**是对的，而且比这更严重**：

```
index.html 里引用：  <link href="android-ui.css">  <script src="android-ui.js">
生成到 APK assets：   assets/web/android-ui.css  assets/web/android-ui.js  ✅ 都在
ApiServer 的路由：    /  /index.html  /app.js  /style.css  /favicon.ico   ← 没有这两个
```

**文件在 APK 里，但没有任何路由去提供它们** → 浏览器拿到 404 → **整个 `android-ui.js` 从来没执行过**。

所以**上一轮和这一轮的所有前端改动全部是死代码**：

| 功能 | 实际状态 |
|---|---|
| 小任务折叠（`▸ 找到设置 · 1.4s`） | 从未生效 |
| 输入框上方的实时状态条 | 从未生效 |
| 出错自动发「继续」 | 从未生效 |
| 深度思考开关（⋯ 菜单） | 从未出现 |
| 拍照二级菜单 | 从未出现 |

而且**一声不响**——没有报错、没有提示，功能就是不出现。这也解释了为什么上一轮的截图里工具调用
仍然是 `Readscreen · 0.1s` / `Listapps · 0.6s` **一行一个**，根本没被折叠。

**我之前的验证方式有系统性缺陷**：我只验证了"文件打进了 APK"，**没验证"服务器能提供它们"**。
前者能自动检查，后者纯靠手工写的路由，两者之间没有任何东西把它们绑在一起。

**修法**：
1. `ApiServer` 增加**通用静态路由** `get("/{file}")`，提供 `assets/web/` 下的任意一层文件
   （桌面版本来就是 Flask 的 static 路由，这是它应有的行为）。
2. 守卫抽成纯函数 `WebAssets.resolve()`：**拒绝 `/api` 前缀、`..`、路径分隔符、空名、含 NUL**
   —— 这是防路径穿越，不是普通 404，所以单独写了 11 个用例钉死（含 `../secret`、`a/../../b`、
   `..\..\windows`、`app.js\u0000.png`）。
3. **新增构建期校验 `gradle checkWebAssets`**：解析 index.html 里所有本地 `src=`/`href=`，
   逐个断言"文件在磁盘上"**且**"ApiServer 有路由（显式或通用 fallback）"。缺任何一个直接构建失败。

校验器**在修复前确实会失败**（我特意用去掉通用路由的副本验证过）：

```
=== UNREACHABLE ASSETS — these features will silently do nothing ===
  android-ui.css: present on disk but ApiServer has no route for it
  android-ui.js: present on disk but ApiServer has no route for it
退出码=1
```

这类"静默失效"的坑这个项目已经踩过三次（全黑截图、坏掉的 app.js 语法、这次的 404），
共同点都是**"看起来一切正常"**。所以三次都补了自动校验，而不是只修一次。

### 第五轮：尽责、深度思考、拍照、被拦截就操控浏览器

#### 1 + 4 · 提示词：查资料要查到"能回答"，抓不到就操控浏览器

原来只说"webSearch 然后 fetchUrl 打开最相关的几条"，太软。现在写死了两件事：

**「打开网页不叫完成任务」** —— 用户要的是**答案**，不是"我已经打开了某某网站"。
明确列出一次完整查资料的五步（搜 → 开 2–3 条 → **把正文读完并抽出具体内容** → 不够就换词再搜 → **用自己的话给出答案并注明来源**），
并点明"如果你停下来、用户还得再问一次『然后呢？』，那就是你偷懒了"。

**「网页抓不到就操控浏览器看」** —— 有些站点禁止抓取（403 / 验证码 / 需要登录 / 正文是 JS 渲染的空壳）。
现在给了明确路线而不是让它放弃：

```
openUrl("https://...")   → 系统浏览器打开
wait(3000)               → 等渲染
read_screen()            → 读无障碍树；拿不到正文就 look() 看截图
scroll("down") / look()  → 需要时往下翻继续读
```

需要站内操作（登录、站内搜索框）也走这条线：`tap_text("搜索框")` → `typeText(关键词)` → `tap_text("搜索")`。
并说明：**浏览器能看到的就不算"拿不到"**；只有浏览器也读不到（必须扫码/本人支付）才如实说卡在哪。

#### 2 · 深度思考：之前是「根本没有」

两个原因，都得修：

1. **服务端从来没发过 `aim_think`** —— 我搜过整个 Java 源码，一次都没有。所以 UI 里那个「思考」折叠框永远不会出现。
2. **`returnThinking` 没开** —— LangChain4j 的 `AiMessage` **本来就有 `thinking()` 字段**，
   open-ai 模块也支持 `reasoningContent`／`reasoningEffort`。但不开 `returnThinking(true)`，
   服务端就算推理了，LangChain4j 也会把它丢掉。

现在：模型构建时按开关加上 `reasoningEffort("high")` + `returnThinking(true)`，
`runTurn` 把 `aiMsg.thinking()` 作为 `{"aim_think": ...}` 发出去，UI 就渲染成可折叠的「思考」框。
**⚠ 调用照常显示**——`aim_think` 是独立的一段 segment，不影响后面的 `aim_tool`（小任务折叠也照旧）。

UI 里在 **⋯ 菜单**加了「深度思考：开/关」开关，状态从 `/api/config` 读回，不靠猜。
（用不支持的模型时这些参数会被忽略，行为退化为普通回答，不会报错。）

#### 3 · 拍照发送（附件按钮的二级菜单）

附件按钮原来直接弹文件选择器。现在点它出**两项菜单**：

```
📷 拍照
📎 选择文件
```

- 「选择文件」原样走 `pickFiles()`（原有链路不变）；
- 「拍照」调 `ChinAI3.pickCamera()` → 原生用 **FileProvider** 给相机一个 `content://` URI，
  照片直接落进 `uploads/` 目录 → 回调 `window.ChinAI3OnPhoto(name, path)` →
  推进 `attachedFiles` 并刷新文件条。之后和上传的文件走**完全同一条路**，被 `/api/chat` 当作真实图像送给视觉模型。
- 取消拍照会**删掉那个 0 字节文件**，不会在附件列表里留垃圾。

实现上有个细节：app.js 已经把 `pickFiles` 绑在 `#attachBtn` 上，而 `stopImmediatePropagation` 挡不住
（同一元素上的监听器按注册顺序执行）。所以用 `cloneNode(true)` 换掉那个节点——**不碰 app.js 一行**。

#### DOM 测试从 26 扩到 37 个

新增四组：二级菜单出现且「选择文件」正确回落、拍照调用原生桥、原生回调正确附加照片、
深度思考开关状态翻转。过程中还**暴露了一个真实健壮性问题**：`fetch` 在部分嵌入式环境不存在时，
点击开关会**同步抛异常**（`.catch` 拦不住同步抛），已改为 `try/catch` 包裹。

### 第六轮：AI 给小任务命名 + 可默认展开操作过程

#### 让 AI 自己命名小任务（不改协议、不加工具）

思路：**不新增工具、不改流式协议**。让模型用**单独一行的 `【标题】`** 来分段：

```
【看懂当前界面】
read_screen()
【打开设置】
launchApp("设置")
```

提示词里写死规则：写"这一步要达成什么"、**不要写工具名**、≤12 字、只在新阶段开始时写、
写完必须立刻真的调用工具。并告诉它为什么——**界面上同一标题下的操作会被折叠成一行，
标题是用户唯一能直接看到的东西**。

前端识别单独成行的 `【…】`，把它提升为折叠行的标题。

**一个测试抓出来的设计问题**：一开始我把"作为标签来源的那一行"统统隐藏，避免重复显示。
但小组标签会**截断到 30 字**——如果来源是模型的旁白，隐藏原文就等于**把 30 字之后的内容丢了**。
现在只有**专门的 `【标题】` 行**才会被隐藏（它本来就短、且被完整复现），
旁白仍完整保留在对话里（标签只是摘要）。

#### 操作过程可默认展开

⋯ 菜单新增「操作过程：折叠／展开」。默认折叠（手机上一行一个任务是对的），
但**排错或复核时想一眼看全过程**就切到展开——切换会**立即作用于已有的所有小任务**，
不只是之后新建的。状态同样持久化在 `/api/config`，重进不会忘。

顺带把「深度思考」和「操作过程」两个开关抽成同一个 `addMenuToggle()` 辅助函数，
两者的读取/持久化/回显逻辑只写了一遍。

DOM 测试 37 → **47**，新增四组：模型标题被正确采用、没有后续分组的标题不会被吞掉、
**普通旁白不能被误判成标题**（就是这条抓到了上面那个丢信息的问题）、展开开关状态翻转。

### 第七轮：可关掉小任务分组 + 完成后自动折叠整段操作

⋯ 菜单现在有四个开关（都持久化在 `/api/config`，重进不会忘）：

| 开关 | 默认 | 作用 |
|---|---|---|
| 深度思考 | 关 | 让模型先推理，推理过程显示为「思考」 |
| 操作过程 | 折叠 | 每个小任务默认展开还是收起 |
| **小任务分组** | 开 | **关掉就恢复成原来"每个调用一行"** |
| **完成后折叠** | 开 | **一轮结束后，从第一个动作到最后一次工具调用自动收成一行** |

**「小任务分组」关掉时必须还原已有的消息，而不只是影响之后新建的**——所以实现里加了
`unwrapAll()`：把已生成的 `subtask` / `turn-log` 拆开、按原顺序放回。
这里踩了个坑：`<details>` 的解包如果直接搬 `firstChild`，会把 **`<summary>` 也倒进正文**，
于是消息里混进游离节点、后续的分组检测彻底失效。修好后 `unwrap()` 只搬**内容容器**的子节点。
另一个坑：标题行的 `promoted`（隐藏）状态在取消分组后没被撤销，**模型写的标题就永久消失了**——现在会一并还原。

**「完成后折叠」的设计取舍**（测试逼出来的）：
- **只在回合结束后**折叠——运行中折叠等于把用户正在盯的进度藏起来；
- **只有一个分组时不加外层**——那一步已经是一行收起的 subtask 了，再套一层纯属多余、还多一次点击；
- 多个分组（或关掉分组后的扁平列表）才加外层，这才是"从第一行到最后一次工具调用"；
- **最终答案必须留在折叠块外面**——否则这个功能会把用户真正想看的东西埋掉。测试里专门断言了这一点。

DOM 测试 47 → **69**，新增：分组开关能还原**已有**消息、再打开能重新分组、扁平模式下整段折叠、
多分组时外层包裹、运行中不折叠、结束后立即折叠、关掉折叠能还原。

### 第八轮：补图标

之前 ⋯ 菜单里四个开关**全是同一个齿轮图标**（`addMenuToggle` 里把 `#i-settings` 写死了），根本分不清谁是谁。

新增 4 个图标（另有 1 个备用），放在 **`app/web-android/android-icons.html`**，
由 `syncWebAssets` 拼接到 `<body>` 之后——**不写进桌面版 index.html**，
这样重新同步上游时不会冲突：

| 图标 | 用在哪 | 形状 |
|---|---|---|
| `i-sparkle` | 深度思考 | 星芒（比"大脑"更贴近"推理"） |
| `i-layers` | 操作过程 | 叠层 |
| `i-group` | 小任务分组 | 两条横排合成一组 |
| `i-collapse` | 完成后折叠 | 上下箭头对压 |
| `i-steps` | 备用 | 步骤列表 |

顺带把折叠行前面那个 `▸` **文本字符换成了 SVG**（`#i-chevron`），
旋转动画由同一套 CSS 驱动，不再依赖字体里有没有这个字形。

#### 又把一类"静默失效"纳入了校验

引用一个不存在的图标（比如拼成 `#i-sparkel`）**不报错，就是什么都不显示**——
和之前那个 404 是同一类问题。所以 `checkWebAssets` 现在同时检查图标：

```
check-web-assets: 51 icon symbol(s), 30 referenced
```

它扫 index.html **和** android-ui.js（JS 里图标名是字符串参数，不是 `href`，所以单独提取）。
用注入错别字的副本验证过，确实会失败：

```
=== UNREACHABLE ASSETS — these features will silently do nothing ===
  i-sparkel: referenced but no <symbol id="i-sparkel"> exists
退出码=1
```

### 第九轮：错位、标题重复、不清爽

真机截图终于证明**前端这一层是活的**（`▸ 操作过程 20 步 · 25s`、`▸ 思考`、带耗时的分组行都出现了）。
三个问题：

**① 标题重复 + 带大括号。** 根因是标题**没有独立成段**：模型写了
`【打开米家】` 又在下一行写了 `我先启动米家应用。`，中间没有工具调用，于是 app.js 把两行
**合并进同一个文本段**。而我的识别规则要求"整段就是一个 `【…】`"，所以永远不匹配 →
标签回落成整段原文（带括号、把旁白也截进去），而原文又原样显示了一遍。

改成从**段落的第一行**提取标题（同时支持 `【标题】正文` 同行的情况），
并且**标题只有在真的成为分组标题时才隐藏**——由"是否形成了分组"决定，不是无条件隐藏。
所以"只有一个动作、没有形成分组"的阶段，标题会照常显示，信息不丢。
关掉分组时，被剥掉的标题会**从原文还原**（`_androidRawText`）。

**② 点和线错位。** 桌面版的时间轴圆点是 `.step::after { left: -17px }`，按 `.step` 自己的父级定位。
折叠把 `.step` 换了一层父级，圆点就飘了。现在**分组内的逐条圆点直接去掉**，由分组行携带一个标记——
而不是硬把圆点挤进另一个缩进。

**③ 不清爽。** 之前是三层嵌套（操作过程 > 小任务 > 调用）。现在收紧了组内间距与缩进。

#### 附赠：修掉一个会**卡死界面**的自激循环

排查过程中发现 `markTaskLines` 每次 `enhance` 都无条件写 `classList`，
而 MutationObserver 又在监听 `class` 变化——**自己喂自己**，微任务永不释放，事件循环被饿死。
（jsdom 里 `classList.add` 写入已存在的值也会产生变异记录；Chrome 只是碰巧优化了。）

两处都改了：**所有重复的 class 写入走幂等的 `setClass()`**，且 **observer 不再监听属性变化**
（`childList` + `subtree` 足够）。一秒一次的 tick 只做需要轮询的两件事（耗时显示、回合是否结束），
不再重跑整个 scan。

顺带把 `scan()` 里那个 `catch {}` 改成 `console.error`。
**这次排查之所以快，正是靠它**——异常不再被吞，`adb logcat` 里 `[web]` 就能看到。

DOM 测试 69 → **76**，新增：标题与旁白同段时标签只取标题且不含括号、
正文不再重复标题、旁白保留、关掉分组后原文完整还原。

### 第十轮：取消"小任务"，改为"每 N 步折叠 + 完成折叠"

把上一轮的 `【标题】` 命名那套**整个撤回**（模型不再被要求写标题，前端不再识别、不再隐藏、
不再从原文里剥字），换成两条更机械、更可预测的规则：

| 开关 | 默认 | 作用 |
|---|---|---|
| **每 N 步折叠** | 5 | 每 N 次调用合并成一行；点击在 关/3/5/8/10/15/20 之间循环 |
| **完成后折叠** | 开 | 一轮结束后整段收成**一行** |

规则细节（都由测试钉住）：

- **每 N 步**：把每段连续调用按 N 切块。**不足 N 的整段也会折**（3 次调用留 3 行散着更乱），
  但**单独 1 次调用不会为它建一行**。
- **完成后折叠**：先**把 N 分块解开**，再把整段包成一行——即"结束后只有一行"，
  **不是**"一行套一行"。展开后看到的是完整扁平日志，而不是要点两次的嵌套结构。
- 切换任一开关都会**立即重塑已有消息**，不只是影响之后新建的。
- 最终答案**永远留在折叠块外面**（有测试专门断言，否则这功能会埋掉用户真正想看的东西）。

菜单现在是四项：深度思考 / 操作过程 / **每 N 步折叠** / 完成后折叠。

`addMenuToggle`（布尔）之外新增 `addMenuCycle`（多值循环），两者共用读取/持久化/回显逻辑。

DOM 测试重写为 **54 个**，覆盖：分块数量、余数处理、单独调用不折、改 N 后重塑已有消息、
关掉折叠恢复原始显示、完成后只产生一行且不嵌套、运行中不折叠、答案不被吞、
状态条、二级菜单、拍照回调、自动继续（含致命错误不重试）、四个开关齐全且**确认"小任务"开关已消失**。

### 第十一轮：提速（**深度思考原样保留**）

慢的**主因不是模型慢，是"每个动作都要一次完整模型往返"**。四处改动：

**① 允许一轮里批量执行多个动作（最大的一处）。**
原提示词写着"一次只做一步，做完看结果再决定下一步"——于是"点搜索框 → 输入 → 点搜索"
要串三次模型往返，每次好几秒。现在明确告诉模型：**确定的连续动作合并成一轮发出**，
只有"需要看结果才能决定下一步"时才拆开。典型流程也改成了批量示例。

**② `launchApp` 自己等前台切换，删掉 `wait(2000)`。**
以前每次都盲等 2 秒，还要再花一轮看界面。现在 `launchApp` 轮询前台包名，
通常 300–800ms 就返回"前台已就绪"，并且**如实报告被弹窗挡住**的情况。
提示词也明确写了"不要再写 wait(2000)"。

**③ 并行执行"只读"工具。**
`ToolScheduler` 把一轮调用切成若干组：**连续的只读调用并发执行**（`webSearch`/`fetchUrl`/
`readFile`/`listDir`/`deviceInfo`/`listApps`/`clipboardGet`/`memories`），
其余（点击/滑动/输入/启动应用/写文件/记忆写入）**严格串行**。

> **为什么 `readScreen`/`look` 不算只读**：它们确实只读，但读到的是**设备状态**，
> 并发的兄弟调用可能正在改这个状态，快照就不可信了。这条也写进了测试。

结果**按原始顺序回收并发射**——`assistant(tool_calls)` 与 tool 消息的邻接关系、
以及前端按位置解析的流，都不受调度方式影响。

**④ `look()` 的固定等待从 900ms 降到 250ms。**
MediaProjection 一两帧内就有新画面；屏幕静止时缓存帧本来就是对的。

**深度思考一个字没动**，反而更值得开着——批量化之后模型每次决策的"含金量"更高。

新增 `ToolSchedulerTest`（9 个用例）钉住：点击类绝不并发、只读连发才合并、
动作把只读段切开、顺序永远保持、空轮次、以及**显式断言所有写操作都被排除在并发集合之外**
（防止以后有人"顺手"加进去）。

### 第十二轮：电话 / 语音插话 / 切回 / 写文件 / 图片

#### ① 电话 + 后台语音插话

**电话**（`Phone`）：`findContact(姓名)` → 查通讯录；`dial(号码)` → 只把号码填进拨号盘，
用户自己按拨号键（**误听的号码不会自己拨出去**）；`call(号码)` → 直接拨，需要 `CALL_PHONE`，
提示词要求**先复述号码给用户确认**。没权限时会明确告诉你去哪授权，而不是静默失败。

**语音插话**：任务在后台跑时，用 5 秒窗口说一句话（通常是「继续」，也可能是纠正），
直接**送进正在执行的那一轮**：

- `VoiceInput` 用系统 `SpeechRecognizer`，5 秒后强制收尾；
- 一轮 `runTurn` 是个长调用，没有"中途发消息"的入口，所以 `AgentRuntime` 加了一个**插话队列**，
  在每轮模型调用前取出并作为用户消息注入，同时在流里回显"（收到你的插话）"；
- 没有任务在跑时，识别结果当普通消息发出去；
- **每一种失败都如实报**（没有识别引擎 / 没麦克风权限 / 需要网络 / 没听清 / 5 秒超时），
  否则这个功能看起来就像不存在；
- 入口在 ⋯ 菜单「语音插话（5 秒）」，设置面板可一次性授予 麦克风 / 电话 / 通讯录 权限。

> ⚠️ **语音部分我无法在本机验证**（没有麦克风、没有识别引擎）。逻辑和错误路径是完整的，
> 但真机行为需要你确认。

#### ② 完成后切回，但"保持播放"的除外

`KeepFocus` 判断这一轮是不是**故意留下一个持续状态**：打开的是视频/音乐类应用（抖音、B站、
腾讯视频、网易云…）、按了媒体键、打开的是视频网站，或者回复里明说"正在播放"。
命中就**不把用户拽回 ChinAI3**——从刚点开的视频里弹出来比不切回更糟。
其余情况照常切回。新增 11 个用例覆盖两个方向（该切回时要切回，该留下时要留下）。

#### ③ 写不了文件（连 txt 都不行）——一个真 bug

`Storage.resolveTreeFile(path, create = true)` 把**最后一段也当目录创建**。
于是写 `notes.txt` 会创建一个**叫 notes.txt 的目录**，`openOutputStream` 必然失败。
新增 `treeFileForWrite()`：中间段建目录、**最后一段建文件**。
并且写入失败时**不再悄悄换到应用私有目录**，而是如实报错（否则用户以为写到了自己的文件夹里）。

#### ④ 图片

- **4.1 `readFile` 读图片**：以前只会回"这是图片，请用 look()"。现在**直接把图片送进视觉模型**
  （经 `Storage.readBytes` 读，所以**授权文件夹里的图片也能读**），并回一句"已把图片发给你了"。
- **4.2 下一轮就忘图**：附件只挂在"当轮的用户消息"上，所以追问一句图就没了。
  现在**最近 2 轮用户消息里的图片路径会被重新挂上**（从消息文本里的 `名字（/路径）` 反解）。
- **4.3 答一半被截断**：一次塞 10 张图会把输出预算烧光。做了三件事：
  **每轮最多 4 张图**（`MAX_IMAGES_PER_TURN`，超出直接丢弃并说明）、
  **`maxTokens` 4096 → 8192**、以及**检测 `finishReason == LENGTH` 并在流里明确提示"被截断了，
  可以让我接着写，或分几次做"**——以前这种情况看起来就像模型自己停了。

### 第十三轮：放大限制，token 交给用户

按你的要求把三个上限都放开：

| 原来的限制 | 现在 |
|---|---|
| 图片每轮最多 **4** 张 | **50** 张 |
| 图片只回挂**最近 2 轮**用户消息 | **所有历史用户消息**里的图片都回挂 |
| 输出上限**写死 8192** | **用户在设置里自己填**，默认 16384 |

**"不放走图片"怎么做的不失控**：新增 `AttachmentPlanner`——把历史里所有用户消息提到的图片路径
收集起来、**按路径去重**（同一张图提三次仍是一张）、超出 50 张时**保留最新的**。
按路径去重很关键：否则同一张图会在每轮被重复计数，几轮就把额度吃满。

**最大 token 可在「权限/设置 → 模型 API」里填**（输入框，只收数字，范围 256–200000），
存到 `/api/config` 的 `max_tokens`，模型构建时直接用。
**输出被截断时仍然会明确提示**（`finishReason == LENGTH`），所以调多大、什么时候该分次做，
你自己能看见反馈。

新增 `AttachmentPlannerTest`（8 个用例）钉住：跨轮保留、按路径去重、
超限时保留最新、顺序稳定、上限 50 生效。

> ⚠️ 说清楚代价：把 50 张图都塞进一次请求，输入可能有几 MB，
> 既慢又可能触发服务端的上下文上限。如果遇到"仍然答一半"，把 `max_tokens` 调大是一方面，
> **减少一次性的图片数量**通常更有效。

### 第十四轮：插话改成"实时监听"

之前是**点一次录 5 秒**。现在多了一个开关：**实时监听插话**（默认关）。

开着时，只要任务在跑就**一直收听**，每识别一句话就实时送进正在执行的那一轮：

- 系统识别器是**一次性**的（说完一句就停），所以做成了**自动重启的循环**：
  识别成功 → 送去 → 立刻重开；
- **可恢复错误**（没听清、静默超时）自动重试；**致命错误**（没有识别引擎、没有麦克风权限）
  立即停止并把原因说出来，并把开关自己关掉——一个"看着在听其实死了"的监听器比没有更糟；
- 只在 `agent.isRunning` 为真时监听，任务一结束立刻关麦；
- App 用一个 1.5 秒的 ticker 同步"任务是否在跑"与"麦克风是否该开"，
  所以**即使界面在后台**也成立。

**后台录音的前置条件**：Android 11+ 不允许后台应用直接收声。所以
`ProjectionService`（本来就是前台服务）的 `foregroundServiceType` 改成了
`mediaProjection|microphone`，并加了 `FOREGROUND_SERVICE_MICROPHONE` 权限。
录音期间系统会常驻显示麦克风指示器——**这是正常的，不是 bug**。

菜单里现在有「语音插话（5 秒）」（一次性）和「实时监听插话：开/关」两项，
前者保留给"临时说一句"，后者用于长任务。

> ⚠️ 同样地，**音频路径我在本机无法验证**（没有麦克风/识别引擎）。循环、重启、
> 致命错误的处理都写完整了，实际收音效果需要你在真机上确认。

### 第十五轮：不压缩图片

截图以前是 **缩到 1280px + JPEG 质量 72** 再送进视觉模型。这是**方向错的取舍**：
之所以要发像素而不是只靠 OCR，就是为了让小字（设置项名称、时间、按钮字形）能被读到，
而重采样**第一个毁掉的就是这些小字**。

现在 `toVisionJpeg()` **保持原始分辨率、不做任何缩放**，JPEG 质量 95。
`readFile` 读到的图片本来就是原始字节、不经过任何处理。

**代价**：请求体明显变大（2200×1440 的截图从 ~150KB 变成 ~1MB 上下，
再 base64 还要 ×1.33），响应也更慢、视觉 token 更多。上限仍由每轮 50 张图约束，
但**真正影响体验的是"一次发几张"**，而不是"每张压到多小"。

`/api/screenshot` 的 **WebView 预览缩略图仍然压缩**——那是给人看的小图，不是喂给模型的输入，
两者不是一回事，所以没有一起改。

### 第十六轮：AI 可以放大看细节

新增工具 **`zoom_in`**——把屏幕或图片的**某个区域放大**后再送进视觉模型：

```
zoom_in(x=200, y=900, width=600, height=200, scale=3)
zoom_in(path="/授权的图.png", x=100, y=100, width=800, height=400)
zoom_in()                       // 整幅、2 倍
```

- **`path` 留空 = 当前屏幕**；给了路径就放大那张图（走 `Storage.readBytes`，所以授权文件夹里的图也能放大）。
- 区域参数留空表示整幅；越界会自动裁到有效范围，不会崩。
- `scale` 1–4，输出长边封顶 **2048px**；倍数被上限压低时会在返回里**明说实际倍数**，
  而不是假装放大了 4 倍。

**为什么它比反复 `look()` 有用**：`look()` 改变不了分辨率，屏幕小字就是小字；
`zoom_in()` 是真的把那一块像素**变大**再交给视觉模型。提示词里明确写了——
**看不清金额、时间、验证码、设置项名称、图表刻度时先用它**。

工具总数到 **33**。

### 第十七轮：改成"一次一张图"，修 OOM

上一轮把图片上限放到 50 张、又不压缩 —— **直接把 App 撑爆了**。

账很好算：一张 2200×1440 的全分辨率截图 = **12 MB 的 ARGB 位图**，转成 base64 字符串再 ×1.33；
队列里放 50 张就是几百 MB 的瞬时占用，再加上历史图片每轮重新挂载，必然 OOM。

四处收紧：

| 位置 | 原来 | 现在 |
|---|---|---|
| `MAX_IMAGES_PER_TURN`（工具产生的） | 50 | **1** |
| `MAX_IMAGES_PER_REQUEST`（请求里的） | 50 | **1** |
| 历史图片回挂 | 所有用户消息 | **只有最后一条用户消息** |
| `zoom_in` / 图片解码 | 整幅解码 | **按文件大小做 `inSampleSize` 采样**（>12MB 降 4×，>4MB 降 2×） |

另外：
- `offerImage` 从"满了就丢弃新图"改成 **"用新图替换旧图"**——旧的那一帧本来就过时了，
  而且这样不会因为队列满了导致模型看不到刚截的屏。
- 加了 `android:largeHeap="true"`，给图像处理留余量（不是靠它兜底，是减少边缘状况）。

**"不放走图片"这条被推翻了**：图片路径仍然留在消息文本里，所以模型想要那张旧图时
**可以再 `readFile` 一次**——按需读，而不是每轮把所有图都塞进内存。

### 第十八轮：修 OOM（一次一张图 + 图片绝不并行）

"不压缩 + 50 张"直接把 App 撑爆：一张 2200×1440 的全分辨率截图 = **12MB 的 ARGB 位图**，
base64 再 ×1.33，队列里放 50 张就是几百 MB 的瞬时占用。三处一起修：

| 位置 | 原来 | 现在 |
|---|---|---|
| `MAX_IMAGES_PER_TURN`（工具产生的） | 50 | **1** |
| `MAX_IMAGES_PER_REQUEST`（请求里的） | 50 | **1** |
| 历史图片回挂 | 所有用户消息 | **只有最后一条** |
| `readFile` 是否并行 | **在 `PARALLEL_SAFE` 里** | **移出，严格串行** |
| 图片处理 | 无互斥 | **`Mutex` 全局锁**（look / zoom_in / readFile 共用） |
| 图片解码 | 整幅解码 | **按文件大小 `inSampleSize` 采样**（>12MB 降 4×，>4MB 降 2×） |

**为什么 `readFile` 必须串行**：模型一轮里读 3 张图，就是 3 个全分辨率位图同时在内存里。
这是 OOM 的真正来源，不是"图片本身大"。`look()` / `zoom_in()` 本来就不并行（它们改设备状态），
现在又多了一把 `Mutex` 兜底——将来有人改调度器，也不会把这个保证弄丢。

顺带：`android:largeHeap="true"`。

### 第十九轮：模型可勾选 + API 端联网

**模型管理可勾选。** 服务商常返回几十个模型，全塞进 `<select>` 里根本没法选。
现在「模型管理 → 模型」每一行都有勾选框，**勾上的才出现在顶部下拉框**。
一个都不勾 = 显示全部（旧行为）；当前模型永远保留，否则顶部会显示"未检测到"。
勾选存在服务端（`aim_enabled_models`），`/api/models` 按勾选过滤。

**联网方式可选「本机」或「API 端」**（设置 → 模型管理 → API Key 页底部）：

- **本机**（默认）：自己搜 Bing RSS、自己下载网页正文，就是原来的行为。
- **API 端**：搜索和抓取都交给搜索服务完成，**手机不访问目标网站**。
  支持两种：
  - **Tavily**：`/search` + `/extract`（默认地址 `https://api.tavily.com`）
  - **Serper**：`/search` + `scrape.serper.dev`（默认地址 `https://google.serper.dev`）
  - 地址可改（自建代理 / 镜像），Key 只存在本机。

选「API 端」但没填 Key 时**不会偷偷退回本机**，而是明确报错——否则用户以为在用 API，
实际手机还在直连网站，这种"静默降级"比报错糟糕得多。

> ⚠️ 这一轮的 Tavily/Serper 理解是错的，已被第二十一轮取代（改成服务商自己的
> `/v1/tools/*` 与 `enable_search`）。

### 第二十轮：取消两个语音功能

删掉的两个（都是 Android 专属、在 ⋯ 菜单里）：

| 功能 | 删除的东西 |
|---|---|
| **语音插话（5 秒）** | `⋯ → 语音插话` 菜单项、`ChinAI3.listenAndInterject()` JS 桥、`VoiceInput` 录音、`AgentRuntime.interject()` 插话队列 |
| **实时监听插话** | `⋯ → 实时监听插话` 开关、`App.voiceRealtime`、`watchVoiceLoop()` 轮询、`VoiceInput.startLoop/stopLoop` |

连带清掉的**死代码**（这两个功能是它们唯一的调用方）：

- `device/VoiceInput.kt` **整个文件**（SpeechRecognizer 封装，约 220 行）
- `App.voice` 字段与 `MainActivity.voice` 字段
- `AgentRuntime` 里 `interjections` 队列，以及主循环中"把插话塞进对话"的那段
- `AndroidManifest`：`RECORD_AUDIO`、`FOREGROUND_SERVICE_MICROPHONE` 两个权限，
  以及 `ProjectionService` 的 `foregroundServiceType` 里的 `microphone`

**说明**：桌面版那个 🎤 按钮（`/api/asr/start|stop`）在 Android 上本来就是空实现
（直接返回 `ok:false`），所以它不算"第三个语音功能"，也没有改动——它现在依然点了无效。

### 第二十一轮：联网改成"服务商端搜索"（按官方文档）

上一轮我把"API 端"理解成了 Tavily/Serper 这类**第三方搜索服务**，那是我自己发明的接通方式，
方向不对。你要的是**厂商自己的服务器完成搜索**。查了官方文档后重做：

| 厂商 | 文档 | 做法 |
|---|---|---|
| **DeepSeek** | `POST /v1/tools/search`、`POST /v1/tools/fetch` | 搜索和抓取**都由 DeepSeek 服务器完成**，返回结构化结果 + Markdown 正文 |
| **通义千问 / DashScope** | `enable_search: true`（Chat Completions 顶层参数） | 搜索**在模型请求里完成**，模型自己联网，不需要搜索工具 |
| **自定义** | — | 任何实现上面两个 `/v1/tools/*` 端点的代理 |

**DeepSeek 实现细节**：

```
POST https://api.deepseek.com/v1/tools/search
Authorization: Bearer <key>
{"query": "...", "count": 8, "need_content": true}
→ {"results":[{title,url,snippet,summary,content,rerank_score,...}]}
```

- `need_content: true` 让它一次就带回正文，省掉一次 `fetch_url` 往返。
- 优先用 `summary`（600–800 字，文档明说是"给模型阅读"的），没有才退到 `snippet`（100–200 字，"适用于前端展现"）。
- `fetch_url` 改走 `/v1/tools/fetch`，返回的就是 Markdown 正文，手机不再下载和解析网页。

**千问实现细节**：

- `enable_search` 与 `search_options.search_strategy`（`turbo`/`max`/`agent`）通过
  LangChain4j 的 `customParameters` 注入，它带 `@JsonAnyGetter`，所以会**平铺进请求体顶层**，
  正好是官方要的形状。
- 此时**移除 `web_search` 工具**——不然模型会去调它，而那条路径是本机 Bing 抓取，
  等于"设了服务端搜索却还在本机搜"。
- 系统提示词里补一段"服务商端联网"，否则模型看不到搜索工具，会一直说"我搜不了"。

**一个如实的限制**：千问的 **抓取仍在本机**。Chat Completions 协议只有搜索，
抓取要 Responses API 的 `web_extractor`，而整套工具栈（LangChain4j + 工具循环）走的是 Chat Completions。
UI 上写明了这一点，没有假装两边都在服务端。

**Key 的处理**：搜索 Key 留空时**自动用模型的 API Key**——DeepSeek/千问 本来就是同一个凭证，
让人再粘一遍只会制造"明明能聊天却 401"。

Tavily / Serper 两个选项已删除。

### 第二十二轮：重试机制不再靠"猜文字"

**问题**：自动重试是这么判断"这轮是不是失败了"的 ——

```js
function looksLikeError(raw) { return /出错/.test(raw) || ... }
```

也就是**在助手的回答里搜"出错"两个字**。于是模型正常回答
"如果题目出错了，那么我教你" —— 被当成崩溃，App 自动发了一条「继续」，
把一轮**已经成功**的对话又跑了一遍。模型的措辞不能当作运行时的证据。

**改法：让服务器报事实，而不是让前端猜。**

- 服务端 `chat()` 的异常路径本来就是唯一真正的失败点，现在把它发布成状态：
  ```
  GET /api/turn/state → {seq, failed, error, running}
  ```
  `seq` 每轮递增；状态在**流结束后**才写，避免读到"半个结果"。
- 前端只认这个事实，`/出错/` 的正则整段删除。
- 顺带修正两个相关的误判：
  - **页面打开前**就失败的那一轮不会被重试（`sawBusy`：只有亲眼看到它跑过，才替用户重发）。
  - 致命错误（配置缺失、401/403、权限）不重试，直接把 `error` 显示出来。

服务端失败文案同时从 `**出错**` 改成 `**执行失败**`，避免和模型措辞混淆。

新增 3 个 DOM 回归测试：真失败会重试、回答里出现"出错"不重试、重开 App 不重试旧失败。

### 第二十三轮：修收藏——一条收藏点亮所有对话框

**现象**：只收藏了一条消息，所有助手消息的星标全部变黄。

**根因**（不是 UI 状态没清，是 key 碰撞）：

```js
// app.js
function msgEl(role, content) {
  el.dataset.fkey = favKey(role, content);   // 只在创建时算一次
}
function updateMsg(el, raw) { el.dataset.raw = raw; }   // ← 不更新 fkey
```

助手消息是**先建空元素、再流式填内容**的：`addMsg("assistant","")` 建元素时
`content` 是空串，所以**每一条助手消息的 fkey 都是 `favKey("assistant","")`，完全相同**。
收藏其中一条 → `favSet` 里那个 key 命中所有助手消息 → 所有星标一起点亮。

**修法**：在 Android 展示层每次 `scan()` 时把 fkey 重新对齐到当前正文
（`syncFavKey`），并顺手按 `favSet` 刷新星标状态。只写属性不写 childList，
不会自激 MutationObserver。

> 同样的 bug 在桌面版 `app.js` 里也有（`updateMsg` / `setSegs` 都不更新
> `dataset.fkey`）。这里放在 `web-android/android-ui.js` 修，是为了让 `web-src`
> 保持"上游原样、可随时同步"；上游要修的话，应该在 `updateMsg`/`setSegs` 里
> 重算 `dataset.fkey`。

新增 DOM 回归测试：两条正文不同的助手消息 fkey 必须不同，且只有被收藏的那条点亮。

### 第二十四轮：图+文字丢文字 / 代码复制 / 手机手感

#### 1. 图片和文字一起发，文字丢了（真 bug）

```kotlin
UserMessage.from(fullText, *parts.toTypedArray())
```

看起来是"文本 + 图片"，其实不是。LangChain4j 的签名是：

```java
UserMessage(String name, Content... contents)   // 第一个参数是消息 NAME
```

所以 `fullText` 被塞进了 **name**，**没有进 contents**。结果：只要附了图片，
模型收到的 contents 里只有图片，**问题本身完全消失**。没有图片时走
`UserMessage.from(text)` 那个重载，所以只有"图片+文字"的场景会中招。

修法：显式构造内容列表，文本作为第一个 `TextContent`：

```kotlin
val contents = ArrayList<Content>()
if (text.isNotBlank()) contents.add(TextContent.from(text))
contents.addAll(parts)
return UserMessage.from(contents as List<Content>)
```

新增 `UserMessagesTest`（4 个用例）：文字必须存在、必须在图片之前、纯文字不变、
只有图片时不塞空文本块。

#### 2. 代码块不能单独复制 / 长按选不中文字

- 每个 `<pre>` 右上角加了**独立复制按钮**，只复制代码本身，不把解释文字带进去，
  也不会把「复制」两个字复制进去。
- 长按选不中的根因：`app.js` 在 document 冒泡阶段对 `contextmenu` **一律
  preventDefault**（桌面版为了屏蔽右键菜单）。在 WebView 里长按正是选中文字的入口，
  被拦掉就等于"长按没反应"。现在在**捕获阶段**截住消息正文上的 contextmenu，
  让它到不了那个监听器；正文也显式 `user-select: text`。
- `WebView.isLongClickable = true` 明确写出来。

#### 3. 偏电脑的操作逻辑

| 桌面逻辑 | 手机上发生了什么 | 改成 |
|---|---|---|
| `.msg:hover .act-row` 才显示操作按钮 | **没有 hover，复制/收藏/重试永远不出现** | 常驻显示（0.82 透明度） |
| 操作按钮 ~20px 图标 | 手指点不中 | 最小 36×34，图标 17px |
| `.chip` 约 28px 高 | 偏小 | 最小 34px；菜单项 42px |
| 右键/长按菜单被屏蔽 | 长按无法选字 | 见上 |

**没有改的**：输入框 Enter 直接发送。这是聊天软件常见做法，但如果你更希望
"手机上 Enter 换行、只用发送按钮发"，说一声。

### 第二十五轮：Enter 换行 / 点空白不关闭 / 侧栏滑动

#### 1. Enter 换行，只有发送按钮发送

`app.js` 的输入框监听是桌面习惯：Enter 直接发送。手机软键盘上按 Enter 多半只是想换行，
结果半句话就发出去了。在 **document 捕获阶段**截住 Enter（只针对 `#input`），
让事件到不了 app.js 的发送处理器，同时**不 preventDefault**，浏览器照常换行。

- `Ctrl/⌘ + Enter` 仍然发送，留一个快捷方式
- `e.isComposing` 时放行：输入法选词时的 Enter 是"确认候选"，不是换行也不是发送

#### 2. 点空白不关闭

- **原生「ChinAI3 设置」面板**（里面有 `5 · 模型 API`）：`AlertDialog` 默认
  `setCanceledOnTouchOutside(true)`，填到一半点到暗色区域就没了。现在关掉了，只能用「关闭」。
- **Web 弹层**：捕获阶段拦掉点在 `.modal-back` / `.modal-mask`（背景）本身的点击，
  弹层只能用自己的 × / 完成 / 取消 关闭。

#### 3. 侧栏滑动打开

- **左边缘右滑打开**、**在侧栏上左滑关闭**，状态仍然存进 `config.sidebar_open`（`persistConfig`）。
- 起点不是 0px，而是**屏宽的 18%（最多 64px）**：Android 手势导航把最左侧约 20dp 留给
  「返回」，贴边滑动会被系统抢走。
- 只有横向位移明显大于纵向才判定，避免和上下滚动打架。

### 第二十六轮：消息气泡样式回退 / 侧栏滑动范围调大

- **消息气泡回退**：上一轮把 `.act-row` 改成常驻显示、按钮放大，这轮**全部撤掉**，
  气泡样式恢复上游原样（操作按钮仍是 hover / 选中时才出现）。代码块复制按钮、
  长按选字、收藏 fkey 这些**功能**修复保留。
- **侧栏滑动范围调大**：起手区域从「屏宽 18%（最多 64px）」改成**左半屏**
  （`innerWidth * 0.5`）。手指不用去找边缘。唯一例外：起点落在 `<pre>` 里不接管，
  因为代码块自己需要横向滚动。

### 第二十七轮：切不切回 ChinAI3，改成 AI 必须明确决定

**问题**：以前"任务结束后要不要切回 ChinAI3"是**猜**出来的 —— `KeepFocus` 看最后几个
工具调用是不是媒体类应用、回答里有没有"正在播放"，猜中就留在原地。可是
**"AI 有问题要问"、"被权限/界面卡住"这两种情况，猜不出来**：它最后可能只是打开了设置页，
系统就以为用户还想待在设置里，于是把他晾在那儿。

**改法：把决定权交给 AI，并且强制它表态。**

新增工具 `decideFocus(return_to_chinai, reason)`：

| 情况 | AI 必须给的值 |
|---|---|
| 任务完成 | `true` |
| 要问用户问题 / 等确认 / 等回答 | **`true`** |
| 被权限、界面、信息卡住 | **`true`** |
| 用户明确要留在当前应用看/听（视频、音乐、直播） | `false` |

运行时**强制执行**：

- 每轮开始清空上一次的决定。
- 模型**没调用 decideFocus 就收尾** → 系统插入一条 `【系统】` 消息要求它现在调用，
  并把刚说过的话补进对话（最多追问 2 次，不值得为了一个决定卡死整轮）。
- 仍然不给 → 回退到原来的 `KeepFocus` 启发式（除了明显在放媒体，都会切回）。

优先级是**模型说了算**：它说切回，即使刚才在放视频也切回；它说留下，就留下。
只有它没表态时才轮到启发式。这一条有单元测试覆盖。

工具总数 33 → **34**。

### 第二十八轮：AI 说"要切回"却什么都没发生

**现象**：`decideFocus` 确实被调用了，返回 `true`，但 App 没有回到前台。

**两个原因，分开修。**

#### A. 后台启动 Activity 被系统"静默"拦掉

```kotlin
fun bringToFront(): Boolean = try {
    ctx.startActivity(...)   // Android 10+ 后台启动：不抛异常，也不执行
    true
} catch (t: Throwable) { false }
```

`startActivity` 在后台被拦截时**不会抛异常**，所以那个 `try/catch` 什么也证明不了，
`true` 是假的。启用了无障碍服务时本应豁免（这也是之前"有时能切回"的原因），
但不少国产 ROM 照样拦。

改法：
1. 先直接 `startActivity`；
2. **900ms 后回看 `uiVisible`**——UI 还是没起来，说明被拦了；
3. 兜底发一条**全屏意图通知**（`setFullScreenIntent`，新增 `USE_FULL_SCREEN_INTENT`
   权限），系统有权替我们拉起；即使 Android 14+ 只给了横幅，用户也能一键点回。

#### B. "有疑问"时它自己选了"留下"

提示词要求"有疑问就 `true`"，但模型有可能判成 `false`。光靠提示词不够，
所以加了一条**硬规则**：

```kotlin
if (awaitingUser) return true    // 它在等你回答，问题必须被看见
```

`awaitingUser` 从回答**末尾 240 字**里判断：出现「？」/「?」或「需要你 / 请你 /
要不要 / 是否 / 你希望 / 确认一下 / 要我」。只看末尾，避免正文里随口一个问号就误判。

#### 另外：加了一行可诊断的日志

```
I/ApiServer: focus: ok=true stopped=false autoReturn=true want=true uiVisible=false decided=true reason=... awaitingUser=false media=false
```

以后"没切回"到底是**没决定**、**决定错了**、还是**决定对了但系统拦了**，一行就能分清。

### 第二十九轮：撤销 A，把"判断"换成"执行"

**A 已撤销**：`bringToFront()` 回到最直接的 `startActivity`，
`USE_FULL_SCREEN_INTENT`、全屏意图通知、900ms 回看这套兜底全部删除。

**真正的问题**：`decideFocus(return_to_chinai=…)` 是一个**分析**工具——它只记录
"我认为该不该切回"。AI 调用了它，但它不产生任何动作，切回与否仍然由 App 在回合结束时
替它做。这就是"调用了工具却什么都没发生"。

改成**两个动作工具**，调用即执行：

| 工具 | 行为 |
|---|---|
| `returnToChinai(reason)` | **真的把 ChinAI3 切到前台**（当场 `startActivity`），并记录决定 |
| `stayInCurrentApp(reason)` | 明确留在当前应用（只有视频/音乐/直播） |

- 收尾前必须调用其中一个，否则系统追问一次（同上一轮）。
- 提示词改成"收尾动作"，不再写"判断要不要"；并明确列出必须用 `returnToChinai`
  的三种情况：任务完成 / 要问用户 / 被卡住。
- 回合结束的 `shouldReturnToApp()` 保留为兜底（工具被系统拦住时再试一次）。

工具总数 34 → **35**。

### 第三十轮：撤销 B（"有疑问"自动强制切回）

B 的内容是：从回答末尾 240 字里找「？」「需要你」「是否」等字样，一旦命中就**无视
AI 自己的决定**强制切回。已全部删除：

- `looksLikeAwaitingUser()` —— 删除
- `resolveReturnFocus(decision, leftSomethingRunning, awaitingUser)` —— 回到两参数
- `shouldReturnToApp()` / `focusDebug()` 里的 `awaitingUser` —— 去掉
- 对应的 3 个单元测试 —— 删除（181 → 178）

现在的规则很干净：**AI 说了算**（`returnToChinai` / `stayInCurrentApp`），
它没表态时才回退到旧的媒体启发式。系统不再替它"猜你是不是在问问题"。

保留的只有那行诊断日志（不属于 A 也不属于 B）：
`focus: ok=… want=… decided=… reason=… media=…`

### 第三十一轮：AI 自己申请录屏权限（无障碍开着时）

以前录屏没开时，`look()` 只会说"请让用户在「权限/设置」里授予屏幕录制"——
而无障碍是开着的，**AI 明明自己就能点**。把能做得到的操作甩给用户，是这一轮要修的。

新增工具 **`requestScreenCapture()`**：

1. 把 ChinAI3 切到前台（带 `ACTION_REQUEST_PROJECTION`），MainActivity 收到后
   **弹出系统的 MediaProjection 授权框**（这个弹窗只能由前台 Activity 拉起）。
2. 返回里直接告诉 AI 下一步：`read_screen()` 找到「立即开始」/「允许」/「共享屏幕」→
   `tapText` 点它；Android 14+ 先选「整个屏幕」再点「共享」。
3. 点完等 1–2 秒再用 `look()` 验证画面。

配套改动：

- `captureFailureMessage()`（`look()` / `zoom_in()` 失败时的提示）：
  **无障碍开 → 直接命令 AI 调 `requestScreenCapture()` 自己解决**；
  无障碍也没开 → 才让用户手动授权。
- 系统提示词的"先解决权限"段落按同样规则改写。
- 处理完 Intent 后把 action 置空，避免旋转屏幕重建 Activity 时重复弹授权框。

无障碍配置本来就没有限制 `packageNames`，所以系统弹窗在 `read_screen()` 里是可见的。

工具总数 35 → **36**。

### 第三十二轮：AI 电话（接听 / 挂断 / 说话）

新增 `device/CallController.kt` 与 4 个工具：

| 工具 | 作用 |
|---|---|
| `callState()` | 空闲 / 响铃 / 通话中，加自动接听、权限、扬声器状态 |
| `answerCall()` | 接听当前响铃来电 |
| `hangUpCall()` | 挂断 |
| `speakToCaller(text)` | 对电话那头说话 |

**接听 / 挂断**：优先 `TelecomManager.acceptRingingCall()` / `endCall()`
（需要 `ANSWER_PHONE_CALLS`）；没有权限时**改用无障碍点系统界面上的「接听」/「挂断」按钮**——
和无障碍点别的界面一样。

**自动接听**（默认关）：原生面板 `3.6 · AI 电话` 里打开后，响铃约 2.6 秒自动接听并说开场白
（开场白可编辑）。不默认开是因为自动接骚扰电话比漏接更烦。

**说话是真的有限制的，如实写在这里**：

- 声音从**扬声器**放出来，对方通过**麦克风**听到。Android 不允许普通应用把音频灌进
  蜂窝通话的上行链路——那条路在基带里，没有系统签名/root 做不到。
- 因此 **AI 听不到对方**：同样因为拿不到通话音频流，无法做转写。
  所以这是一个"能说不能听"的助手；要让 AI 参与对话，需要用户把对方的话转述给它。
- 提示词里明确写了这两条边界，避免模型吹嘘"我在和对方聊天"。

**权限**：新增 `READ_PHONE_STATE`、`ANSWER_PHONE_CALLS`（运行时授予，面板里有按钮）。
没有 `READ_PHONE_STATE` 时监听不到响铃——`callState()` 会把这一点直接说出来。

工具总数 36 → **40**。

### 第三十三轮：暂停 AI 电话 / 修锁屏下的定时任务

#### 1. AI 电话暂时停用（按要求注释，不是删除）

- `DeviceTools` 里 4 个电话工具 → 逐行 `// ` 注释（生效工具 40 → **36**）
- `App` 里 `CallController` 的创建与 `start()` → 注释
- 原生面板 `3.6 · AI 电话` 整段 → 注释
- 系统提示词里的「电话」段落 → 注释
- Manifest 里 `READ_PHONE_STATE` / `ANSWER_PHONE_CALLS` → XML 注释

`CallController.kt` 文件保留，恢复时把上述 `// ` 删掉即可。

#### 2. 锁屏下定时任务"执行了但什么都没做"

**根因**：闹钟是 `RTC_WAKEUP` + `setExactAndAllowWhileIdle`，能按时送达；
但 `ScheduleRunService` 起来时**屏幕是黑的**——无障碍点击落在黑屏上，`look()` 抓到的是
锁屏画面，任务于是"成功结束"，实际什么都没做。

**改法**（`ScheduleRunService`）：

1. 执行前拿两个唤醒锁：
   - `PARTIAL_WAKE_LOCK` —— 保证 CPU 不在任务中途睡眠；
   - `SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` —— **点亮屏幕**，否则点击无处可落。
   两个锁都带 15 分钟超时，`finally` 和 `onDestroy` 里都会释放。
2. 用 `KeyguardManager` 判断锁屏类型，把结论**写进 prompt**（模型不读日志，只读消息）：
   - 未锁屏 → 不加东西；
   - **滑动锁屏** → 告诉它"先 swipe 从底部上滑解锁，再继续"——这个它自己能做；
   - **有密码的锁屏** → 明确告诉它"无障碍绕不过去，只做不需要界面的部分，跳过界面步骤并说明，
     最后 `returnToChinai`"。**不假装完成**。
3. 结论也会写进日程的执行结果，用户回来能看见。

新增 `WAKE_LOCK` 权限。

> 能力边界：**有密码的锁屏无法被任何非系统应用绕过**（PIN/图案/指纹只能在系统里验）。
> 所以那条分支不是"以后能修好"，而是必须如实告知。滑动锁屏则可以由 AI 自己上滑解锁。

### 第三十四轮：让用户把锁屏密码交给 App（AI 拿不到）

有密码的锁屏，无障碍绕不过去——但**可以像人一样把密码敲进去**。前提是用户愿意把密码交给
这台手机上的 App。

#### 存：Android Keystore 加密

`device/SecureStore.kt`

- AES-256-GCM（老设备回退 128）密钥生成并保存在 **Android Keystore**，
  密钥材料**不可导出**，只能"用"；
- SharedPreferences 里只有 `IV + 密文` 的 Base64；
- 解密失败（换机、清了凭据、密钥被重置）会自动丢弃旧密文，而不是永远报错。

#### 用：AI 自己敲，但拿不到密码

`device/ScreenUnlocker.kt` + 工具 `unlockScreen()`

1. `KeyguardManager` 判断：没锁 → 直接返回；没有密码 → 告诉 AI"滑动解锁即可"；
2. 有密码且存过 → 读密码，**通过无障碍输入**：
   - 密码型锁屏：找到可编辑节点，`ACTION_SET_TEXT` 一次写入；
   - PIN 型锁屏：按位找到"1"…"9"/"0"按钮，逐个点击（模拟手指）；
   - 然后尝试按「确认/完成/Enter」（各厂商文案不同，逐个找）。
3. 等最多 2.5 秒确认 `isKeyguardLocked` 变 false，成功/失败都如实返回。

**密码不经过模型**：工具**不接受参数**，返回结果也**不回显密码**。所以它不会出现在
发给服务商的请求里，也不会留在聊天记录里。提示词里明确写着"不要向用户索要锁屏密码"。

#### 定时任务也用它

`ScheduleRunService`：唤醒屏幕后若判定为"有密码的锁屏"，会**自动尝试解锁**，
成功就不再把 `LOCKED_SECURE` 提示塞进 prompt；失败才让 AI 只做不需要界面的部分。

#### 设置入口

原生面板新增 `3.7 · 锁屏解锁（可选）`：密码输入框 + 保存/清除，并显示当前是否已保存。

#### 说清楚的三条边界

- **不支持图案锁**（没有可点的字符，也不该拿用户的设备去猜图形）；
- 这是"静态加密"，不是"不可破解"：**已 root 的设备**仍然能调用那个密钥；
- 密码在输入时经过无障碍 API——它不会被写进日志，但无障碍服务本身是可信边界的假设。

工具总数 36 → **37**。

### 第三十五轮：AI 电话恢复，并支持微信通话（说 + 尽力听）

上一轮按要求注释掉的电话能力全部恢复（工具、面板、提示词、权限），并扩到
**应用内通话（微信语音/视频、QQ 等）**。

#### 怎么区分"系统电话"和"微信通话"

不可能靠包名——微信在后台也能通话。判据是两条事实：

```kotlin
val voipActive = telephonyState == IDLE && audioManager.mode == MODE_IN_COMMUNICATION
```

蜂窝通话时 `TelephonyManager` 一定是 OFFHOOK；微信通话不经过基带，电话状态保持 IDLE，
而它会把音频模式切到 `MODE_IN_COMMUNICATION`。两者互斥，很稳。

#### 说：两边都行

`speakToCaller(text)` → 打开扬声器 + TTS。微信通话同样是扬声器出声、对方从麦克风听到。

#### 接听 / 挂断：两条路

| 场景 | 做法 |
|---|---|
| 系统电话 | `TelecomManager.acceptRingingCall()` / `endCall()`（`ANSWER_PHONE_CALLS`） |
| 微信等应用内通话 | 无障碍点它自己的「接听 / 挂断 / 接受」按钮（`findNodeByText` + tap） |

微信响铃时 `audio.mode` 还是 RINGTONE，所以接听不靠 mode 判断，而是**看屏幕上有没有
「接听」按钮**——找不到就如实报错，让它 `read_screen()` 看看是什么界面。

#### 听：只能尽力，且把边界写在返回里

Android 没有任何办法拿到通话音频：蜂窝音频在基带里，`AudioPlaybackCapture` **明确排除**
Voice-Communication 用途。唯一的路是**声学**的——录扬声器外放的声音再做识别。

`listenToCaller(seconds)` = `SpeechRecognizer` 录音转写：

- **微信等 VoIP：可能成功**（麦克风是普通应用采集；无障碍服务在并发采集上有豁免）；
- **蜂窝通话进行中：通常失败**——系统把麦克风交给电话进程，返回 `ERROR_AUDIO`。
  这时返回里会直接写"这是蜂窝电话，听不到是正常的，不是配置问题"。
- 听之前先 `speaker.stop()`，否则 AI 会把自己刚说的话转写回来。
- 识别错误码逐条翻译成人话（麦克风被占 / 没听到声音 / 听清了但没匹配 / 没网络）。

提示词里写死：**听不到就如实说"我听不到对方"，绝不要编造对方说了什么。**

工具总数 37 → **42**（+callState/answerCall/hangUpCall/speakToCaller/listenToCaller）。

### 第三十六轮：查了官方文档，之前的判断错了一半

查证来源（developer.android.com）：

1. **`Sharing audio input` → "Voice call + ordinary app"**
   > The call always receives audio.
   > **The app can capture audio if it is an accessibility service.**
   > The app can capture the voice call if it is a privileged (pre-installed) app with
   > permission `CAPTURE_AUDIO_OUTPUT`.

   也就是说：**无障碍服务在通话进行中是有麦克风采集豁免的**。我上一轮说"蜂窝通话基本拿不到
   麦克风"，是错的——错在**实现方式**，不是平台能力。

2. **`Capture video and audio playback`**
   > The player producing the audio must set its usage to `USAGE_MEDIA`, `USAGE_GAME`,
   > or `USAGE_UNKNOWN`.

   所以 `AudioPlaybackCapture` 确实拿不到通话音频（这部分我没说错）。

3. **`RecognizerIntent.EXTRA_AUDIO_SOURCE`（Android 13+）**
   > Optional `ParcelFileDescriptor` pointing to an already opened audio source for the
   > recognizer to use.

   配套 `EXTRA_AUDIO_SOURCE_SAMPLING_RATE / CHANNEL_COUNT / ENCODING`。

#### 关键洞察：豁免不会传给识别器

`SpeechRecognizer` 是在**它自己的进程**里开麦的，而它不是无障碍服务——所以通话中它拿到的是静音。
**我们的豁免传不过去。** 这就是上一版 `listenToCaller` 在通话里失败的真正原因。

#### 正确做法（已实现）

Android 13+：

1. **本进程**用 `AudioRecord(MIC, 16kHz, MONO, PCM16)` 采集（我们是无障碍服务，被豁免）；
2. 把 PCM 写进 `ParcelFileDescriptor.createPipe()` 的写端；
3. 读端通过 `EXTRA_AUDIO_SOURCE` 交给识别器，让它**转录我们给的流**，而不是自己去开麦。

`AudioSource` 用 `MIC` 而不是 `VOICE_COMMUNICATION`：对方的声音是从扬声器出来的，
而 `VOICE_COMMUNICATION` 的回声消除会把这份信号正好消掉。

Android 12 及以下没有 `EXTRA_AUDIO_SOURCE`，退回"识别器自己开麦"——也就是通话中会失败的那种。

#### 修正后的说法

- 蜂窝电话和微信通话**都可能**听到，前提是 Android 13+ 且识别器支持外部音频流；
- 失败时仍然是真的失败，返回里会写清是哪一环（麦克风被占 / 无音频流 / 没听清）；
- 干净的上下行音频（不经扬声器）需要 `CAPTURE_AUDIO_OUTPUT`，那条路确实对第三方关闭。

### 第三十七轮：可以不用扬声器，但要接受它换来的代价

新增开关：`通话时用扬声器`（面板 3.6，默认开）。

| 开关 | 声音去哪 | 对方能听到吗 | AI 能听到对方吗 |
|---|---|---|---|
| **开**（默认） | 扬声器 | **能**（靠麦克风拾取） | 能（同上，声学路径） |
| **关** | 听筒/耳机（`USAGE_VOICE_COMMUNICATION`） | **不能** | **也不能** |

**为什么关掉之后对方就听不到了**：手机的通话上行链路在基带里，普通应用没有接口能把音频
"灌"进去。TTS 想进入麦克风，只有"扬声器外放 → 麦克风拾取"这一条声学路径。听筒的音量
和物理指向本来就是设计成**不让麦克风拾取**的，所以关掉扬声器 = 只播给用户自己。

**同理，AI 也听不到对方了**：对方的声音此时只在听筒里，麦克风收不到。

所以这个开关的语义是：

- **开** = AI 替你说话（对方参与对话）
- **关** = AI 只对你说话（当你的场外提示，对方完全不知道）

`speakToCaller` 的返回会明确写「（对方能听到）」或「（只有你能听到，对方听不到）」，
让模型不会误以为自己已经和对方说过话了。

实现细节：`Speaker.speak(text, voiceCall)` 每次说话前显式设置音频属性
（`USAGE_VOICE_COMMUNICATION` / `USAGE_MEDIA`），**不残留**——否则一次通话之后，
普通的「朗读」也会跑到听筒里。

### 第三十八轮：电话回到"只接打，内容用户负责"

按要求收窄：**AI 只负责接通与挂断，不参与通话内容。**

删除（不是注释，是彻底移除）：

| 移除项 | 说明 |
|---|---|
| 工具 `speakToCaller` | 需要扬声器外放才能让对方听到，且用户已决定不用 |
| 工具 `listenToCaller` | 声学回采 + 识别器喂流的整套逻辑 |
| `device/CallTranscriber.kt` | AudioRecord → pipe → `EXTRA_AUDIO_SOURCE` |
| `CallController` 里的 `useSpeaker` / `greeting` / `setSpeaker` | 扬声器与开场白设置 |
| `Speaker.speak(voiceCall)` 参数 | 音频属性切换（恢复成普通朗读） |
| `RECORD_AUDIO` 权限 | 已经没有任何录音用途；3.5 面板也一并清理 |

保留：

- `callState()` —— 空闲 / 响铃 / 通话中，并标明是**系统电话**还是**应用内通话（微信等）**
- `answerCall()` —— 有权限走 `TelecomManager`，微信这类应用内通话走无障碍点它自己的按钮
- `hangUpCall()`
- **自动接听**（可选）：响铃约 2.6 秒接听，但**不说话**

提示词同步改成："你不参与通话内容：不会说话、也听不到对方。用户让你和对方聊时，
如实说明你只能接通/挂断，内容由用户自己负责——不要编造对话内容。"

工具总数 42 → **40**。

### 第三十九轮：快捷设置磁贴 + 悬浮小窗 / 隐藏"切回"动作

#### 1. 下拉快捷设置里的 ChinAI3 磁贴

- `device/ChinaiTileService.kt` —— `TileService`，加进下拉快捷设置后点一下开关悬浮窗。
  - 没给悬浮窗权限时**不静默失败**：直接把用户送到主界面（那里有授予按钮）。
  - 磁贴状态跟着 `OverlayService.isShowing` 变（亮/灭）。
- `device/OverlayService.kt` —— 前台服务 + `WindowManager` 悬浮窗，内容是一个 WebView，
  指向新路由 **`/mini`**（`app/web-android/mini.html`）。
  - 小窗：状态灯、当前步骤、最近 4 步、输入框 + 发送
  - 右上角 ⤢ 放大 → 打开完整 ChinAI3；× 收起
  - 和主界面**共用同一个后端**，所以小窗发的消息，放大后能接着看
- 后端新增：`/api/turn/state` 里补上 `step`（当前步骤）和 `recent`（最近 8 步）；
  步骤在 `onStep` 时记录，回合结束清空。
- 权限：`SYSTEM_ALERT_WINDOW` + `FOREGROUND_SERVICE_SPECIAL_USE`
  （`specialUse` 类型 + subtype 属性，Android 14 要求）。
- 原生面板新增 `3.8 · 悬浮小窗`：授予权限 / 现在就打开。

> 悬浮窗的键盘弹出用 `SOFT_INPUT_ADJUST_RESIZE`，输入框不会被输入法挡住。

#### 2. 切回 ChinAI3 变成"隐形动作"

`returnToChinai` / `stayInCurrentApp` 是**元动作**，不该出现在对话里：

| 位置 | 之前 | 现在 |
|---|---|---|
| 流式时间线 | 每次收尾多一行工具调用 | **不 emit**（结果仍然回给模型） |
| 折叠计数 | 算作一步操作 | **不参与** |
| 状态通知 | 显示"切回 ChinAI3" | **不显示** |
| 工具返回值 | "已切回 ChinAI3（前台）" | 中性 `ok`（模型无事可转述） |
| 提示词 | — | 明确禁止说"已切回/已回到/调用了 returnToChinai" |

**执行不受影响**：`ToolExecutionResultMessage` 照常进消息列表，`shouldReturnToApp()`
照常读决定。只是用户看不见这一步。

### 第四十轮：点磁贴却打开了整个 App

**原因**：`Settings.canDrawOverlays()` 还是 false —— 也就是还没授予「显示在其他应用上层」。
我当时写的是"没权限就打开主界面，那里有按钮"。用户体验上这就是**磁贴坏了**：
点一下弹出一个完整 App，没有任何解释。

**改法**：

| 情况 | 之前 | 现在 |
|---|---|---|
| 没悬浮窗权限 | 打开完整 ChinAI3（无提示） | **Toast 说明原因** + 直接跳到系统的「显示在其他应用上层」开关页 |
| 前台服务被 ROM 拒绝 | 静默 | Toast「无法启动悬浮窗（系统限制了前台服务）」 |
| `addView` 被拒 | 静默 stopSelf | Toast「悬浮窗被系统拒绝：请检查…」 |

授权后**再点一次磁贴**就会弹小窗，不需要重启 App。

### 第四十一轮：悬浮窗补三件事（停止 / 拖动 / 历史同步）

#### 1.1 结束按钮

小窗输入框旁边加了「停止」，只在运行中显示，调 `POST /api/stop`——和主界面的停止按钮同一条路径。

#### 1.1 能拖动

标题栏可以拖着走：

- JS 用 **`touch.screenX/screenY`**（屏幕绝对坐标）算位移，而不是 `clientX`——
  窗口自己会跟着手指移动，用相对坐标第二帧就归零了，拖不动。
- 通过 JS 桥 `AndroidOverlay.moveBy(dx, dy)` 调 `wm.updateViewLayout`。
- 窗口重力从 `TOP|END` 改成 `TOP|START`：`END` 下 x 是从右边量的，往右拖反而要**减** x。
- 位置夹在屏幕内，不会拖出去找不回来。
- 标题栏上的按钮（⤢ / ×）不触发拖动。

#### 1.2 历史记录不同步

**根因**：对话一直存在**页面内存里**（app.js 的 `messages`），服务端只是被动接收。
两个 WebView = 两套内存 = 两个平行世界：小窗发的消息主界面看不到，
小窗也不带主界面的上下文（追问会"失忆"）。

**改法：服务端存一份共享转录。**

- `/api/chat` 现在认 `origin`：`"mini"` 或默认 `"page"`。
  - `page`：请求里带的就是完整历史 → **以它为准**重建转录（主界面是权威）。
  - `mini`：只发一句 → 服务端**补上先前转录**再给模型，所以小窗追问有上下文。
- 回合结束把最终回答追加进转录（带 origin）。
- 新端点 `GET /api/live/transcript?since=<seq>` 增量拉取。

两端各取所需：

| 端 | 行为 |
|---|---|
| 小窗 | 显示**全部**条目（你 / AI 各一行，最多 24 条），所以能看到主界面说过什么 |
| 主界面 | `android-ui.js` 每秒轮询，**只回灌 origin === "mini"** 的条目，用 app.js 的 `addMessage()` 插进对话并推进 `messages` 数组 |

主界面首次轮询只取基线、不插入，避免把上次会话的旧消息倒进新对话。

### 第四十二轮：悬浮窗抢走无障碍焦点

**现象**：小窗一开，AI 读到的屏幕就变成了小窗自己（`rootInActiveWindow` 指向我们的
`TYPE_APPLICATION_OVERLAY`），于是它对着自己的界面"操作"。

**两处一起修。**

#### A. 读屏跳过自己的悬浮窗

`AgentAccessibilityService.activeRoot()`：

1. 先看 `rootInActiveWindow`，**只要不是本应用的包**就直接用；
2. 如果是我们的小窗，就从 `windows` 里取第一个非本应用包的窗口根节点；
3. 都拿不到才退回原值。

`readScreen()` / `findNodeByText()` / `foregroundPackage()` / `setTextOnEditable()` /
`pressConfirm()` 全部改走它。

#### B. 运行期间窗口不抢焦点

小窗只要可聚焦就会成为 active window。运行中用户本来也不用打字（发送按钮是灰的），
所以小窗在 `running` 变化时通过 JS 桥调 `AndroidOverlay.setPassive(busy)`：

- 运行中：加上 `FLAG_NOT_FOCUSABLE` —— 窗口仍可点（**停止按钮照样能按**），
  但不再占有输入焦点；
- 空闲：去掉这个 flag，输入框恢复正常。

#### 仍然存在的一个限制

**截图**里还是会包含小窗（MediaProjection 拍到的是合成画面）。所以 `look()` 看到的
画面右上角会多出一个小窗。这属于"AI 看到自己的 UI"，不影响它操作，但如果要彻底干净，
可以在 `look()` 期间临时隐藏小窗——没做，因为那会让用户看不到进度。

### 第四十三轮：气泡态 / 自动授权目录 / 拍照放大 / 续聊上下文 / 小窗优化

#### 1. 悬浮窗可收成气泡

- 标题栏加了「－」：**收起成一个 56dp 圆气泡**，只显示状态（空闲 / 忙 / 错）。
- 气泡**点一下展开**、拖着能移动（位移 > 6px 才算拖，轻点才算点）。
- 原生窗口跟着缩放（`AndroidOverlay.setCollapsed`）：不这么做的话，一个透明的
  300dp 窗口仍然会吞掉它覆盖区域里的触摸。

#### 2. Agent 自己申请目录授权

- 新工具 `requestFolderAccess()`：切到前台并直接拉起系统的文件夹选择器
  （`ACTION_REQUEST_FOLDER` → `treeLauncher`）。
- 然后用 `read_screen()` 自己点进目标文件夹、点「使用此文件夹 / 允许」。
- 提示词写明：读不到文件先调它，**不要让用户自己去设置里翻**。

> 能力边界：SAF 授权必须由用户点确认，App 无法凭空获得某个目录——AI 能做的是
> **自己完成那几次点击**，不是绕过确认。

#### 3. 拍照后的图片不能放大（真 bug）

`Storage.appFile()` 把**绝对路径**当相对路径拼：

```kotlin
File(getExternalFilesDir(null), "/data/user/0/…/files/uploads/x.jpg")
```

相机把照片写进**内部** `filesDir/uploads` 并把绝对路径交给 AI，于是这个路径永远
不存在 → `readFile` / `zoom_in` 报"读不到图片"。

修法：绝对路径先做**归属校验**（必须在 `filesDir` / `cacheDir` / 外部 files 之下），
命中就直接用，否则退回原逻辑（得到不存在的路径，绝不会变成任意文件读取）。

#### 4. 小窗发的新对话，回主界面续聊丢上下文

两个原因：

1. 主界面在后台时 WebView **定时器被节流**，每秒的转录同步停摆；
2. 主界面再发消息时，它把自己的 `messages` 当作完整历史，服务端于是按它重建转录——
   小窗那几条就被覆盖掉了。

修法：主界面监听 `visibilitychange` / `focus`，**一回到前台立刻同步**。之后它发出的
历史里就包含小窗的消息，服务端重建转录时不会再丢。

#### 5. 小窗界面打磨

- 空状态文案（"还没有消息"），不再是一片黑
- 展开时自动聚焦输入框
- 气泡态的状态点更大、带一个"空闲 / 忙 / 错"字样
- 消息区保留最近 24 条、自动贴底（只在本来就贴底时才滚，避免打断往回翻）

工具总数 40 → **41**。

### 第四十四轮：查文档后重做"灵动岛" + 修无障碍读不到自己

#### 1. 安卓的"灵动岛"不是悬浮球

查证（developer.android.com）：

- **Android 16「Progress-centric notifications / Live Updates」** —— 官方给这类
  "持续进行中的活动"的正确形态是**状态栏 chip**，不是浮在界面上的球。
- 关键 API：`Notification.Builder.setShortCriticalText(String)`，**API 36**，
  文档原文：*"designed exclusively for the compact representation (hereafter **chip**)
  shown when the notification is promoted ongoing"*，建议 **≤7 个字符**。

所以折叠行为改成：

| 之前 | 现在 |
|---|---|
| 缩成 56dp 悬浮球 | **完全移除悬浮窗**，状态交给前台通知 |
| 球点击展开 | **点通知** → 重新展开面板 |

- Android 16+：反射调用 `setShortCriticalText`（compileSdk 是 35，只有 35 的
  platform 已安装），chip 上显示「空闲 / 进行中 / 失败」。
- Android 15 及以下：普通常驻通知（系统本身也没有 chip），文案带当前步骤。
- 折叠期间服务每 4 秒问一次 `/api/turn/state`，通知文案跟着真实状态走。
- 磁贴仍然是开关；通知点按=展开。

#### 2. 无障碍读不到 ChinAI3 自己（我上一轮改出来的）

上一轮为躲开悬浮窗，`activeRoot()` **按包名跳过本应用** —— 可主界面也是这个包，
于是"AI 读自己的 App"被一起禁掉了。

改法：

- 判定依据从"包名"换成"**这个窗口有没有可读内容**"（子节点 / 文本 / 描述）。
- 悬浮窗的 WebView 标成 `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS`，
  它取到的根节点是空的，于是被跳过——而主界面有内容，正常可读。
- 回退时先看 `TYPE_APPLICATION` 窗口，避免读到状态栏/通知栏。

### 第四十五轮：球回来了，并且好好做了

上一轮我把折叠做成了"删掉悬浮窗 + 只用通知"，理解偏了：**要优化的就是那个球**，
不是取消它。现在球恢复，而且两条入口并存。

#### 球（悬浮窗的最小形态）

- 52dp 圆形，蓝色渐变 + 白色「AI」，右上角一个**状态角标**：
  灰=空闲、绿=运行中（带呼吸动画）、红=上一轮失败
- **拖着走**（位移 >2px 才算拖），**轻点展开**成面板
- 展开/收起时原生窗口跟着改尺寸（52dp ↔ 300dp），不是留一个透明大窗挡触摸

#### 通知（不是二选一，而是第二入口）

- 前台通知一直都在，折叠时文案=当前状态，点它也能把面板叫回来
- Android 16+ 上还会带上 `setShortCriticalText`（状态栏 chip）
- 点通知 → 原生侧 `evaluateJavascript("window.__miniSetCollapsed(false)")` →
  球变回面板（不会再开第二个窗口）

#### 顺带修的一个坑

`show()` 之前只要 `web != null` 就直接 return，所以"球态点通知"什么都不会发生。
现在 ACTION_EXPAND 分两种情况：已有窗口→让页面展开；没有窗口→新建。

### 第四十六轮：悬浮窗下面那个奇怪的「AI」

**现象**：面板下方多出一个裸露的「AI」。

**原因**：上一轮我把气泡的 CSS 整块删了（为了去掉"悬浮球"），后来加回 DOM 时只补了样式
的一半——`#bubble` 缺了 `display: none`。于是那个 `<div id="bubble"><span class="glyph">AI</span>`
**一直渲染**，而它就在 `#card` 后面，看起来就是面板下方的「AI」。

**修法**：把两态规则补全并断言存在：

```css
#bubble { display: none; … }          /* 默认不出现 */
body.collapsed #card { display: none; }
body.collapsed #bubble { display: flex; }
```

构建时校验：harness 会检查 `body.collapsed #bubble` 存在（这次直接比对 APK 里的文件）。

### 第四十七轮：悬浮窗抢焦点

**之前的做法**：空闲时让它可聚焦（为了方便打字），只在运行中加 `FLAG_NOT_FOCUSABLE`。
问题是**空闲时它就在抢焦点**——可聚焦的悬浮窗会成为 accessibility 的 active window，
AI 读屏读到的就是它自己。

**改成"按需聚焦"**：

| 状态 | flags | 结果 |
|---|---|---|
| 默认（空闲/运行中/球态） | `NOT_TOUCH_MODAL \| NOT_FOCUSABLE` | 不抢焦点，AI 读到身后的 App |
| 用户点进输入框 | 去掉 `NOT_FOCUSABLE` + `requestFocus()` | 能打字，输入法弹出 |
| 失焦 / 收起成球 | 立刻加回 `NOT_FOCUSABLE` | 焦点马上还回去 |

实现细节：刚拿到窗口焦点时 WebView 有时不会马上叫起输入法，所以 `requestFocus()`
之后再 `postDelayed(120ms)` 补一次 `input.focus()`。

### 第四十八轮：球显示不正常 / 点球没反应

两个独立问题。

#### 点球没反应：拖动阈值把小窗的"点"吃掉了

```js
if (Math.abs(dx) + Math.abs(dy) > 2) moved = true;   // 52dp 的球上太敏感
```

手指在 52dp 的圆上几乎不可能只移动 2px，于是每次触摸都被判成"拖动"，
`touchend` 里 `!moved` 永远不成立 → 展开的逻辑一次都没跑过。

- 阈值放宽到 **8px**
- 另外补一个 `click` 兜底（有些 WebView 在 `preventDefault()` 之后不再派发 click，
  无障碍点击也只走 click）

#### 球显示不正常：窗口缩了，页面还按 300px 排版

`updateViewLayout` 改了窗口尺寸，但 WebView 有时仍按旧视口渲染 → 窗口里看到的
是面板左上角的一小块。

三处一起兜：

1. 气泡改成 `position: fixed; left:0; top:0`，不再依赖 body 布局；
2. 页面在收起/展开后 `requestAnimationFrame` 里强制一次重排 + `resize` 事件；
3. **原生侧**在改尺寸后再 `evaluateJavascript` 强制
   `document.body.classList.toggle('collapsed', …)` —— 页面的 JS 万一抛错，
   窗口已经缩了而它还在渲染整块面板，那看起来就是"球坏了"。

### 第四十九轮：球不见了 —— 换成原生绘制的球

**现象**：点「－」之后什么都没了。

**根因**：折叠的做法是"把 WebView 窗口从 300dp 缩到 52dp"。WebView 在窗口尺寸
剧变后经常不重绘，52dp 的窗口里就是一片空白——球自然"不见了"。上一轮加的
`position: fixed`、强制 resize、原生补 class，都只是在跟这个渲染问题较劲。

**改法：球不再用 WebView 画。**

新增 `device/OverlayBall.kt`：一个自绘 `View`，画三样东西——

- 蓝色实心圆
- 白色「AI」
- 右上角状态点（灰=空闲、绿=运行中、红=失败）

折叠时**整个移除面板窗口**，单独 `addView` 这个球（56dp，`FLAG_NOT_FOCUSABLE`）：

- 拖动：原生 `OnTouchListener`，位移 > 8dp 才算拖，`ACTION_UP` 时没拖动就展开
- 状态：服务每 4 秒问 `/api/turn/state`，直接改 `ball.running / failed` 触发重绘
- 展开：移除球 → 重建面板（`show()` 里也会先移除球，避免"球 + 面板"并存）

`onStartCommand` 也重写了：通知点按 = 展开（球在则先移除），磁贴在无窗口时才新建。

### 第五十轮：小窗本体没了

**现象**：折叠成球之后，再点球/通知，面板回不来了。

**根因**：`showBall()` 里 `hide()` 直接 `destroy()` 了 WebView，展开时再 `WebView(this)`
新建一个。销毁后重建 WebView 是这条链路里最容易崩的一步（黑屏、空白、甚至进程崩溃），
而且面板里的状态（正在输入的草稿、滚动位置、轮询）也一起丢了。

**改法：面板窗口不销毁，只挪到屏幕外。**

| 动作 | 之前 | 现在 |
|---|---|---|
| 收起 | `removeView` + `destroy()` | 面板窗口 `x = -(width + 40dp)`（屏幕外） |
| 展开 | 新建 WebView | 把窗口挪回**原来的坐标**，`requestLayout()` |
| 通知点按 | 可能什么都不做 | 统一走 `expandFromBall()` |

好处：WebView 只创建一次，输入草稿、滚动位置、转录轮询都还在；也不会触发
"destroy 后重建"的坑。屏幕外的窗口没有焦点、不参与无障碍活动窗口判定。

### 第五十一轮：开小窗的按钮全都"没反应"

三个原因叠在一起：

1. **磁贴的判定错了**：`isShowing` 只在 `onDestroy` 时归零，而折叠成球时面板只是
   被挪到屏幕外 → `isShowing` 仍为 true → 点磁贴走的是 `stopService`，看起来
   **什么都没发生**。现在磁贴发 `ACTION_SHOW`，球在屏幕上时也会把面板叫回来。
2. **`panelX/panelY` 默认是 0**：`expandFromBall()` 无条件写回坐标，于是"没折叠过
   也展开"时会把面板甩到左上角（可能就是你说的"本体没了"）。现在只有真正折叠过
   才恢复坐标。
3. **面板按钮/磁贴/通知三处入口行为不一致**：统一成 `ACTION_SHOW`，服务里
   `onStartCommand` 打一行日志（`action=… web=… ball=…`），出问题能直接看出来。

另外 `show()` 里现在会记下**面板的初始坐标**，展开时原样挪回。

### 第五十二轮：还是没反应 —— 去掉前台服务

反复"没反应"最可能是**服务根本没起来**，而这条链路上最脆的一环是前台服务：

- `startForegroundService()` 要求 5 秒内必须 `startForeground()`，否则系统直接
  抛 `ForegroundServiceDidNotStartInTimeException` —— 用户看到的就是"什么都没发生"；
- Android 14 对 FGS **类型**校验很严，`specialUse` 还需要 manifest 属性，任何一处
  不对就是启动即崩。

所以把这个服务**降级成普通 started service**：

| 之前 | 现在 |
|---|---|
| `startForegroundService` + `startForeground(specialUse)` | `startService` + 普通常驻通知 |
| 失败时静默 / 崩溃 | `onCreate` 全程 try/catch，失败 **Toast 说明原因** |

代价：服务可能被系统回收。实际影响不大——App 进程本身常驻（要跑本地服务和无障碍），
而且磁贴/按钮随时能再拉起来。

同时把入口统一成 `ACTION_SHOW`，`onStartCommand` 打日志：

```
onStartCommand action=… web=… ball=…
```

如果你装了这版还是没反应，**请把点按钮后出现的 Toast 文字告诉我**——现在每一种
失败都有话说（没权限 / 启动失败 + 异常名 / 无法 addView）。

### 第五十三轮：悬浮窗重构

上一版为了同时维护"面板 + 球"引入了太多隐式状态（屏幕外坐标、isShowing、
collapsed 标志、JS 里的 class 切换），每加一个入口就多一条相互矛盾的路径，
最后表现成"点了没反应"。这一轮把整块重写。

#### 新的状态机

```
Mode.NONE ──showPanel()──▶ PANEL ──collapse()──▶ BALL
    ▲                        │                    │
    └──── close()/stopSelf ──┴──── 点球 showPanel ─┘
```

- **任何时刻只有一个窗口**。切换 = 先移除旧的，再添加新的。
- 没有"屏幕外坐标"，没有 `isShowing`、没有 `collapsed` 布尔、没有页面里的
  collapsed class——状态只有 `mode` 一个。
- 面板的 WebView 每次展开都**重建**（页面本身无状态，对话在服务端），
  不再做"挪走再挪回"那种事。

#### 三个入口统一

| 入口 | 动作 |
|---|---|
| 磁贴 | `mode==panel` → 收起；否则 → `ACTION_PANEL` |
| 悬浮球 | 轻点 → `showPanel()`（原生 View，不走 JS） |
| 通知 | `ACTION_PANEL` |
| 面板「－」 | `AndroidOverlay.collapse()` → `showBall()` |
| 面板「×」 | `AndroidOverlay.close()` → `stopSelf()` |

#### 失败必须可见

`onCreate` / `onStartCommand` / `addView` 三处都 try/catch，失败一律 Toast
（权限缺失 / 启动失败 + 异常名 / 无法 addView），`onStartCommand` 另打一行
`start action=… mode=…`。

#### 页面瘦身

`mini.html` 删掉了气泡的 DOM/CSS 和 `applyCollapsed`，只保留面板 UI——
球是原生 `OverlayBall`，页面不需要知道它的存在。

### 第五十四轮：悬浮窗搬进无障碍服务（TYPE_ACCESSIBILITY_OVERLAY）

**这是本轮的关键改动，也是之前反复"点了没反应"的根因方向。**

以前悬浮窗是一个独立的 `Service` + `TYPE_APPLICATION_OVERLAY`，它依赖：

1. `SYSTEM_ALERT_WINDOW`（「显示在其他应用上层」）——用户没授或系统撤销时，
   一切静默失败；
2. 前台服务类型、`startForeground` 的 5 秒时限、`startService` 的后台限制；
3. 一个需要自己维护的生命周期。

而 Android 给**无障碍服务**专门留了一种窗口类型：`TYPE_ACCESSIBILITY_OVERLAY`，
**不需要任何悬浮窗权限**。恰好这个 App 的无障碍服务本来就必须开着（AI 的手）。

所以：

| 之前 | 现在 |
|---|---|
| `OverlayService`（独立 Service + 前台通知 + 三种 Action） | `device/FloatingOverlay.kt`，由 `AgentAccessibilityService` 持有 |
| `TYPE_APPLICATION_OVERLAY`（要权限） | `TYPE_ACCESSIBILITY_OVERLAY`（不要权限） |
| 磁贴 → 起服务 → 加窗口 | 磁贴 → **直接** `svc.showFloatingPanel()` |
| 失败点分散在服务生命周期里 | 三处 try/catch + Toast，失败必有声音 |

保留的兜底：如果某个 ROM 拒绝 `TYPE_ACCESSIBILITY_OVERLAY`，且用户给过
「显示在其他应用上层」，会自动换成 `TYPE_APPLICATION_OVERLAY` 再试一次。

磁贴还加了**冷启动等待**：进程刚起来时无障碍可能还没绑定，先等最多 2 秒
（读 `ENABLED_ACCESSIBILITY_SERVICES` 确认确实已启用），而不是立刻报"请先开启无障碍"。

`OverlayService.kt` 已删除，manifest 对应条目也移除了。

### 第五十五轮：回到能用的那条路（前台服务 + 应用悬浮窗）

用户的旧包（能正常打开悬浮窗）走的是：**前台服务 + `TYPE_APPLICATION_OVERLAY`**
（「显示在其他应用上层」已授权）。上一轮我改成"塞进无障碍服务、用
`TYPE_ACCESSIBILITY_OVERLAY`"，理论上不需要权限，但那台机器上直接不显示——
部分 ROM 就是这么做的。

所以这一轮不是再加兜底，而是**回到已证明可用的路径**：

| 项 | 现在 |
|---|---|
| 宿主 | `OverlayService`（**前台服务**，`specialUse` 类型 + subtype 属性） |
| 启动方式 | 磁贴/按钮 → `startForegroundService`（后台 `startService` 在 Android 8+ 会被拒） |
| 窗口类型 | `TYPE_APPLICATION_OVERLAY`（需要并已获得权限） |
| 首次启动 | `onCreate` 里立刻 `startForeground`，不会踩 5 秒时限 |
| 没权限 | Toast + 直接跳系统的「显示在其他应用上层」开关页 |

`FloatingOverlay` 保留为窗口实现（面板 / 球 / 状态点 / 拖动 / 按需聚焦），
宿主由参数决定：传 Service 就用应用悬浮窗，传无障碍服务才用它的专属类型。
这样两套宿主共用一份窗口代码，不会再分叉。

### 第五十六轮：面板改成原生控件（不再用 WebView）

反复"窗口好像开了但什么也看不到"之后，把面板从 **WebView 指向 /mini** 换成
**原生 View**：状态行 + 最后一条消息 + 输入框 + 停止/发送。

理由很直接：显示一个输入框和两行状态，不需要一个浏览器。而 WebView 在 Service
窗口里的失败方式全是静默的——页面加载失败、JS 桥不通、渲染空白，用户看到的都是
"没反应"。

| 之前 | 现在 |
|---|---|
| `WebView` + `/mini` + JS 桥（`collapse/close/expand/moveBy/focus`） | `FloatingPanel`（LinearLayout + TextView + EditText + 两个按钮） |
| 状态靠页面轮询 | 宿主每 2.5 秒拉 `/api/turn/state` + `/api/live/transcript`，直接改控件 |
| 失败点：加载/渲染/桥 | 失败点：只有 `addView`（会 Toast） |

输入法：窗口默认 `FLAG_NOT_FOCUSABLE`（不抢无障碍焦点），点输入框时才
`requestPanelFocus()` 打开焦点并弹键盘。

`mini.html` 与 `/mini` 路由保留但已不再使用（主界面用的是 `android-ui.js`，
悬浮窗现在不用页面）。

### 第五十七轮：面板能拖了

改成原生面板后漏掉了拖动。补上：

- 标题栏（圆点 / 「ChinAI3」/ 空白处）拖动 → `host.movePanelBy(dx, dy)` →
  `WindowManager.updateViewLayout`。
- 三个按钮（－ ⤢ ×）本身是 clickable，会自己吃掉点击，不会误触发拖动。
- 位置夹在屏幕内：`x ∈ [0, 屏宽-窗宽]`，`y ∈ [0, 屏高-140dp]`。
- 球本来就能拖（原生 `OnTouchListener`）。

### 第五十八轮：简化成一个胶囊

按要求砍到底：**只有一个黑色半透明椭圆**，里面一个状态点 + 一个「ChinAI3」按钮。

| 元素 | 说明 |
|---|---|
| 状态点 | 灰=空闲、绿=运行中、红=失败；每 2.5 秒问一次 `/api/turn/state` |
| 「ChinAI3」 | 点一下回主界面，胶囊随即收起 |
| 拖动 | 拖整条即可移动，位移 >8dp 才算拖，否则算点击 |

删掉的：面板、输入框、停止按钮、消息预览、WebView、`FloatingPanel.kt`、
`OverlayBall.kt`、`mini.html` 的引用（页面文件保留但已不用）。

**不影响无障碍/焦点**：

- 窗口固定 `FLAG_NOT_TOUCH_MODAL | FLAG_NOT_FOCUSABLE`，永远不会成为
  accessibility 的 active window；
- View 设 `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS`，不进入无障碍树；
- 没有任何输入控件，所以也不需要"按需拿焦点"那套逻辑了。

磁贴变成开关：显示中再点一次 = 收起。

### 第五十九轮：点胶囊不再自动收起

之前点「ChinAI3」会打开 App 并**把胶囊收掉**。改成：打开 App，胶囊**留着**——
回到主界面后它还在，状态点继续更新，也随时能再点（虽然此时已经在 App 里了）。

想移除胶囊：点磁贴（磁贴是开关）。或者从通知里关掉。

### 第六十轮：Agent 一开始跑就自动显示悬浮条

- `OverlayService.autoShow(ctx)`：已经显示就跳过；没权限就**安静跳过**
  （悬浮条只是"顺手看状态"，不该让一次任务因为界面起不来而失败）。
- 挂载点两处：
  - `/api/chat` 的回合开始处 —— 用户发消息、或从小窗/其他地方发起；
  - `ScheduleRunService` 执行日程前 —— 后台定时任务也可见。
- 任务结束后**不自动收起**（上一轮的要求：回到 App 后胶囊留着）。

### 第六十一轮：悬浮条可从设置 / 快捷设置关闭

新增一个持久开关 `OverlayPrefs.enabled`（默认开）。

| 入口 | 行为 |
|---|---|
| 快捷设置磁贴 | 显示中 → 关（并记住"不要"）；未显示 → 开（并记住"要"） |
| 原生设置 `3.8` | Checkbox「显示悬浮条」；勾上=显示、取消=关闭 |
| `ACTION_CLOSE` | 关闭时写 `enabled=false` |

**关键点**：`autoShow`（Agent 开始执行自动显示）会**先看这个开关**。
否则用户关掉之后，下一轮任务又把它弹出来，"关闭"就成了摆设。

### 第六十二轮：刷新后"半截回答"和正在跑的 AI 都丢了

**根因**：页面消费的是**一次性的流式响应**。刷新 = 断开，正在输出的半截内容随
`reader` 一起消失；而且页面自己也不知道"还有一回合在跑"，看起来就像 AI 也停了。

**服务端**：把本轮已经吐出的**原始流**留一份（`turnRaw`，上限 300KB），
在 `/api/turn/state` 里以 `partial` 返回——**只在运行中给**，结束后交给转录里的
最终回答，避免重复。

**页面**（`android-ui.js`，加载时）：

1. 先把 `/api/live/transcript?since=0` 的整段转录铺回来——对话本身不该因刷新消失；
2. 若 `/api/turn/state` 说还在跑，用 `partial` 重新 `parseSegments` + `renderStream`，
   把半截输出**原样接上**（包括工具步骤的折叠）；
3. 之后每秒跟一次，回合结束时收尾并把最终文本推进 `messages`，
   这样接下来的追问有上下文。

自己正在发消息时（`generating`）不介入，避免和正常流式渲染打架。

### 第六十三轮：刷新后接回来了，但"停止"按钮没出现

上一轮只补了"半截输出"，忘了按钮状态：`发送/停止` 的切换是 app.js 的 `send()`
在开始时做的（`sendBtn.hidden / stopBtn.show`）。刷新后这一轮不是页面发起的，
`send()` 从没跑过，所以界面还是"空闲"状态——**停止按钮不存在**。

修法：接回回合时（`/api/turn/state` 说 running 且当前页不是发起方）：

- `setRunningChrome(true)`：隐藏发送、显示停止；
- 回合结束再切回来。

`stop` 按钮在 app.js 里已经绑好了 `fetch("/api/stop")`，所以接回来的回合真的能停。

### 第六十四轮：文件格式 / 全盘权限 / 放大开关 / 顶栏整理

#### 1. 不再只能写 txt

`writeFile` 现在按扩展名生成**真正的** Office 文件：

| 格式 | 做法 |
|---|---|
| `.md` / `.txt` / 其他文本 | 直接写文本 |
| `.docx` | 手写最小 OOXML 包（一行一段，`#` 开头加粗） |
| `.xlsx` | 手写最小 OOXML 包（一行一表，Tab/逗号/竖线分列） |
| `.pptx` | 内置模板 `res/raw/pptx_template.pptx`，运行时替换内容并按 `# 标题` / `---` 分页 |

docx/xlsx 的包结构用 `OfficeFilesTest` 校验（zip 部件齐全、XML 可解析、内容存在）。
pptx 用 python-pptx 生成的最小模板做底，母版/版式/主题都不用我们手写。

#### 2. 完整的文件系统权限（非 root）

- 新增 `MANAGE_EXTERNAL_STORAGE`；`Storage.hasAllFiles()` 检测
  `Environment.isExternalStorageManager()`。
- 授予后 `/storage/emulated/0` 下**任意绝对路径**直接走 `java.io.File`
  （读/写/列目录/建目录/删除/写二进制），不再需要逐个文件夹授权。
- **没授予时完全退回原样**（SAF 逐目录授权），不会因为权限缺失而报错。
- 原生面板新增「授予所有文件访问权限」按钮 + 状态显示。

#### 2.2 / 2.3 放大：少用、可关

- 提示词改写：只在**确实读不出字符**时才 `zoom_in`，一次任务最多 1–2 次；
  明确说明 `look()` 给的是原分辨率，不要因为"可能不清楚"就放大。
- 新增开关「允许 AI 放大图片（zoom_in）」：关掉后 `zoomIn` 工具**不注册**。

#### 5. 顶栏整理

顶栏的 **钥匙（API）** 和 **设置** 两个图标收进 ⋯ 二级菜单，点击转调原按钮
（`display:none` + 原按钮 `.click()`），行为不变、顶栏更空。

#### 4. 顶栏的悬浮条开关

顶栏加了一个小图标，点一下显示/隐藏悬浮条（走 `ChinAI3.togglePill()` 桥）。
原来那个悬浮球/胶囊仍然保留，两条路都行。

#### 3. 历史记录

悬浮窗现在只是一个胶囊，不再发消息，所以 `origin: "mini"` 那条同步链路已经
没有产生者；服务端转录只服务"刷新后恢复"。原有的历史保存（`/api/history/add`）
没有改动。

### 第六十五轮：read_screen 截断要明说 + 提供完整读取

**问题**：原来的上限是"访问 400 个节点就停"，而且**静默截断**——模型不知道后面还有东西，
于是会说"界面上没有这个按钮"。这比慢更糟，因为它会让模型做出错误判断。

#### 1. 按输出字数截断（真正的成本）

| 之前 | 现在 |
|---|---|
| `maxNodes = 400`，纯容器也计数 | `maxNodes = 1200` **且** `maxChars = 20000` 双保险 |
| 截断后什么都不说 | 返回 `truncated / emitted`，工具层拼出明确提示 |

#### 2. 截断时的提示（模型能照着做）

```
[已截断] 这次只列出了前 N 个控件（访问到 M 个节点就到达上限）。界面上还有内容没显示。
要继续，二选一：
  1) 用 scroll/swipe 把后面的内容滚进视野，再 read_screen()；
  2) 调用 readScreenAll() 一次读取完整界面（很长，谨慎用）。
```

#### 3. 完整读取接口

新增工具 **`readScreenAll()`**：`maxNodes = 20000`、`maxChars = 120000`。
只在 `read_screen` 明确报截断、且确实需要看全时才用。

提示词同步补了一句：**不要因为截断就说"界面上没有这个按钮"**，先滚动或读全。

工具总数 41 → **42**。

### 第六十六轮：顶栏 = 状态栏 / 实况窗胶囊

上一轮我理解成"App 顶栏"，做成了主界面里的小图标。你指的是 **Android 的状态栏 /
实况窗胶囊**——官方叫 **promoted ongoing notification**：Android 16 的
`setShortCriticalText()` 会把内容显示在状态栏那个小胶囊里（文档原文：
*designed exclusively for the compact representation (hereafter "chip")*，
建议 ≤7 字符）。

所以新增 `device/StatusNotifier.kt`，**不画任何悬浮控件**：

| 时机 | 通知 |
|---|---|
| 回合开始 | 常驻通知「正在思考… / 正在操作：xxx」，chip 文案「进行中」 |
| 每一步（onStep） | 更新正文，chip 不变 |
| 成功结束 | **撤销**（实况窗本来就该在活动结束时消失） |
| 失败结束 | 保留「上一轮执行失败 · 点按打开」，chip「失败」 |
| 日程任务 | 同样在开始时显示、结束时撤销 |

- Android 16+：反射调用 `setShortCriticalText`，状态栏出现胶囊；
- 更低版本：常驻通知 + `setSubText`（系统本身没有胶囊）。
- 点通知 → 打开 ChinAI3。

同时**撤掉了主界面顶栏那个小图标**（那是我理解错的产物）。悬浮胶囊仍然保留，
两个是独立的：胶囊是"随手能点"，通知是"系统级状态"。

### 第六十七轮：PPT 写不出来 —— 两个原因

#### 1. 模型根本不知道自己能写

`writeFile` 的描述只有一句"写入文件"。模型于是按"我只能写文本"处理，用户要 PPT
时它直接说做不到。现在描述里写清了四种格式和各自的写法约定；
系统提示词也加了一段：「要 Word/Excel/PPT 就直接写文件，别说只能写文本」。

#### 2. 分页逻辑凭空造了一页空的

回归测试（新增 `pptx is a real package with one slide per section`）立刻抓到：

```
# 第一页        ← 标题
要点 A / 要点 B
---             ← 这里已经 flush，但把 title 置成了 "内容"
# 第二页        ← 又把那个假标题 flush 成一张空页
```

结果 3 张：第一页 / **空页** / 第二页。已重写成"分隔符只收尾、不造页"：

- `---` / `# 标题` → 先把当前页收掉，再开始新的；
- 没有标题标记时，**第一行当标题**，其余是正文；
- 空文档才退化成一张空白页。

单测覆盖：2 段配置必须产出 2 个 `<p:sldId>`、两个 slide 部件、`[Content_Types]`
里有两处 Override，且每页的 XML 可解析、文字正确。

### 第六十八轮：胶囊记住位置 / 文档结构化读写与编辑

#### 1. 胶囊记住上次位置

拖动松手时把 `x/y` 写进偏好（`pill_x`/`pill_y`），下次显示（包括进程重启后）
回到原处，并夹在屏幕范围内。

#### 2. 文档不再是"一次性重写"

之前只有 `writeFile`：整篇重写、格式只有粗体和分段，改一个单元格也只能全文重发。
新增 `fs/DocumentModel.kt` + 两个工具：

| 工具 | 作用 |
|---|---|
| `readDocument(path)` | 结构化读取：docx 按段落（标题标 `[H1]`/`[B]`）、xlsx 按单元格（`A1: 值`）、pptx 按每页（标题 + 正文） |
| `editDocument(path, ops)` | **增量编辑**，ops 是 JSON 数组 |

支持的操作：

```jsonc
// docx：追加段落（h1/h2/h3/bullet/normal）
[{"paragraph":{"text":"结论","style":"h1"}},
 {"paragraph":{"text":"要点","style":"bullet"}}]

// xlsx：改单元格（按 ref 定位，整表按行重写，保留其他单元格）
[{"cell":{"ref":"B2","value":"42"}}]

// pptx：末尾追加一页（已有页面原样保留）
[{"slide":{"title":"第二页","bullets":["甲","乙"]}}]
```

实现要点：

- docx：往 `word/document.xml` 的 `</w:body>` 前插 `<w:p>`，标题用直接格式（粗体 + 字号），
  不依赖 `styles.xml`——外来的 docx 也能追加；
- xlsx：先把 `sheet1.xml`（含 `sharedStrings`）解析成 `ref -> value`，改完按行重写，
  数字写成数值、文本写成 `inlineStr`；
- pptx：`OfficeFiles.addSlides()` 保留现有 slide 部件，只重建
  `sldIdLst` / rels / content-types，并按序号追加新页。

`readDocument` 每次最多读 40MB；`editDocument` 失败时**原样返回**不写坏文件。

新增 4 个单元测试（docx 追加、xlsx 改格、pptx 加页保留旧页、坏 ops 不损坏文件）。

工具总数 42 → **44**。

### 第六十九轮：局域网发现 / 互发消息（手机 ⇄ 电脑）

同一 Wi-Fi 下，手机和电脑版 ChinAI3 可以直接互发消息。

#### 协议（两端完全一致，实现只有几十行）

```
UDP :47823   {"t":"chinai3?","v":1}                     ← 谁在线？
             {"t":"chinai3!","v":1,"id":..,"name":..,   ← 我在这
              "platform":..,"port":..}

HTTP :8731(桌面) / :8732(手机)
             GET  /lan/info                → 本机身份（是否需要密码）
             POST /lan/message             → {"password","text","from"}
```

- **主 API 仍然只绑 127.0.0.1**（它没有任何鉴权）；对外只多开一个极小的端口，
  唯一能做的事就是"带密码投递一条消息"。
- 密码是**对方设备的**密码。输一次就记在配对表里；AI 只能发给已配对的设备，
  **永远看不到密码**。

#### 手机端

- `device/LanDiscovery.kt`：UDP 应答 + 广播扫描 + 发送 + 配对表。
- 原生面板 `3.9 · 局域网`：设本机密码 → 扫描设备 → 选设备 → 输入对方密码 + 消息 → 发送。
- 收到消息：通知 + 写进收件箱；`android-ui.js` 轮询 `/api/lan/inbox`，
  以「【局域网·设备】正文」的形式插进对话，AI 正常回应，追问也有上下文。
- 新工具 `lanPeers()` / `sendLanMessage(to, text)`，提示词里写清了"没配对就让用户去设置里输密码，
  不要向用户索要密码"。

#### 桌面端（`~/chinai3-win` 与 `/usr/tsai-12/chinai3`）

- 同一份 `lan.py`：UDP 应答 + `/lan/info` + `/lan/message` + `/api/lan/*`。
- 收到消息：`set_inject({"label":"局域网·xxx","prompt":正文})` —— 桌面 UI 会显示
  「局域网·xxx」标记，AI 拿到正文；同时尝试 `notify-send` 弹桌面通知。
- 命令行：`python3 lan.py scan` / `python3 lan.py send <host> <密码> <正文>`。

工具总数 44 → **46**。

### 第七十轮：给桌面版加"局域网"UI

协议和接口已经通了，但桌面只能靠 curl 用。这一轮补上界面（`~/chinai3-win` 与
`/usr/tsai-12/chinai3` 两份都改了）：

- ⋯ 菜单新增 **「局域网」**（`#lanBtn`）→ 打开 `#lanModal`；
- 模态里三块：
  1. **本机密码**（input + 保存 → `POST /api/lan/password`）；顶部提示会显示
     「本机：xxx（已设密码 / 还没设密码）」；
  2. **扫描设备**（`POST /api/lan/peers`，约 1.5 秒）→ 列表显示
     「名称 · 平台 · 地址」，已配对显示"发送"，否则"输入密码"；
  3. 选设备 → 输入对方密码 + 消息 → `POST /api/lan/send`，成功后记入配对表。
- **收件箱轮询**：`/api/lan/inbox?since=` 每 2 秒拉一次，把收到的消息以
  「【局域网·设备】正文」插入对话（同时 push 进 `messages`，追问有上下文）。
  首次轮询只取基线，避免把旧消息倒进新对话。

服务端 `lan.py` 同步补了收件箱（`/api/lan/inbox`）。

已用 Flask test client 验证：
读 info → 错密码 401 → 正确密码 200 且触发回调 → 收件箱能按 `since` 增量取。

> 手机端仍用自己的**原生**面板（`3.9 · 局域网`），不走浏览器 `prompt()`——WebView 里
> 没有实现 `onJsPrompt`，`prompt()` 会直接返回 null。

### 第七十一轮：PPT 让 AI 自己定模板

不再只有一个内置底板。新增工具 **`makePptx(path, spec)`**，spec 是 JSON：

```json
{
  "template": "/路径/底板.pptx",              // 可选：用现成文件当底板
  "theme": {
    "bg": "0F1720", "title": "FFCC00", "body": "C9D1D9",
    "title_size": 44, "body_size": 18, "font": "Microsoft YaHei"
  },
  "slides": [
    {"title": "封面", "layout": "title"},
    {"title": "要点", "bullets": ["甲", "乙"], "layout": "bullets"},
    {"title": "谢谢", "layout": "section"}
  ]
}
```

生成时**逐个 slide 写入真实的 XML 样式**，不是换个颜色名：

- `<p:bg><a:solidFill><a:srgbClr val="…">` —— 每页背景色；
- 标题/正文各自 `<a:rPr sz=… b=…><a:solidFill>` + `<a:latin>/<a:ea>` 字体；
- `layout`：`title`（居中大标题）、`bullets`（项目符号列表，带 `buChar`）、
  `section`（居中标题 + 副标题）；
- `template` 给了就直接拿那个 pptx 的母版/版式当底板（保留它的主题），只替换页面内容。

提示词里加了：需要"好看一点/有主题"时用 `makePptx` 自己定颜色和字号，
也可以让用户给一个现成 pptx 当底板。

工具总数 46 → **47**；新增单元测试验证底色、标题色、字号、字体确实写进 XML，
并且 3 页配置生成 3 个 slide 部件。

### 第七十二轮：局域网消息 = 给 AI 的任务（自动执行）

之前收到局域网消息只是"插进对话"，AI 并不会动。现在改成**自动跑一轮**：

- 手机：`android-ui.js` 拉到收件箱新条目后，走 `send({reuse: text})` ——
  和用户自己发消息完全同一条路径（插入用户消息 + 开始一轮）。
- 桌面：`app.js` 的收件箱轮询调用 `window.__lanQueueTask(text)`，同样 `send({reuse})`。
- **队列**：如果 AI 正在跑，先把消息排队，等 `generating` 变 false 再发；
  多条消息按顺序一条一轮，不会互相打断或丢失。
- 桌面服务端 `_lan_on_message` 不再 `set_inject`（否则同一句话会被当成隐藏提示词
  再前置一次，AI 看到两遍），只打日志。

提示词补了一条：**看到「【局域网·设备】」开头的消息，那是别人让你执行的任务，
直接照做，不要反问**；做完要回话就用 `sendLanMessage(to, 结论)`。

### 单元测试（187 个，全绿）

本轮新增 28 个：`LazinessCheckTest`（8，含"写作任务不得误报"）、`JsonListStoreTest`（9，含
"损坏文件必须退化为空列表而不是抛异常"、"不得留下 tmp 文件"）、`ScheduleTimingTest`（11，
含"到点即触发""同一天不重复触发""畸形时间永不触发"）。

### 尚未实测的 ⚠️（只能在真机上验证）

## 八、首次使用

1. 打开 App → 底部「权限/设置」
2. **屏幕录制**：授予录屏（AI 的眼睛）
3. **无障碍**：设置 → 无障碍 → 已安装的服务 → 「ChinAI3 屏幕控制」（AI 的手）
4. **文件夹**（可选）：授权一个目录，AI 才能读写你的真实文件
5. **模型 API**：填 DeepSeek API Key（默认 `https://api.deepseek.com`，模型 `deepseek-v4-flash-vision-exp`）

---

## 九、诚实的能力边界

| 能力 | 状态 |
|---|---|
| 看屏幕（截图 + 视觉模型） | ✅ |
| 识别屏幕文字（ML Kit 中文） | ✅ |
| 点击 / 滑动 / 长按 / 滚动 | ✅ 需开无障碍 |
| 按文字点击 | ✅ 比坐标可靠 |
| 系统按键（返回/桌面/多任务） | ✅ |
| 输入文字（焦点输入框） | ✅ 部分场景受限 |
| 万能按键注入（如 Ctrl+X） | ❌ Android 无障碍无此能力 |
| 启动应用 / 打开网址 | ✅ |
| 剪贴板读写 | ✅ |
| 文件读写 | ✅（私有目录 + SAF 授权目录） |
| 读取任意 App 内部数据 | ❌ 沙箱限制 |
| 后台持续操作 | ⚠️ 需前台服务，系统可能限制 |

---

## 图片方向：竖拍照片被当成横图发给模型

### 症状

竖着手机拍的照片发给 AI，AI 一会说"这是一张横向的图"，一会把图里的东西描述成横躺的；
横着拍就没问题。图在手机上看着完全正常。

### 为什么

手机竖持拍照时 sensor 是横的：**磁盘上的像素是横置的**（比如 4000×3000），真实方向写在
EXIF `Orientation=6/8` 里。相册 App 会读这个标签摆正显示，浏览器 `<img>` 也会自动应用，
所以人眼看到的一直是对的。

但发给模型的只是**像素**：EXIF 标签在 base64 里对多数模型等于不存在。于是模型看到一张
躺着的大图，自然按横图描述。

同理，横拍时 `Orientation=1`（不需要转），所以"横拍没问题"。

### 三个真正的坑

1. **HEIC/HEIF 原样发。** 旧代码是 `if (ext !in JPEG_EXTS) return encodeRaw(...)`，
   即非 jpg 一律原封不动发字节。相机设成"高效格式"时存的是 `.heic`，方向信息在
   ISOBMFF 容器的 `irot` 盒里而不是 JPEG 的 APP1 段 —— 模型既读不到方向，很多模型
   连 HEIC 都不支持。

2. **扩展名会说谎。** 拍照走 `ACTION_IMAGE_CAPTURE`，文件名是我们自己起的
   `photo_xxx.jpg`（见 `MainActivity.pickCamera`）。相机若按高效格式写，就变成
   "mime 报 image/jpeg、内容是 HEIC"，模型侧直接解析失败。

3. **方向读不到时不该瞎猜。** `android.media.ExifInterface` 对大厂相机写出的某些
   非标准 JPEG 会返回 `UNDEFINED`。旧代码把这个当成"不需要转"，于是竖图继续横着发。

### 修法

`ImagePrep` 重写，规则是「**按文件头判定真实格式，再决定是否重编码**」：

| 真实格式（文件头） | 方向=1 且 ≤4096px | 其它情况 |
|---|---|---|
| jpg/jpeg | 原样发（无损、不花 CPU） | 解码 → 按 EXIF 摆正 → JPEG 92 |
| heic/heif/avif | — | 解码 → 摆正 → JPEG |
| png/webp/gif/bmp | 原样发 | 解码 → 摆正 → JPEG |

- 文件头嗅探 `sniffExt()`：JPEG `FF D8 FF`、PNG `89 50 4E 47`、GIF `GIF8`、BMP `BM`、
  WebP `RIFF....WEBP`、ISOBMFF `....ftyp` + brand（heic/heix/hevc/mif1… / avif）。
- 方向读取两条路兜底（文件路径 → `InputStream`），都失败才当 `ORIENTATION_NORMAL`：
  **宁可不动，也不要凭空转 90° 把本来正确的图转歪**。
- 尺寸按 2 的幂采样到 ≤4096，旋转时不会 OOM。

### 怎么验证的

1. **矩阵语义**：用 PIL 的 `ImageOps.exif_transpose`（浏览器/相册的标准行为）作为
   标准答案，逐值核对 `Orientation = 1/3/6/8`。6 和 8 最容易把方向搞反，
   核对结果"尺寸 + 红蓝标记块落点"完全一致。
2. **决策逻辑单测**（`ImagePrepTest`，7 个用例）：竖拍 jpg 必须重编码、HEIC 必须转码、
   超 4096 要缩、尺寸量不出来时保守处理、各种文件头嗅探。
   写测试时**当场抓到我自己的一个反向判断**（`if (!hasRotation(...)) return false`），
   如果没测，这个 bug 会让所有正常图都被无谓重编码、而有方向的图反而原样发。
3. **诊断出口**：`ImagePrep.lastReport` 会显示在设置面板 →「诊断」里，形如
   `IMG_0001.jpg: 6(顺时针90) → 摆正后 3000x4000`。用户抱怨"AI 看不清"时，
   这一行能直接区分「EXIF 没读到」「读了但没转」还是「根本没走这条路」。

### 仍需真机确认

`Bitmap.createBitmap` 的旋转语义、华为对 HEIC 的解码支持都只能在真机上验；无设备环境
下只做到静态 + 纯逻辑层面。装包后发一张竖拍图，看设置里那行诊断即可判断是否生效。

---

## 深度思考结束后「过程没了」

### 症状

实时思考时一切正常（文字边生成边显示），但一轮结束的**瞬间**整段推理从屏幕上消失，
只剩一行「操作过程 ▸」。

### 两层原因，各自独立

**第一层（真正的元凶，1.0.11 引入）：`_progToggle` 让「结束就收起」第一次生效。**

`app.js` 生成思考块时是：

```js
d.open = !s.ms;                                   // 有内容时就展开
d.addEventListener("toggle", () => { d._userToggled = true; });
```

这一行赋值本身会触发 `toggle` 事件，于是 `_userToggled` 立刻变成 true —— 而
`renderStream()` 里那句『生成结束就收起』是 `if (ended && !n._userToggled && n.open) n.open = false;`，
条件永远不成立。**这个 bug 从 1.0.0 就存在**，只是它的效果是"该收的没收"，没人注意到。

1.0.11 为了修这个 bug 加了 `_progToggle` 区分程序性开合，于是那句话**第一次真的执行**了：
深度思考一结束，`n.open = false`，整段推理折叠起来。用户的观感就是"过程没了"。

结论：**收起不该由程序替用户决定**。推理是用户要读的内容，1.0.13 起取消"结束自动收起"，
保持展开，由用户自己点。

**第二层（从 1.0.0 就有的设计缺陷）：思考块被折进「操作过程」。**

`collapseTurn()` 取「第一个 step 到最后一个 step」之间的所有子节点，而 `think-box`
也带 `.step` 类 —— 于是整轮结束时推理被一起搬进默认收起的 `.turn-log`。
即使第一层修好（框保持 open），它也已经不在 `.body` 里了，用户仍然看不到。

`isStep()` 同样把 think-box 算作"可折叠步骤"，所以运行中的「每 N 步折叠」
也会在长任务中途把思考块吃掉。

### 修法

1. `app.js`：去掉 `_progToggle`，恢复成"程序性展开不算用户操作"的原样，**并删掉
   『生成结束就收起』**——生成结束后保持展开。
2. `android-ui.js` `collapseTurn()`：只折叠**连续的工具调用**，思考块当分隔符：
   ```
   [思考框][工具][工具]   →   [思考框]  [操作过程 ▸ 2 步]
   ```
3. `android-ui.js` `isStep()`：只认 `.tool-box`。思考块不参与任何折叠。

### 验证

新增 `tools/test-think-fold.js`（20 个用例，接进 gradle `checkThinkFold`）：

| 组合 | 操作过程行 | 思考被折 | 外面可见的思考框 |
|---|---|---|---|
| 思考 + 2 工具 | 1 | 0 | 1 |
| 工具 + 思考 + 工具 | 0 | 0 | 1 |
| 思考 + 4 工具 | 1 | 0 | 1 |
| 思考 + 1 工具 | 0 | 0 | 1 |
| 两组工具被思考隔开 | 2 | 0 | 2 |
| 运行中 6 工具 + 思考 | 1 | 0 | 1 |

真浏览器（390×844，假后端流式吐思考 + 2 个工具调用）实测：

```json
"during": { "streaming": true, "open": true, "label": "思考中 · 677ms", "len": 30 }
"after":  { "thinkExists": true, "thinkInLog": false, "thinkOpen": true,
            "thinkLabel": "思考 · 2.4s",
            "thinkText": "我需要先确认当前屏幕上可点击的元素有哪些，再决定先点哪一个。",
            "turnLog": true, "turnLogSteps": 2, "turnLogOpen": false,
            "bodyDirectThink": 1 }
```

截图核对：思考框内文字完整可读 → 下面是「操作过程 ▸ 2 步」→ 再下面是回答正文。

### 顺带

`tools/` 的 DOM 测试需要 jsdom。`package.json` 声明了它（`npm test` 一次跑两个脚本），
`.gitignore` 排除了 `node_modules/`。确认过 jsdom **不进 APK**。

---

## 手机端三个交互问题（1.0.14）

### 1. 返回键按了没反应 / 直接退出

**原来的实现：**
```kotlin
override fun onBackPressed() {
    if (web.canGoBack()) web.goBack() else super.onBackPressed()
}
```

两个问题叠在一起：

- **`onBackPressed()` 在 Android 13+ 根本不会被调用。** `targetSdk 35` 下系统走的是
  `OnBackInvokedCallback`，重写 `onBackPressed()` 等于没写。所以返回键落到系统默认行为
  上，直接把 Activity 结束掉。
- **就算它被调用也没用。** 这是个单页应用，WebView 的 history 几乎是空的
  （`loadUrl` 一次，之后全靠 JS），`web.canGoBack()` 永远 false → 直接退出。

于是"打开设置 → 按返回想把设置关掉"变成了"整个应用退了"。

**修法：**

- 用 `onBackPressedDispatcher.addCallback()`（androidx.activity 1.6+，两条路径都覆盖）
  代替重写 `onBackPressed()`。
- 按下返回时**先问页面**：`evaluateJavascript("window.AaimBack()")`，页面关掉最上面一层
  并返回 `true`；返回 `false` 才执行默认行为（退回 history / 退出）。
- 默认行为里"退出"这一步自己 `finish()`，**不能调 `super.onBackPressed()`** ——
  AppCompatActivity 会转发回 dispatcher，而我们的 callback 是 enabled 的，会死循环。

页面侧 `initBackHandler()` 按"最临时 → 最稳固"排优先级：

```
附件菜单  →  顶栏下拉菜单  →  弹层（后打开的在上）  →  侧栏抽屉（仅窄屏）
```

⚠️ **抽屉只在 `max-width: 860px` 时算可关闭对象**：宽屏下侧栏是常驻一栏，
返回键去关它反而莫名其妙。这个细节被我自己的测试抓出来过一次
（jsdom 默认视口 1024px，测试里没模拟手机宽度，于是误判）。

### 2. 竖屏下对话记录没有关闭按钮

**为什么只有一个入口：** 顶栏那个 ☰ 的 `z-index` 是 20，而抽屉是 90 ——
抽屉一滑上来就把按钮盖住了，点不到。同时原来压暗的遮罩是
`#layout::after` + `pointer-events: none`（纯装饰），点空白也没反应。
结果只剩"从左往右滑"这一种关法，而那个手势本身还和系统返回手势打架。

**修法：**

- 抽屉顶部插一条「**对话记录**　　✕」，按钮 40×40（够手指点）。
- 遮罩换成真实元素 `#androidScrim`（`z-index: 85`，在抽屉 90 之下、顶栏 20 之上），
  点击即收起。伪元素遮罩用 `content: none` 退场，避免叠成两层更暗。
- 这两个元素只在窄屏显示（宽屏侧栏常驻，关不掉也不需要关）。

### 3. 任务跑完后计划面板关不掉

计划面板（输入框上方那块「计划 3/3 全部完成」）原来只有"展开/收起"，没有关闭。
任务一结束它就杵在那里，只能等下一轮 `planSet` 把它覆盖掉。

**修法：** 面板右上角加 ✕，并记住"这一版被关掉了"：

```js
androidPlanDismissed = androidPlanSig;   // 关掉时记下当前签名
```

`pollAndroidPlan()` 每秒拉一次 `/api/plan`，如果签名等于被关掉的那个就不再显示 ——
否则点完 ✕ 一秒后自己又蹦回来。计划内容一变（新任务/新步骤）签名就变，会自动重新出现。

实现细节：✕ 和 `.android-plan-head` **平级**，不能嵌在 button 里（`<button>` 里不能套
`<button>`）；head 的右内边距加到 34px，给 ✕ 让位。

### 验证

新增 `tools/test-mobile-ui.js`（29 个用例，接进 gradle `checkMobileUi`）：

- 返回键：空场景返回 false；开设置 → 关设置；两层弹层先关上层；抽屉；菜单优先于弹层
- 抽屉：✕ 存在 / 点它关闭 / 遮罩点击关闭 / ✕ 的点击不冒泡
- 计划面板：✕ 存在 / 点它隐藏 / **跨两轮轮询不弹回** / 新计划会重新显示

真浏览器（390×844，非 iframe）实测：

| 项 | 结果 |
|---|---|
| 计划 ✕ 可点（`elementFromPoint` 命中） | ✅ |
| 点后隐藏 | ✅ |
| 跨 2.3s（两轮轮询）仍隐藏 | ✅ |
| 抽屉「对话记录 ✕」尺寸 | 40×40，可点 |
| 遮罩 `.on` 随抽屉开合 | ✅ |

回归：Kotlin 199、`checkAndroidUi` 68、`checkThinkFold` 20、`checkMobileUi` 29，全绿；
`checkAndroidApi` 0 unaccepted。

---

## 任务列表（计划面板）渲染异常

### 症状

截图上任务列表的第 5 步（横屏时更明显）**文字被从中间横切**，只剩上半行；
看不出下面还有内容可以滚。横屏下整块面板还占掉了约一半屏幕。

### 根因

```css
.android-plan-body { max-height: 30vh; overflow-y: auto; }
```

`30vh` 在竖屏（760px）是 228px，在**横屏（432px）只剩 130px** —— 只够 4.5 行，
所以第 5 步被切一半。裁剪点由 `max-height` 决定、不看内容边界，必然切在字中间。
而手机上**没有滚动条**，用户看到截断只会觉得"渲染坏了"，不会想到"可以往下滑"。

### 修法（三条，都试过才定下来）

1. **max-height 收紧到 `min(34vh, 300px)`**。
   第一版我放到 46vh，结果面板占了 54% 屏幕，比原问题更糟 —— 退回到 34vh，
   真正要修的是"截断了没人知道还能滚"，不是"把面板撑到最大"。

2. **底部提示条 `↓ 还有 N 项`**，滚到底自动消失。
   这个元素的位置试了三版，前两版都是错的：
   - **sticky 伪元素**：浮在滚动内容上，直接压住第 8 步的文字；
   - **绝对定位在面板底部**：位置和 body 最后一行重合，同样盖住字；
   - **流式元素 + 放在滚动区外面**（最终）：`.android-plan-more` 是
     `.android-plan-body` 的**兄弟节点**，body 滚动时它不动，物理上不可能重叠。
     用 `getBoundingClientRect()` 验过：body 371..629、more 629..654，正好衔接。

3. **横屏默认收起**。
   实测 1016×516：展开的面板 168px + 输入框 76px = 244px，占 56% 屏幕。
   现在视口高度 < 620px 时默认只留标题行（38px），点一下展开。

### 验证

真浏览器实测（不是 jsdom，jsdom 没有布局引擎，量不出 clientHeight）：

| 场景 | 结果 |
|---|---|
| 竖屏 492×760，12 步 | body 258px，more 显示「↓ 还有 6 项」 |
| 滚到底 | more 隐藏，scrollable 移除 |
| 点标题收起 | 面板 296px → 38px，more 同步隐藏 |
| 横屏 1008×432 | 默认收起（38px），点开展开到 210px |
| more 与 body 重叠 | **false**（629 = 629，边界相接） |

新增 `test-mobile-ui.js` 里第 4 组用例（3 条）：渲染 12 步不崩、步数正确、带序号文案。
`npm test` 68 + 20 + 32 + 11 = 131 全绿，Kotlin 199 全绿，`checkAndroidApi` 0 unaccepted。

### 顺带说明

这张截图里还能看到两个**这次没动**的问题，需要单独确认才敢改：
1. 顶部有一行英文 `Update plan to done, then returnToChinai` —— 内部收尾指令泄漏到了界面；
2. 状态条停在「正在操作…（已耗时 90s）」而正文已经写完 —— 一轮的结束判定可能没清干净。
这两处都涉及"一轮怎么算结束"的核心逻辑，改动风险大，等确认现象再动。
