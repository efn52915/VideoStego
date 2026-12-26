# 大阶段 20：隐藏队列持久化与多载体提交

## 修改范围
- `StegoWorkspaceQueueStore.kt`
  - 保存前拒绝重复任务、同一文件同时作为载体和载荷、符号链接输入。
  - 验证队列根目录及目标/临时/备份路径，拒绝不安全符号链接。
  - 主队列损坏时尝试读取已验证备份；备份有效则恢复，不再直接删除全部队列数据。
  - 恢复时按条目剔除源文件变化、重复组合和载体/载荷重叠项，保留其他有效任务。
- `StegoWorkspaceQueueStoreTest.kt`：新增备份恢复、重复任务拒绝、符号链接输入拒绝测试。
- `StegoWorkspaceExtractQueueStore.kt`：同步加入主记录损坏时的已验证备份恢复、符号链接路径保护。
- `StegoWorkspaceExtractQueueStoreTest.kt`：新增备份恢复与符号链接输入拒绝测试。
- `StegoWorkspaceQueuePolicyTest.kt`：新增多载体 1:1 配对、数量歧义整体拒绝、重复组合跳过测试。
- 更新 changelog 与结论。

## 隐藏引擎调用链核对
- `ForegroundStegoTaskProcessor`、`StegoVstEmbedWorker`、`StegoVstEngine`、`ZipCarrierEmbedEngine`、`Mp4CarrierEngine` 中的新任务路径均使用 SGCM0004 直写。
- SGCM0003 相关预加密输入分支仍保留作兼容入口，不作为当前新任务默认路径。
- SGCM0004 配置按 ART 最大堆与 CPU 核数限制分块大小和并发数；现有测试覆盖配置边界。

## 验证
- 独立 Kotlin 隐藏/提取队列存储 smoke harness：通过（正常保存恢复、损坏主记录从备份恢复、重复任务拒绝、符号链接拒绝）。
- 独立 Kotlin 多载体策略 smoke harness：通过（1:1 配对、歧义数量拒绝、重复组合跳过）。
- 对应 JUnit 测试源码新增 8 项，尚未通过 Android Gradle/JUnit 运行器执行。
- 完整 WorkManager 长时间后台执行、系统回收恢复、真实大文件热负载和 vivo V2141A 真机验证：尚未完成。
