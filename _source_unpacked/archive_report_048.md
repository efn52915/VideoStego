# FileManager 归档高速引擎整阶段执行记录

## 基线与范围

- 唯一基线：`归档整阶段源码.zip`（本轮开始时的完整累计源码）。
- 本轮直接在原 Android 项目上修改，没有新建项目，没有替换包名、图标、Manifest、依赖或模块。
- 基线共 474 个文件。本轮修改 8 个现有文件，未删除文件、未新增替代工程文件。
- 应用包名保持 `com.example.videostego`。

## 实际源码修改

1. `app/src/main/java/com/example/videostego/archive/Zip4jArchiveCreator.kt`
   - 同步写 ZIP 的路径改为所有普通条目复用同一个延迟分配的读取缓冲区。原来每个小文件条目都会单独分配并清零一块 4–8 MiB 缓冲区，大量小文件时会产生明显的分配/GC 压力；现在整个归档任务结束、失败或取消时统一清零。
   - 同步读取路径统一使用 `ArchiveReadPipeline.readChunk`，对批量读取返回 0 的流回退为单字节读取，避免无进展循环。
   - 调整说明注释，明确 STORE 只在用户显式选择快速存储模式时使用。

2. `app/src/main/java/com/example/videostego/archive/ArchiveTurboPolicy.kt`
   - 文件类型识别只用于媒体分类/缓冲区策略，不再替用户改变压缩方法。
   - STORE 决策明确由“是否启用压缩”这个用户选项决定；不会因为 MP4、图片或已有归档扩展名而静默覆盖用户选择。
   - 将 WAV 从“默认已压缩”分类中移除，避免把常见 PCM WAV 错当成已压缩格式。

3. `app/src/main/java/com/example/videostego/archive/SevenZipArchiveCreator.kt`
   - 7Z 每个条目使用用户选定的 `SevenZMethod`，不再按文件扩展名自动把 LZMA/LZMA2 改成 COPY。
   - 直接读取路径复用 `ArchiveReadPipeline.readChunk`，处理批量读取返回 0 的情况。

4. `app/src/main/java/com/example/videostego/archive/SevenZipMultiVolumeChannel.kt`
   - 分卷读取改为 `FileChannel` 按偏移位置读取，不反复修改共享通道游标。
   - 零字节读取不再被错误解释为 EOF，避免把有效分卷误报成截断。

5. 回归测试更新：
   - `ArchiveTurboPolicyTest.kt`：验证预压缩媒体不会静默覆盖用户压缩选择，并确认 WAV 分类。
   - `Zip4jArchiveCreatorTest.kt`：增加中文多层目录/大量小文件往返及压缩方式保留测试。
   - `SevenZipArchiveCreatorTest.kt`：将 COPY 测试改为显式选择 COPY，避免测试依赖扩展名自动改写。
   - `SevenZipMultiVolumeTest.kt`：增加跨分卷边界及随机偏移读取测试。

## 调用链审查结果

- ZIP 密码路径已检查：任务输入中的密文通过 `PersistentTaskSecret.readEncrypted` / `decryptAndWipe` 读取；直接归档执行器向引擎传递独立副本；ZIP reader 在关闭 ZipFile 后清零自己持有的密码数组，外层也在任务结束时清零。源码审查未发现一个可以据此确认的 UI/WorkManager 密码传递根因。
- 本轮独立验证覆盖 ZIP 引擎的三种加密模式和错误密码拒绝；但没有 Android Keystore、真实 WorkManager 重启及 UI 点击链路环境，因此不能宣称 Android 端 `Wrong Password` 已彻底根治。
- 7Z 现有解压器保持单次 `SevenZFile` 顺序解码会话；多卷通道此次修正为位置读取。没有在本机执行 7Z 压缩算法端到端解码。
- TAR 创建器现有代码已采用流式写入，并使用 GZIP 无压缩、BZip2 级别 1、XZ 预设 0。源码审查未发现值得在缺少对应运行库/Android 构建环境时重写的确定问题，因此没有重复修改已有参数或宣称 TAR 提速。
- 任务唯一领取、取消、恢复、重试、WorkManager/前台服务调度及实时负载面板未改动，避免在未能执行 Android 回归时扩大风险。

