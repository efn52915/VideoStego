# 大阶段 19：归档发布事务与崩溃恢复

## 修改范围
- `ArchiveExtractionPublisher.kt`：重写为带持久化 journal 的发布器。
- `ArchiveTaskForegroundService.kt`：重新执行带父目录发布的任务前，先恢复目标目录遗留事务。
- `ArchiveExtractionPublisherTest.kt`：增加 3 项 JUnit 回归测试。
- 更新 `DEEP_REPAIR_CHANGELOG_20261225.md` 与 `CONCLUSION.md`。

## 安全行为
1. 发布前验证目标目录、暂存目录、顶层条目路径与符号链接。
2. 每个输出在移动前写入事务意图（源名、目标名、长度、SHA-256），日志通过临时文件原子替换并 fsync。
3. 逐项移动后持久化检查点；全部移动后先提交 `committed`，再清理暂存目录和日志。
4. `publishing` 状态崩溃时，仅回滚暂存源已不存在、目标仍位于目标目录且内容指纹匹配的输出；源仍存在时不删除同名目标，避免误删并发创建的文件。
5. `committed` 状态恢复只清理残留暂存目录和日志，绝不删除已发布结果。
6. 同一目标目录使用文件锁串行化发布与恢复；目标重名采用编号，不覆盖既有文件。

## 验证
- `kotlinc ArchiveExtractionPublisher.kt`：通过。
- 独立 Kotlin smoke harness：通过，覆盖重名文件保留、目录递归发布、发布中断回滚、已提交输出保护。
- JUnit 测试源码新增 3 项，尚未通过 Android Gradle/JUnit 运行器执行。
- 完整 Android Gradle 构建、APK 安装及 vivo V2141A 真机验证：尚未完成。

## 边界
本阶段完成的是“文件系统暂存目录到目标目录”的发布事务保护，不等同于 ZIP/7Z/RAR/TAR 各引擎内部全部故障路径均已真机验证。后续大阶段继续覆盖队列、隐藏引擎、授权兼容与全量回归。
