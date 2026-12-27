# 测试（中文 | [English](TESTING.en.md)）

```bash
./gradlew test          # 全部 JVM 单元测试（21 组）
./gradlew testDebugUnitTest
```
覆盖：工具 schema 安全、上下文裁剪、历史存储、Web 资源、图片处理、调度时间、设备截图等。
修改 `app/web-android/` 后可用 `node tools/test-android-ui.js` / `tools/check-web-assets.py` 校验前端资源。