## 本机独立组件验证

环境：Kotlin/JVM 1.9.0、JRE 21、项目内 `zip4j-2.11.5.jar`。使用实际项目源码编译归档组件；`DevicePerformanceProfile` 用一个只提供缓冲区上限的测试替身，以绕开 Android API。此验证不是 Android 工程构建。

- 独立组件编译命令（实际执行）：`kotlinc` 编译 `ArchiveSafetyPolicy.kt`、`ArchiveReadPipeline.kt`、`ArchiveTurboPolicy.kt`、`ZipSelectionPolicy.kt`、`ZipFilenameCharsetPolicy.kt`、`Zip4jArchiveCreator.kt`、`Zip4jArchiveReader.kt`、`SevenZipMultiVolumeChannel.kt`、`SevenZipVolumeSplitter.kt` 和临时测试 harness；退出码 **0**。
- 执行结果：**PASS**。
- Read-ahead 顺序复制：9,437,197 字节，复制后 SHA-256 与输入一致。
- 零返回读取流：8,193 字节全部读出，内容一致，没有卡在零进展读取。
- ZIP 大量小文件：1,200 个中文文件，包含多层目录，共 1,213 个 ZIP 条目；逐一解压并比较内容通过。
- ZIP 压缩设置：压缩模式下的 MP4 条目仍为 DEFLATE；显式快速存储模式为 STORE。
- ZIP 密码：ZipCrypto、AES-128、AES-256 均能用正确密码验证与解压；错误密码均被拒绝，且没有发布目标解压目录。
- 7Z 多卷通道组件：310 KiB 测试数据拆为 5 卷，跨边界读取、随机位置读取、末尾 EOF 检查通过。该测试验证的是分卷字节通道，不是 7Z 算法解压。

## Android 构建与验收状态

- 实际命令：`bash ./gradlew --offline :app:assembleDebug :app:testDebugUnitTest --no-daemon`
- 退出码：**1**。
- 失败发生在 Gradle Wrapper 下载 `gradle-9.6.1-bin.zip` 阶段，错误为 `java.net.UnknownHostException: services.gradle.org`；没有进入 Android 编译或 JUnit 执行。
- 当前执行环境 `ANDROID_HOME` / `ANDROID_SDK_ROOT` 未设置，也没有找到 Android `android.jar`。因此不能声称 Android Debug 构建通过。
- XML 静态检查：项目内 14 个 XML 文件均可解析。
- 项目结构对照：基线 474 个文件，当前仍为 474 个；缺失 0、额外 0；本轮 9 个文件发生内容变更（8 个源码/测试文件及本记录文档）；无符号链接和越界路径。
- Manifest、包名及工程目录均保留。

## 未完成 / 未验证（明确不冒充通过）

- ZIP、7Z、TAR、TAR.GZ、TAR.BZ2、TAR.XZ 全格式 Android 端创建/解压回归：未运行。
- 7Z 固实归档、大字典、分卷真实解码、约 4 GB 视频解压卡顿：未运行，未证明卡顿根因已解决。
- TAR 全格式创建/解压：未运行；本轮未修改 TAR 引擎。
- Android Keystore + WorkManager/前台服务实际密码传递、进程重启恢复、取消/异常退出：未运行。
- 4 GiB 边界及以上文件、重复三次性能测试：未运行。
- 64 KiB / 256 KiB / 1 MiB 缓冲区的同设备对照、吞吐量、压缩率、峰值内存：未测量。
- ZArchiver 版本/同设备同文件同参数对照：未执行，没有 ZA 实测数据。
- 因没有上述实测，不能宣称提升 30%、超过 ZArchiver 或已达成性能目标。

## 最终结论

本轮完成了 ZIP 小文件写入缓冲复用、用户压缩模式保留、7Z 多卷通道读取修正和对应组件级回归；项目文件结构完整，ZIP 组件验证通过。但 Android 构建受 Gradle 下载/DNS 与缺少 Android SDK 阻断，7Z/TAR 真正的 codec 端到端测试、4 GB 真机测试及 ZA 对照仍未完成。此交付是本轮完整累计源码，不代表所有验收项通过。
