# 本次整阶段修改说明

本目录源码基于 `VideoStego_Working.zip` 整合，覆盖统一设置、普通归档批量队列与性能日志、播放器体验、视频元数据、文件属性，以及普通大文件拆分/合并。

完整功能清单、测试情况与未解决限制见 `整阶段交付说明_2026-12-25.md`。

本源码包不包含隐蔽载荷封装、隐写或伪装功能的新增或优化。Android Gradle 构建因当前环境缺少 Gradle 9.6.1 分发包和 Android SDK 未能完成；请勿视为已验证 APK。

## 2026-12-26 Aether Kotlin 编译错误修复

针对 Stage3 在 Aether `:app:compileDebugKotlin` 输出的错误进行了源码修复：
- 将 TAR 完整性测试的进度回调改为显式 `onProgress` 命名参数，避免 Kotlin 将尾随 lambda 绑定到末尾的 `format: String?` 参数。
- 对嵌套异步回调中的 Activity 引用改为显式捕获，消除无法解析的 `this@...` 标签。
- 为 `FmDialogFactory` 增加 AndroidX `AlertDialog` 重载，避免与平台 `android.app.AlertDialog` 混用。
- 媒体信息加载对话框改为先 `show()` 再应用主题，避免将 `Unit` 当作 Dialog。
- 为旧版 WorkManager 中持久化的 GZIP/BZIP2/XZ/RAR 解压请求增加兼容调度，统一复用 `ArchiveTaskExecutor` 的格式识别、解压与安全发布逻辑；RAR 仅保留解压。

验证边界：源码已按报错位置修正并完成 ZIP 输入/输出完整性检查；本容器尝试执行 `./gradlew :app:compileDebugKotlin --no-daemon --offline`，但 Wrapper 仍需下载 Gradle 9.6.1，当前网络无法解析 `services.gradle.org`，因此无法在本环境完成 Gradle 编译。请在 Aether 重新编译，若出现后续错误需以新日志继续处理。
