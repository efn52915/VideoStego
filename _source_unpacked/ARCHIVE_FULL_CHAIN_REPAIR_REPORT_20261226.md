# 归档全链路修复与统一验证报告（2026-12-26）

## 1. 基线与边界

- 本次实际上传并使用的唯一基线：`FileManager_第十二阶段实时性能监控与负载状态面板累计源码_20261226.zip`
- 原始 ZIP：517 个条目；`zipfile.testzip()` 检查无损坏条目。
- 原始文件 SHA-256：`1a64e410651a76517c377542a9470ebc8d96a30be9637ab899ccedb9c5908146`
- 保留原项目目录、`applicationId` / namespace（`com.example.videostego`）、Manifest 中的应用图标及既有文件管理、归档、后台任务、性能监控、播放器和设置模块。本轮没有新建替代项目、移除模块或修改 Manifest / 包名 / 图标。
- 本报告区分源码静态审查、组件冒烟执行、Gradle 构建和真机验收；它们不互相替代。

## 2. 本轮实际修改

### 2.1 非 ZIP 解压进度

- `SevenZipArchiveExtractor.kt`：进度回调改为累计顺序解码已消费字节（包括选择性解压时必须跳过的前置条目），`Result.bytesWritten` 仍只代表实际写入目标的数据量。
- `TarArchiveExtractor.kt`：进度回调改为累计 TAR 解码流已扫描字节（包括未选中条目），结果中的 `bytesWritten` 仍只代表实际提取数据量。
- `ArchiveTaskExecutor.kt`：7Z/RAR/TAR 的未知总量进度详情显示已处理容量，继续使用不确定进度，不虚构总量或百分比。
- `FileManagerActivity.kt`：总量未知但已读取到数据时，任务进度面板现在显示已处理容量和速度，不再始终只显示“正在准备 / 扫描”。

### 2.2 归档读取零字节回退与取消

- `ArchiveReadPipeline.kt`：增加通用 `readChunk`。当非空批量读取返回 0 时回退到单字节读取，确保循环推进或到达 EOF；read-ahead 生产线程使用该方法。
- `SevenZipArchiveExtractor.kt`、`SevenZipIntegrityTester.kt`：小条目解压和完整性扫描加入零字节读取回退。
- `TarArchiveExtractor.kt`、`TarIntegrityTester.kt`：小条目读取以及完整性扫描、外层压缩流尾部 drain 加入零字节读取回退。
- 保留原有有界 read-ahead、底层归档流关闭、限时 join 和中断状态恢复逻辑。

### 2.3 密码副本清理

- `ArchiveStorageBridge.extractToDirectory()` 增加统一 `finally`，清理桥接层所持有的密码副本，覆盖格式识别失败、TAR 密码不支持等在具体引擎接管前就退出的分支。
- 调用链静态复核：前台执行器给桥接层传独立密码副本；持久化 ZIP / 7Z Worker 的解密密码由任务层 finally 清理；持久化密码载荷以 Keystore 加密形式进入 WorkManager 数据，不以明文保存。
- 此项是密码缓冲区生命周期加固，不代表已经定位或修复设备端 ZIP `Wrong Password` 的根因。

### 2.4 新增回归测试源码

- `ArchiveReadPipelineTest.kt`：加入批量读取返回 0 时仍能完成并保持字节一致的用例。
- `SevenZipArchiveCreatorTest.kt`：加入选择性解压时，跳过条目仍计入顺序解码进度、但不计入结果写入量的用例。
- `TarArchiveExtractorTest.kt`：加入对应 TAR 选择性解压进度用例。
- `Zip4jArchiveCreatorTest.kt`：加入 UI 加密模式 1/2/3（ZipCrypto、AES-128、AES-256）中文文件名创建、正确密码读取、错误密码拒绝的回归用例。
- 上述 JUnit 测试源码已加入，但由于 Gradle Wrapper 不可用，本轮没有运行 JUnit 测试；不能将这些用例写成“测试通过”。

### 2.5 与原始基线逐文件比较

本次对原始 ZIP 内的全部 470 个非目录文件逐一比对：没有缺失原始文件，实际内容变化共 12 个文件；其余 458 个文件保持原样。变更文件为：

