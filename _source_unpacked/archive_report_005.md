# VideoStego 大阶段 16：SAF 目录树持久化恢复与传输安全闭环

## 本阶段整合修改

1. 新增 `SafDirectoryRecoveryJournal`，为 SAF 导入/导出中的每个目录节点建立独立持久化回执。目录创建前先写 intent，创建后记录目标身份；覆盖进程在创建前后被杀的窗口。
2. SAF 导入目录恢复使用本地目录 `fileKey` 验证目标身份，并记录源 SAF 目录可用的修改时间。重启后仅恢复源 URI、授权树、目标路径、目录身份均能对应的目录；未完成 intent 对应路径若已出现但没有创建回执，保留并阻止自动接管。
3. SAF 导出目录恢复记录源目录 canonical path、文件系统身份和修改时间，以及目标 SAF 文档 URI、文档 ID、父目录和名称。重启后通过授权树重新枚举父目录，确认目标 URI 仍是该父目录下的同名目录，避免把单文档包装器当作可枚举目录。
4. Worker 在重启后加载已验证的目录映射，再递归处理其内容；已完成文件由原有文件级回执逐字节验证并跳过，未完成文件继续复制。目录身份变化、授权失效、父目录枚举失败或目标不匹配时，保留现有内容并阻止重试。
5. 新建目录采用单层 `mkdir()`，避免递归创建意外父目录；每次创建后立即进入回滚登记，再写入 created 回执。
6. 成功提交时先清理目录级回执，最后清理文件级回执，降低恢复证据被提前清除造成重复导出的风险。
7. SAF 导出现在要求同时具备读与写持久化授权，因为导出完成必须重新读取目标内容进行字节校验。
8. 修复嵌套 SAF 目录存在性判断：通过 `UnifiedStorage.list(StorageRef.Document(parent, tree))` 枚举父目录，不再依赖 `DocumentFile.fromSingleUri` 的单文档包装器列出子项。
9. 新增 `SafDirectoryRecoveryPolicy`，将“可重建、可续接、必须阻止”的判断变成纯 Kotlin 策略，并添加 5 项 JUnit 回归用例。

## 验证结果

- `SafDirectoryRecoveryJournal.kt` + 策略：使用 Android/DocumentFile/Storage 轻量桩独立 Kotlin 编译通过。
- SAF 目录恢复执行桩：验证导入目录恢复、替换目录身份不匹配阻止、创建 intent 后进程中断且目录已出现时阻止接管、未创建目标可安全重试，以及导出目录 URI/父目录回执恢复；通过。
- 目录恢复策略 5 项独立断言：通过。
- `SafTransferWorker.kt`、目录恢复 Journal/Policy、遍历预算：使用 Android、WorkManager、协程及存储接口桩进行联合 Kotlin 编译，通过。该检查验证了修改后的 Worker 调用和类型关系，但不是 Android Gradle 工程编译。
- XML 资源重新解析：12 项通过。
- 累计源码 ZIP CRC 和完整解压检查：通过。
- 完整 Gradle/JUnit：未运行；当前环境仍无法取得 Gradle 9.6.1 Wrapper 分发包。
- Android SAF Provider 实机行为、强制结束后真机续接、vivo V2141A 安装验收：未验证。

## 安全边界

- 文件系统不能提供稳定 `fileKey` 的设备上，目录身份无法安全验证，本任务会停止恢复而不是猜测归属。
- SAF Provider 不提供可靠文档 ID、目录元数据或父目录枚举时，目录恢复会保守阻止，不会自动合并未知目录。
- intent 已持久化但目标目录创建后、created 回执写入前恰好进程被杀的极窄窗口，恢复无法证明目标归属，会保留并阻止自动接管。这是刻意的安全失败，不会误删用户目录。
- 本阶段不声称完整 Android 编译或设备验收通过。


### Kotlin 编译增量修复（Locale）
- `ArchiveVirtualBrowserDialog.kt` 增加 `java.util.Locale` 导入，修复 `Locale.ROOT` 三处未解析引用。
- 该改动仅补齐标准库导入，不改变归档浏览逻辑。
