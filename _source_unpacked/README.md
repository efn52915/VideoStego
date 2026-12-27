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

Gradle Wrapper 版本见 `gradle/wrapper/gradle-wrapper.properties`。GitHub Actions 会在每次源码更新后执行 ARM64 原生引擎检查、Debug APK 构建、JVM 单元测试和 Android Lint，并生成源码、APK 与测试报告产物。请以对应提交的最新成功流水线产物为准；云端构建不等于真机验收。

## 统一维护范围

归档引擎、文件管理器、媒体查看、诊断中心、设置与性能治理均属于同一累计工作包。相关修改统一审查和整合，不按模块分批交付；只有完整源码、统一测试和交付记录准备好后才生成最终整包。任何未完成的构建、互操作或真机验证均明确标注。总阶段检查记录见 `全项目总阶段验收记录_20261228.md`。

## 工程结构

- `app/src/main/`：Android 应用源码、资源和 Manifest。
- `app/src/test/`：JVM 单元测试。
- `gradle/`、`gradlew`、Gradle 配置：构建系统。
- `UPGRADE_NOTES_20261226.md`：本次三大整阶段的累计修改与验证记录。

### Security and privacy

- 隐私保险箱文件使用 Android Keystore 管理的 AES-256-GCM 密钥加密保存；旧版明文保险箱文件会在打开时逐个迁移，并校验迁移前后的 SHA-256。
- 应用 PIN 使用 PBKDF2-HMAC-SHA256 加盐保存；旧版 SHA-256 PIN 在验证成功后自动升级。
- 文件覆写删除只属于应用层尽力处理；闪存、文件系统快照和底层存储可能保留旧数据，不能保证彻底不可恢复。

### Native 7-Zip process isolation

The bundled native 7-Zip library currently targets ARM64 (`arm64-v8a`) only. The ARM64 native 7-Zip engine is loaded only by the non-exported `:sevenzip` service process. The app process communicates with it through a bounded Messenger IPC request channel that forwards progress and cancellation. This isolates the native engine's process-wide working-directory and signal-handler changes from file-manager, media, and UI threads. If the native library is unavailable or a non-solid native attempt fails, eligible operations fall back to the Commons Compress implementation; solid mode remains explicitly limited to the supported native LZMA2 path. Native compression level is controlled by the `sevenz_compression_level` preference (0–9).