- `app/src/main/java/com/example/videostego/ArchiveTaskExecutor.kt`
- `app/src/main/java/com/example/videostego/FileManagerActivity.kt`
- `app/src/main/java/com/example/videostego/archive/ArchiveReadPipeline.kt`
- `app/src/main/java/com/example/videostego/archive/ArchiveStorageBridge.kt`
- `app/src/main/java/com/example/videostego/archive/SevenZipArchiveExtractor.kt`
- `app/src/main/java/com/example/videostego/archive/SevenZipIntegrityTester.kt`
- `app/src/main/java/com/example/videostego/archive/TarArchiveExtractor.kt`
- `app/src/main/java/com/example/videostego/archive/TarIntegrityTester.kt`
- `app/src/test/java/com/example/videostego/archive/ArchiveReadPipelineTest.kt`
- `app/src/test/java/com/example/videostego/archive/SevenZipArchiveCreatorTest.kt`
- `app/src/test/java/com/example/videostego/archive/TarArchiveExtractorTest.kt`
- `app/src/test/java/com/example/videostego/archive/Zip4jArchiveCreatorTest.kt`

此外新增本报告文件；没有删除基线中的文件或目录。

## 3. 已做的源码审查结论

- ZIP 创建器现有加密模式映射为：1=ZipCrypto、2=AES-128、3=AES-256；现有创建后中央目录检查和密码自检保留。密码自检只验证加密条目/密码初始化，不等于完整负载 CRC 或全量完整性测试；完整测试仍是独立操作。
- ZIP 创建后的结构检查、密码自检和完整负载验证被区分；本轮没有再增加默认的多 GB 重复解压。
- TAR 创建参数在基线中已经是 GZIP `NO_COMPRESSION`、BZIP2 block size 1、XZ preset 0；本轮未重复调低已有参数，也未声称高度压缩视频再次压缩一定有收益。
- 已检查归档创建界面，没有发现密码二次确认/重复密码字段或对应确认逻辑；未修改应用锁自己的密码确认流程。
- 现有密码显示按钮、显示/隐藏切换和光标恢复代码予以保留；未在没有真机布局证据时重复增加按钮。
- `ArchiveDirectQueueStore` 使用持久化状态记录，并通过同步 `claimQueued` 将 `queued` 原子变更为 `running`，以避免 Service 与恢复 Worker 双重领取；现有终态状态、任务恢复与取消保护逻辑保留。本轮没有获得进程强杀/设备重启验证条件。
- ZIP Wrong Password：历史记录里有一次 4GB ZIP 创建后解压报告 Wrong Password。当前源码审查没有足够证据确定唯一根因；本轮加了三种加密模式的回归测试源码，但测试未运行，故该问题仍标记为**未证实解决**。

## 4. 本轮实际执行的验证

| 项目 | 结果 | 说明 |
|---|---|---|
| 原始 ZIP 完整性 | 通过 | 517 个条目，`testzip()` 未发现损坏条目 |
| `ArchiveReadPipeline.kt` 独立编译 | 通过 | 使用本机 Kotlin 1.9.0 / JRE 21 独立编译 |
| 读取管线冒烟测试 | 通过 | 实际执行：批量读取返回 0 回退、SHA-256 字节一致、取消中断传播 |
| 改动归档源码语法诊断 | 未发现语法解析错误 | Kotlin 编译器分析 6 个归档文件时因缺 Android / Commons Compress 等依赖而非零退出；日志未检出 `expecting`、`unexpected tokens`、未闭合括号等语法诊断。这不是完整模块编译 |
| 全部大型改动源文件解析 | 超时 | 包含 `FileManagerActivity.kt` 的独立 Kotlin 编译进程在 120 秒限制内超时，不记作通过 |
| 资源引用静态扫描 | 通过（扫描范围内） | 简单资源引用扫描未找到缺失资源引用；不是 AAPT 资源链接 |
| Manifest 组件检查 | 通过（静态） | 11 个应用组件声明、4 个 Activity；没有重复声明或缺失的直接应用源码类 |
| 合并冲突标记扫描 | 通过（扫描范围内） | 主源码与测试源码没有发现 Git 合并冲突标记 |
| 归档密码二次确认搜索 | 未发现 | 在 `com.example.videostego` 全部 Kotlin / Java 源码中未发现相关确认字段/关键逻辑 |
| ZIP 三种加密端到端 JUnit | 未运行 | 新增回归测试源码，但 Gradle 无法启动 |
| 7Z / TAR JUnit | 未运行 | Gradle 无法启动 |
| Android Debug 构建 | 未执行完成 | `bash ./gradlew --offline assembleDebug --no-daemon` 在 Wrapper 下载 Gradle 9.6.1 时失败，异常为 `UnknownHostException: services.gradle.org`；项目编译未开始 |
| Android 单元测试 | 未执行 | `bash ./gradlew --offline testDebugUnitTest --no-daemon` 同样在下载 Gradle 9.6.1 时失败，项目测试未开始 |
| 真机 UI / 后台恢复 | 未验证 | 当前没有 Android 设备会话或可用 SDK/ADB 验收环境 |
| 4GB 压力测试 | 未执行 | 未在本轮实际创建/解压 4GB 文件，故无本轮耗时、吞吐量、峰值内存或哈希数据 |

