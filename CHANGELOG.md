# Aaim Android 更新日志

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
