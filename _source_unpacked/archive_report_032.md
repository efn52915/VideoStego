# 第六阶段：文件管理与隐写整合（2026-12-26）

## 本轮基线

唯一基线为 `FileManager_归档引擎整阶段审计与验收累计源码_20261226.zip` 内的完整 `filemgr_work` 工程。未另起项目，未替换既有文件管理器或隐写引擎。

## 本轮完成的整合修改

1. **统一 SAF 选择器入口**
   - 新增 `UnifiedPickerIntents`，统一生成多选/单选文档选择 Intent、目录读写授权 Intent，并统一提取单选 URI 与 ClipData 多选 URI（去重）。
   - 隐写载体选择、待藏文件选择、文件管理器系统选择器、目录授权和自定义背景图片选择均复用统一入口。
   - 全工程主源码中 `ACTION_OPEN_DOCUMENT` / `ACTION_OPEN_DOCUMENT_TREE` 的构造集中到该工具，避免不同模块的 flags、MIME 和多选配置逐渐分叉。

2. **修复 SAF 持久授权标志丢失**
   - 之前 MainActivity 的 SAF 多选结果先把 `Intent.flags` 截断为读/写权限位，导致 `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` 被提前丢弃。
   - `importSafUrisToCache` 因此无法判断 Provider 是否授予可持久权限，文档 URI 的持久授权登记可能失效。
   - 现在统一选择结果保留原始授予 flags；导入层再按实际授予位执行 `takePersistableUriPermission`，不再伪造或猜测授权。

3. **压缩包内部条目直接作为隐写待藏文件**
   - 在隐写模块通过文件管理器选择待藏文件时，浏览 ZIP、7Z、RAR、TAR 系列归档后，包内条目选择页新增“作为待藏文件”。
   - 支持选择单个文件或目录；目录选择沿用虚拟目录索引展开为最小条目集合。
   - 通过 `ArchiveStorageBridge` 调用原有格式专用解压器，输出到应用 `noBackupFilesDir/stego_archive_payloads/<UUID>`，再将实际文件路径回传隐写工作区。
   - ZIP 加密包复用 ZIP 密码提示；7Z/RAR 复用已输入密码；TAR 系列不引入无效密码参数。
   - 保留原有路径安全、条目校验、CRC/AES 认证、展开限制、取消与临时目录失败清理；拒绝符号链接输出。
   - 导入成功后返回原待藏文件选择流程，后续仍由原隐写队列负责持久任务和输出。

## 已有能力复核（本轮未重复实现）

- `UnifiedStorage` 已提供 Path/SAF Document 双存储引用、持久 URI 权限、流读写和目录枚举。
- `SeekableStorageFile` / `materializeSeekable` 已为随机访问引擎提供受控 SAF 暂存，不把 content URI 伪装为本地路径。
- `StorageStreamTransfer` 已提供有界内存复制、取消、长度检查和可选 SHA-256。
- `ArchiveStorageBridge` 已统一归档浏览/解压的存储边界。
- `FileManagerTaskResultNavigator` 已支持任务结果打开及 SAF 所在目录导航。

## 静态复核

- 主源码中系统文档/目录选择 Intent 的创建点已集中到 `UnifiedPickerIntents`。
- MainActivity 的 SAF 单选/多选结果均走统一 URI 去重提取；导入层保留实际授权 flags。
- 归档浏览器的新增回调为可选参数，普通浏览、预览、解压、编辑入口保持原行为。
- 已对修改文件执行 Kotlin 前端语法诊断扫描；未检出 `expecting`、`syntax error`、`unexpected tokens` 或 `unresolved label`。由于缺少 Android/项目完整 classpath，此扫描不构成 Android 模块编译结果。

## 尚待后续整合与验收

- 对新增“归档条目作为待藏文件”入口执行真实 ZIP/7Z/RAR/TAR 加密/未加密互操作和异常取消回归。
- 在 Android 设备验证 DocumentsUI 单选/多选、第三方 SAF Provider 持久授权、进程重启后重新读取。
- 对 4GB 归档条目导入进行空间预检、长任务后台化和内存/速度压力测试；当前入口使用 Activity 前台进度任务，尚不应宣称可在进程被系统杀死后自动恢复该导入步骤。
- 进一步统一系统选择器与内置文件管理器的选择状态/授权来源展示，并验证多任务并行时的 URI 权限生命周期。
- 执行完整 Android Debug 构建、单元测试和真机回归后，方可将本阶段标记为最终验收完成。
