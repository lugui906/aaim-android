# Aaim Android 更新日志

## 1.1.07

- 明确提示 4sAPI 中转站不返回深度思考（实测 reasoning_tokens=0），设置页给出说明与切换建议；对话与工具不受影响。


## 1.1.06

- 中转站自动重试计数按成功清零：只要有一次正常模型响应，立即清零网络与额度不足重试计数，长任务中不会累计耗尽 5 次重试额度。


## 1.1.05

- 非 DeepSeek 接口额度不足时持续重试 5 次（1–3 秒退避），与桌面 1.4.95 同步。


## 1.1.04

- **原生适配 4sAPI 中转站**：Recognize 4sAPI（4sapi.org），GPT-6/GPT-5/o 系列带工具直接走 `/v1/responses`（不再先触发一次 400）；余额查询返回清晰说明、不启用余额停止线。


## 1.1.03

- **余额不足时非 DeepSeek 接口仍继续发送**：非 DeepSeek 中转站返回额度 / 余额不足时自动再发送一次，避免中转站误报拦截；余额停止线仅对 DeepSeek 官方接口生效，设置页已注明。


## 1.1.02

- **修复中转站 `/v1/chat/completions` 拒绝 `reasoning_effort` + tools**：按接口提示自动切换到 `/v1/responses` 流式接口重试，保留工具与推理能力；与桌面 1.4.91 同步。


## 1.1.01

- Web 图标同步为裁字标后的线稿 A（浅色界面版）；桌面端已支持深色/浅色自动切换两版任务栏图标，Android 启动器仍为蓝色渐变版。


## 1.1.00

- 同步全平台裁字标后的新版 Web 图标（favicon / PWA）；Android 启动器图标仍保持蓝色渐变版（Android 无系统任务栏，桌面端支持两版实时切换）。


## 1.0.99

- **启用新图标**：统一替换为 `/home/l/aaim-icons/aaim.svg` 生成的满幅圆角蓝色渐变 A + 箭头启动图标（mdpi / hdpi / xhdpi / xxhdpi / xxxhdpi），并同步更新 Web 图标资源。


## 1.0.98

- **修复 OpenAI / 中转站返回 HTML 导致的「Unexpected character ('<')」执行失败**：base_url 漏写 `/v1` 命中中转站网页首页时，不再重复同步兜底报错；首次自动补 `/v1` 持久化并重试，若仍失败显示可读排查建议（检查 Key / 模型名 / 登录或风控页）。


## 1.0.97

- **新增生图（AI 文生图）支持**：
  - 新工具 `generateImage`：Agent 可直接根据提示词生成图片（`prompt`、可选 `size` / `model`），生成后自动保存本地并返回路径，工具卡片内直接显示生成图片，回答消息中也支持图片预览。
  - 兼容 OpenAI Images API：`POST {base}/v1/images/generations`，支持 `b64_json` 与 `url` 两种返回格式；地址/Key 可独立配置，留空时沿用当前模型配置。
  - 设置 → 接口与密钥新增「生图 API（文生图）」：可配置生图接口地址、生图 API Key、生图模型（如 `gpt-image-1` / `dall-e-3` / `flux` / `qwen-image`）和默认尺寸，支持清除生图 Key。
  - 新增「测试生图」区域：输入提示词即可在设置页直接生成并预览图片。
  - 生成图片保存到应用图片目录 `generated/`，并在 Android 10+ 自动写入系统相册 `Pictures/Aaim`。
  - 新增接口 `POST /api/image/generate`，配置项 `image_gen_base` / `image_gen_key` / `image_gen_model` / `image_gen_size`。
  - 生图设置支持中/英/日/法/西多语言。


## 1.0.96

- **修复余额查询等功能显示 404 not found**：补齐 Android 后端与桌面前端对齐的接口：`GET /api/quota`（DeepSeek / Moonshot / OpenRouter / OpenAI 余额与额度解析，查不到时返回可读说明）、`/api/autostart`（明确提示 Android 不支持开机自启）、`/api/logs`、`/api/logs/clear`、`/api/logs/client`、`/api/file`（聊天图片/截图本地文件读取）、`/api/pick-files`（自动回退文件选择上传）、`/api/shutdown`、`/api/ui/hello`、`/api/ui/bye`、`/api/window/minimize`、`/api/window/restore`。
- **新版设置中心设计**：改为桌面同款的左侧分类导航 + 右侧单页布局（常用 / 模型 / 接口与密钥 / 外观 / 成本控制 / 插件 / 权限与设备），顶部搜索支持跨分类检索；「常用」提供界面语言与一键跳转卡片；手机竖屏下导航自动转为顶部横向滚动，全屏显示。
- 修复每个功能模型分区标题的多语言 key 冲突（`feat.models`）。


## 1.0.95

- **修复设置中心无法切换标签页**：Android 设置页恢复为适配本机 `#settingsTabs` + `setTabModel/Api/Look/Lab/Plugins` 面板的切换逻辑（此前同步进桌面版设置中心代码引用了不存在的 `SETTINGS_PAGES`/`#settingsContent`，点击标签页直接抛错）。设置搜索也改为在 Android 面板内生效。

## 1.0.94

对齐桌面端最新 10 项改动：

- **多语言界面**：内置中 / 英 / 日 / 法 / 西 5 种语言（`i18n.js`），设置 → 模型可切换界面语言；只替换纯文本节点，设置中心开关滑块不再被多语言刷新破坏。
- **图片附件只显示图片**：用户消息里的图片路径/文件名说明在界面隐藏，直接渲染图片；输入框附件栏图片只显示缩略图 + 删除按钮。
- **去掉操作过程右侧统计**：折叠行不再显示工具/思考/时长小字统计，用量统一在回答下方胶囊中展示。
- **界面显示完整工具结果**：工具输出完整渲染，不截断。
- **任务状态协议与隐藏**：向模型注入 `AIM_TASK_DONE` / `AIM_TASK_PENDING` 协议，界面渲染时自动隐藏标记行。
- **每功能独立模型**：BetterChat、摘要、记忆、标题、推荐、子 Agent、自动化 7 项可分别指定模型（留空跟随主模型，共用当前接口地址与 Key）。
- **BetterChat 通用厂商 + 删除思考纪律提示词**：非 DeepSeek 模型自动走 OpenAI 兼容 `/chat/completions`（含图片多模态、可选独立搜索资料注入），并移除「推理纪律」「深度思考模式」提示词。
- **独立工具 API 设置面板**：设置 → 接口与密钥可配置联网方式（API / 本机）、搜索 API 风格（DeepSeek / Qwen / 自定义）、工具 API 地址与 Key（留空沿用模型配置），支持清除工具 Key。
- **无限模式 + 责任声明**：模型页新增无限模式开关，必须先点击同意责任声明；后端 `POST /api/unlimited/consent` 记录同意时间，开启后 Agent 服从用户全部请求并放宽 LoopGuard 拦截，顶部显示红色徽标。
- **DeepSeek 图片搜索 `imageSearch`**：支持 `text_to_image` / `image_to_image`、base64 本地图片或 URL、region 区域与返回条数，作为新工具供 Agent 调用。
- **GPT / OpenAI 推理模型默认思考**：GPT-5 / o1 / o3 / o4 系列自动开启 `reasoning_effort=medium` 与 `returnThinking`，流式思考内容正常显示。

## 1.0.93

- 上一版本基线。
