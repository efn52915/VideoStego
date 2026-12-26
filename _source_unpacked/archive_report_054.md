# 归档优化记录

基线：归档进度修复_完整源码.zip。保留原项目及依赖；本次仅完成以下有限修改，未完成用户要求的整阶段验收。

- SevenZipArchiveExtractor：单次传输块上限 1 MiB，输出缓冲上限 256 KiB；大条目预读使用同一传输块上限，降低多缓冲叠加的内存需求。未实测吞吐量，可能影响不同设备的性能。
- SevenZipArchiveCreator：块级进度字节阈值从 256 KiB 调至 4 MiB，保留 200 ms 和完成时通知及条目通知；未验证数据库写入频率。
- 未修改密码、加密、CRC、路径安全及发布逻辑；未替换依赖。原有 7Z 顺序解码、ZIP 选择性提取、TAR 压缩级别仍沿用基线，未完成全面性能调优或 Wrong Password 根因复现。

## 验证

执行 `bash gradlew --offline :app:assembleDebug :app:testDebugUnitTest`，退出码 1。Gradle Wrapper 尝试下载 gradle-9.6.1-bin.zip，services.gradle.org DNS 解析失败，构建与单元测试均未运行。未验证 Android 构建、真机运行、各格式回归、64 KiB/256 KiB/1 MiB 对照、4 GiB 边界及性能、ZA 对照、进程恢复与密码场景。没有可报告的吞吐量、耗时或提升百分比。

仍需完成：全链路密码与进度回归、用户指定的各格式创建解压及安全/恢复测试、同设备性能测量、Android 构建与 ZA 对照；未证明 7Z 长时间解压问题已解决。
