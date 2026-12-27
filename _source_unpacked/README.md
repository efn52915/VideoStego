# 隐匿文件管家 Android 工程

本工程用于持续升级「隐匿文件管家」Android 文件管理器。以当前完整源码为基础继续整合，不另起项目；保留原有应用标识、图标、资源和已运行功能。

- Android namespace / applicationId：`com.example.videostego`（为保持既有安装升级兼容而保留，不代表产品名称）。
- 最低 Android 版本：Android 10（API 29）；目标 API 34；编译 API 36。
- 主要能力：本地文件浏览、复制/移动/删除/重命名、多选批量操作、缩略图与预览、后台文件任务、ZIP/7Z/TAR 系列创建与解压、RAR 浏览与解压；文件管理器与隐写工作区共用 SAF 选择器和存储边界，支持将压缩包内选中条目直接导入为待藏文件。
- RAR 功能边界：只支持浏览、预览、完整性检查和解压，不提供 RAR 创建。

## 构建

1. 在 Android Studio 或 AndroidIDE 中打开本目录。
2. 等待 Gradle Sync 完成。
3. 运行 `:app:assembleDebug` 构建调试 APK。
4. 运行 `:app:testDebugUnitTest` 执行 JVM 单元测试。

Gradle Wrapper 版本见 `gradle/wrapper/gradle-wrapper.properties`。本轮交付环境没有可用的 Gradle 9.6.1 分发包和完整 Android SDK，因此源码包不附带 APK，也不能宣称 Android 全模块构建或真机验收通过。实际执行过的独立 Kotlin/JVM 冒烟测试及其边界记录在 `UPGRADE_NOTES_20261226.md`。

## 统一维护范围

归档引擎、文件管理器、媒体查看、诊断中心、设置与性能治理均属于同一累计工作包。相关修改统一审查和整合，不按模块分批交付；只有完整源码、统一测试和交付记录准备好后才生成最终整包。任何未完成的构建、互操作或真机验证均明确标注。

## 工程结构

- `app/src/main/`：Android 应用源码、资源和 Manifest。
- `app/src/test/`：JVM 单元测试。
- `gradle/`、`gradlew`、Gradle 配置：构建系统。
- `UPGRADE_NOTES_20261226.md`：本次三大整阶段的累计修改与验证记录。

### Native 7-Zip process isolation

The bundled native 7-Zip library currently targets ARM64 (`arm64-v8a`) only. The ARM64 native 7-Zip engine is loaded only by the non-exported `:sevenzip` service process. The app process communicates with it through a bounded Messenger IPC request channel that forwards progress and cancellation. This isolates the native engine's process-wide working-directory and signal-handler changes from file-manager, media, and UI threads. If the native library is unavailable or a non-solid native attempt fails, eligible operations fall back to the Commons Compress implementation; solid mode remains explicitly limited to the supported native LZMA2 path. Native compression level is controlled by the `sevenz_compression_level` preference (0–9).
