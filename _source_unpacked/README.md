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

## 三个整阶段

1. **归档引擎与数据可靠性**：归档创建/解压、密码、分卷、源文件校验、临时文件发布、取消与异常清理。
2. **交互与视觉全面升级**：多选快捷入口、主题分类、系统深浅色适配、弹窗一致性、任务中心和顶部信息面板。
3. **性能治理与完整回归**：目录扫描、排序与缓存、缩略图/内存压力、后台任务恢复、生命周期资源释放和发布前验证。

每个整阶段在同一累计源码上继续修改，完成后交付一次完整源码 ZIP；不交付零散补丁包。任何未完成的构建、互操作或真机验证均明确标注。

## 工程结构

- `app/src/main/`：Android 应用源码、资源和 Manifest。
- `app/src/test/`：JVM 单元测试。
- `gradle/`、`gradlew`、Gradle 配置：构建系统。
- `UPGRADE_NOTES_20261226.md`：本次三大整阶段的累计修改与验证记录。
