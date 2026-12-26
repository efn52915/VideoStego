# 第三阶段：7Z、BZIP2、XZ 编码并行化执行记录（2026-12-27）

## 本轮使用的唯一基线

- 基线源码包：`归档高速优化累计源码.zip`
- 基线 SHA-256：`9016b418f61e30b3beda8c335332a082c9bc0d3cecdd649635689104ed23e4fd`
- 保留原 Android 工程目录、`com.example.videostego` 包名、applicationId、图标、资源、原有归档入口和现有依赖版本。
- 本轮没有创建第二套工程，没有删除 ZIP/ZIP64/AES、RAR、TAR、7Z、任务队列或其他功能。

## 已落地修改：TAR.BZ2 / TAR.XZ 有界多核编码

### 1. 新增 `ParallelMemberCompressorOutputStream`

- 将输入流按 1 MiB 固定块切分，每一块独立编码成一个完整 BZIP2/XZ member。
- 最多两个编码 worker；提交队列最多保留两个待完成 member，输出端按输入块顺序等待并写入，避免编码完成先后不同造成归档字节顺序错乱。
- 对消费者施加背压，不会随着文件大小无限堆积待编码块。
- 单块输入及编码结果在写出或失败后清理；取消时取消未完成任务、清理缓冲区，不写出尚未提交的尾块。
- 包装流不擅自关闭上层文件流，仍由原 TAR 创建事务统一关闭、同步、检查取消并发布临时文件。

### 2. 新增 `ParallelArchiveCodecStreams`

- TAR.BZ2：每个 member 使用 Commons Compress `BZip2CompressorOutputStream(..., 1)`，保持原来的最快速 blockSize 1。
- TAR.XZ：每个 member 使用 Commons Compress `XZCompressorOutputStream(..., 0)`，保持原来的 XZ preset 0。
- CPU 核数至少为 2 且应用最大堆至少 256 MiB 时启用两个 worker；单核或小堆设备沿用原来的单流编码，避免为并行调度增加额外内存和线程开销。
- 不改变最终解压后的 TAR 字节流内容；压缩文件由多个标准独立 member 顺序拼接组成。代价是每 1 MiB 重置一次压缩字典，压缩率可能略低，实际速度与压缩率须以目标 Android 设备测量。

### 3. 接入真实创建路径和诊断

- `TarArchiveCreator` 的 `tar.bz2`、`tar.xz` 分支已切换到新编码器。
- TAR 创建时原有目录扫描、路径安全检查、源文件变化检查、read-ahead、进度回报、取消、临时文件与成功后发布流程保留。
- `ArchiveTaskExecutor` 的性能摘要现在记录 BZIP2/XZ 的 member worker 数量。
- 7Z 性能摘要显式记录 `encoderThreads=1`，防止把 I/O read-ahead 误认为 LZMA2 编码并行。

### 4. 解压兼容性核查

项目内所有 BZIP2 解压入口均使用 `BZip2CompressorInputStream(input, true)`，包括：

- TAR 正常解压；
- TAR 完整性检测；
- TAR 条目预览；
- FileManager 直接 BZIP2 解压；
- 后台 BZIP2 解压任务。

XZ 的 TAR 解压、完整性检测、预览和后台任务均使用 Tukaani `XZInputStream`。该类支持连续拼接 XZ streams。Apache Commons Compress 文档也明确说明 BZIP2/XZ 可用连续压缩流表示同一个压缩文件，并要求解码端启用 concatenated 模式。

## 7Z 深度并行化：本轮未完成

当前 7Z 创建仍为 Commons Compress `SevenZOutputFile` + Tukaani XZ for Java 的 LZMA2 编码路径，已使用 `LZMA2Options.PRESET_MIN`。当前 Tukaani XZ for Java 官方说明明确列出流式压缩、解压为单线程实现，线程化仍未实现；因此继续扩大缓冲区不能把 LZMA2 转换为多线程编码。

本轮没有伪造一个 `threads` 参数，也没有把 7Z 偷换成 STORE、擅自改变用户压缩方法或弱化 AES、分卷、取消和文件发布逻辑。真正完成 7Z 多核编码需要引入并构建 Android 可用的原生 7-Zip/LZMA2 编码器，逐一验证 ABI、LZMA2 方法属性、7Z AES、标准分卷、取消清理和与现有 7Z 读取器互操作。本执行环境没有 Android SDK/NDK、Gradle 9.6.1 发行包或相应 Android 原生构建链，无法安全编译和验证该原生替换，因此保留现有可靠 7Z 实现并如实标记未完成。

## 已执行验证

### 通过的本地验证

1. 使用本地 Kotlin/JVM 1.9.0 编译 `ParallelMemberCompressorOutputStream`，执行输入顺序、双 worker 并发、任务取消和编码适配器冒烟测试：通过。
2. 使用系统 `bzip2` 将 5 MiB 以上数据分块压缩为连续 BZIP2 members，再由 `bzip2 -dc` 解压，逐字节与源数据一致：通过。
3. 使用系统 `xz` 将同一数据分块压缩为连续 XZ streams，再由 `xz -dc` 解压，逐字节与源数据一致：通过。
4. 将 TAR 数据本身按 1 MiB 分块生成 BZIP2/XZ 连续 streams，再由系统 `tar -xjf`、`tar -xJf` 解包，提取文件与原始 5 MiB 以上载荷一致：通过。
5. 新增项目 JUnit 测试：并行成员按序输出、两个 worker 可同时编码、取消时不向目标流发布未完成成员、单核/小堆回退，以及 BZIP2/XZ member round-trip。由于工程级 Gradle 测试无法启动，这些新增 JUnit 测试尚未在项目 Gradle 测试任务中执行。

### 未通过/无法执行的验证

- `./gradlew :app:testDebugUnitTest --offline --no-daemon` 未能启动测试：Wrapper 尝试取得 Gradle 9.6.1 时，当前容器无法解析 `services.gradle.org`（`UnknownHostException`）。
- 当前容器没有 Android SDK `android.jar`、Android NDK `ndk-build` 或 Gradle 9.6.1 完整发行包。因此没有执行 Android Debug/Release 完整构建，也没有执行 AIDE/AndroidIDE 编译验证。
- 未在 vivo Android 14 真机完成 BZIP2/XZ 多核压缩速度、功耗、内存峰值、热降频与取消测试；本轮不声称存在确定的 Android 真机倍数提升。
- 7Z 原生多线程 LZMA2 编码尚未接入，7Z 创建/解压速度仍需后续解决。

## 本轮结论

TAR.BZ2 与 TAR.XZ 已接入有界双 worker 独立 member 压缩路径，并通过本地外部工具的连续流兼容性验证；单核/小堆回退和取消清理逻辑已经加入源码及测试。**第三阶段整体仍未完成**：7Z 原生多线程 LZMA2 尚未实现，完整 Android 构建和真机性能验收也未完成。不得将本轮标记为 7Z/BZIP2/XZ 全格式提速验收通过。

## 参考的格式与实现文档

- XZ for Java 项目说明（单线程流式编码；threading 尚未实现）：https://www.tukaani.org/xz/java.html
- Tukaani `XZInputStream` API（支持 concatenated XZ files）：https://tukaani.org/xz/xz-javadoc/org/tukaani/xz/XZInputStream.html
- Apache Commons Compress 连续压缩流说明（BZIP2、GZIP、XZ）：https://commons.apache.org/proper/commons-compress/examples
