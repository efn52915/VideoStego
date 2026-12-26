# VideoStego 大阶段 18 整合与验证报告

## 修改内容

1. 调整 `ui/fm/ArchiveBrowseSession.kt` 的路径索引校验，与解压侧 `ZipSelectionPolicy.EntryPathGuard` 的大小写冲突规则保持一致。
2. 对文件/目录同路径冲突、重复文件和重复显式目录执行大小写规范键检查，避免浏览结果与实际提取规则不一致。
3. 隐式目录按原始路径大小写分别索引，确保 `Media/a.jpg` 与 `media/b.jpg` 在大小写敏感文件系统上仍能分别进入。
4. 先验证祖先路径，再写入虚拟目录索引；被拒绝的条目不会留下错误的目录节点。
5. 新增 `ArchiveBrowseSessionPathConflictTest.kt`，覆盖四类冲突和导航行为。

## 验证

- `ZipSelectionPolicy.kt` + `ArchiveBrowseSession.kt` + 独立 harness 使用 kotlinc 编译：通过。
- Smoke assertions：5 组通过（共享隐式目录、大小写不同隐式目录导航、文件作为父路径冲突、文件/目录冲突、重复大小写文件/显式目录）。
- 完整 Gradle/JUnit、Android APK、超大归档设备端浏览：未验证。

## 限制

本阶段仅修正归档虚拟目录索引的一致性，不改变归档原始文件名，不会重命名压缩包内部条目，也不代表完整 Android 工程已构建成功。
