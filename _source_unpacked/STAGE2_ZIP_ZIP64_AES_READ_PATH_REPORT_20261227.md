# 第二阶段：ZIP、ZIP64、AES 读写链路高速化报告（2026-12-27）

## 本阶段审查发现的确定瓶颈

对项目实际捆绑的 `app/libs/zip4j-2.11.5.jar` 做了字节码核对：

1. `ZipFile.getInputStream(FileHeader)` 调用 `UnzipUtil.createZipInputStream(...)`。
2. Zip4j 2.11.5 的该路径使用 `ZipInputStream(InputStream, char[])` 构造函数。
3. 这个构造函数在字节码中直接创建 `Zip4jConfig(..., 4096, true)`，也就是固定 4 KiB。
4. `ZipFile.setBufferSize()` 不会把配置传入上述 `getInputStream` 入口。因此此前解压路径外层即使使用 2–8 MiB 缓冲区，Zip4j 内部的加密/解压流仍然按 4 KiB 配置工作。

这与用户此前“外层缓冲已很大、ZIP 解压仍慢”的现象吻合，是可由实际库字节码确认的瓶颈，而不是推测。

## 本阶段修改

### 1. 新增 `Zip4jConfiguredEntryStream`

- 从已经解析完成的 ZipFile 读取其 `ZipModel`，通过 Zip4j 自己的 `UnzipUtil.createSplitInputStream` 创建分卷输入流。
- 继续调用 `prepareExtractionForFileHeader` 定位原始条目，并用 `ZipInputStream(..., Zip4jConfig(...))` 传入运行时缓冲大小。
- 保留 Zip4j 原有解密、解压、CRC 和 AES HMAC/认证码 EOF 校验，不绕开数据完整性检查。
- 继续走 Zip4j 自身的 split input 实现，标准分卷与 `.zip.001` 编号分卷入口不改格式。
- `ZipFile` 没有公开暴露已解析的 `ZipModel`，因此当前对固定捆绑版本 2.11.5 的 `zipModel` 字段做受控反射；新增 R8 keep 规则，避免 release 混淆时字段被重命名/删除。升级 Zip4j 版本时必须复核这一处私有实现依赖。

### 2. 替换实际读入口

FileManager 的 ZIP 浏览预览、普通解压、选择性解压、恢复读取、完整性测试、创建后密码自检，以及 ZIP 编辑/重建的源条目读取和输出归档复核，均改为使用配置化入口。

ZIP 编辑器输出流也显式使用 1 MiB `Zip4jConfig`，不再依赖 Zip4j 默认 4 KiB 输出配置。

### 3. 保持不变的行为

- 不更改 ZIP/ZIP64 文件格式、条目顺序、加密算法、AES-128/AES-256 密钥强度或用户选定的压缩等级。
- 不跳过 Zip4j 内部 CRC 校验或 WinZip AES 认证码验证。
- 不删除分卷支持、选择性解压、暂存目录、取消清理或成功后发布机制。
- 不将压缩文件自动改成其他格式或擅自替换用户指定的算法。

## 实际验证

### 本地独立验证

- 编译新增 `Zip4jConfiguredEntryStream.kt` 对照捆绑的 Zip4j 2.11.5 jar：通过。
- 使用该实际源码工厂读取 AES-256 STORE ZIP，完整读到 EOF，12 MiB 以上载荷 SHA-256 一致：通过。
- 使用该实际源码工厂读取标准分卷 AES-256 ZIP，完整读到 EOF，SHA-256 一致：通过。
- 另行核对默认 `ZipFile.getInputStream` 的 `ZipInputStream.zip4jConfig.bufferSize` 为 4096；配置化入口设置 2 MiB 后，实际流对象内的配置为 2 MiB：通过。
- 64 MiB AES-256 STORE ZIP 桌面 JVM 对照：默认 4 KiB 约 27.6 MiB/s，配置化 2 MiB 约 58.3 MiB/s，约 2.11 倍。此结果仅为当前桌面 JVM、当前文件与 provider 的对照，不代表 Android 真机速度承诺。
- 标准分卷 AES-256 ZIP 另行使用 3 MiB 分卷大小测试，完整读取和 SHA-256 校验通过。

### 项目测试新增

- 新增配置化 AES-256 条目流缓冲大小及完整载荷校验测试。
- 新增配置化标准分卷 AES-256 条目流读取及 SHA-256 测试。
- 第一阶段 `ArchiveReadPipelineTest` 仍为 10/10 独立回归通过。

## 未完成验证

- Android Gradle 完整构建和全量 JUnit 尚未运行成功：当前容器缺少 Gradle 9.6.1 完整发行包，访问 `services.gradle.org` 时 DNS/网络失败。
- vivo Android 14 真机尚未复测 ZIP/ZIP64、AES-128/AES-256、ZipCrypto 和 2.26 GB 级文件；桌面 JVM 对照不能替代真机验收。
- 超过 4 GiB 的 ZIP64 真机创建/解压、标准分卷和 `.zip.001` 编号分卷组合仍需设备回归。
- ZIP 编辑/重建的全流程功能测试尚未在完整 Android 工程运行。

## 阶段结论

已确认并修复 Zip4j 2.11.5 读入口固定 4 KiB 缓冲的实际瓶颈。桌面 AES-256 对照出现约 2.11 倍吞吐提升，标准分卷 AES-256 完整性验证通过。不能据此宣称 Android 真机或 ZIP64 4 GiB 以上验收完成。