### 构建阻断的实际环境证据

- `gradle/wrapper/gradle-wrapper.properties` 指定 Gradle `9.6.1`。
- 本机没有可直接执行的 `gradle` 命令；Wrapper 缓存中没有可用的 Gradle 9.6.1 发行包。
- `ANDROID_HOME` / `ANDROID_SDK_ROOT` 未设置，搜索也未找到可用 `android.jar`。
- 因此 Android Debug 构建、AAPT 资源链接、D8/R8、APK 安装和真机测试均不能宣称通过。

## 5. 4GB 性能记录：历史数据，不是本轮实测

以下数值来自基线包内 2026-12-26 的用户设备反馈记录，仅作为历史参考，不代表本轮改动后的性能：

| 格式 | 历史记录 | 本轮状态 |
|---|---|---|
| TAR | 创建 23 秒；解压 30 秒 | 未复测 |
| TAR.GZ | 创建 2 分 23 秒；解压 32 秒 | 未复测 |
| TAR.BZ2 | 运行 1 分 20 秒时记录到 188 MB，未完成 | 未复测 |
| TAR.XZ | 运行 1 分 11 秒时记录到 156 MB，未完成 | 未复测 |
| ZIP | 创建约 45 秒；随后解压报告 `Wrong Password` | 未复测，根因未证实 |
| 7Z | 创建约 21 秒；解压等待超过 2 分钟未完成 | 未复测 |

本轮 4GB 性能数据：**未测得**。没有可报告的本轮 GB/s、MB/s、最大内存或 SHA-256 完整性结果。

## 6. 尚未完成 / 必须保持未验证的项目

1. 运行新增及既有 JUnit 测试：需要可用 Gradle 9.6.1 发行版、依赖缓存和 Android Gradle Plugin 9.3.1 依赖。
2. 完整 Android Debug 构建：需要完整 Android SDK 36 / Build Tools、Gradle 与依赖仓库。
3. ZIP ZipCrypto / AES-128 / AES-256 真实创建、密码自检、错误密码、空密码、分卷及跨工具兼容性。
4. ZIP `Wrong Password` 设备端根因定位与闭环：需要同版本 APK 重现并保留不含明文密码的诊断记录。
5. 7Z 密码、固实归档、中文目录、多文件、分卷、选择性解压、取消和资源关闭的设备回归。
6. TAR / TAR.GZ / TAR.BZ2 / TAR.XZ 创建与解压实际格式兼容性、尾部完整性验证和大文件回归。
7. 4GB 视频端到端：记录创建与解压耗时、归档大小、SHA-256、平均吞吐量、峰值内存和温度/降频情况。
8. 前台执行、应用退出、进程被杀、设备重启、恢复 Worker 和 Service 的真实任务恢复测试。
9. 真机密码眼睛按钮在各主题、不同屏幕密度和键盘状态下的可见性与可点击性。

## 7. 最终结论

本轮实际落地的是非 ZIP 顺序解压进度修复、零字节读取防停滞、TAR 完整性读取回退、桥接层密码副本清理，以及相应回归测试源码。读取管线独立编译和冒烟执行通过，部分静态检查通过。

**本轮没有完成 Android Debug 构建、JUnit 全量测试、真机验收或 4GB 性能复测；ZIP Wrong Password 也不能宣称已经解决。** 最终 ZIP 仅表示累计源码和报告已打包，不表示 APK 已成功构建或归档功能已经通过设备验收。
