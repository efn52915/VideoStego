# 大阶段 21：SAF 授权、文件选择器启动与兼容验收

## 修改范围
- 新增 `SafTreePermission.kt`：集中持久化与验证 SAF 树目录读写授权。
- 新增 `SafTreePermissionPolicy.kt` 与 `SafTreePermissionPolicyTest.kt`：纯策略覆盖完整读写授权和系统授予标志检查。
- `StegoVstEmbedWorker.kt`、`MainActivityStegoTaskRuntime.kt`：后台 Worker 与前台服务入口统一验证读写授权。
- `MainActivity.kt`：隐藏/提取目录恢复时要求读写齐全；目录选择返回后立即持久化并验证；授权失败时保留队列任务。
- `MainActivityUiBuilder.kt`：仅复用拥有读写授权的历史输出目录。
- `FileManagerActivity.kt`：将必要的文件访问授权流程置于可选通知权限请求之前；删除 UI/Adapter 未建立前无效的早期目录扫描，避免双系统弹窗竞争及扫描竞态。

## 兼容性核对
- `PersistentTaskSecret` 仍通过原始 WorkManager map 读取历史密文，兼容 `ByteArray`、Base64 `String` 和中间版本 `String[]`，避免错误类型 getter 提前触发 ClassCastException。
- `PersistentStegoTaskRequestStore` 保留历史 manifest 版本读取路径；旧任务授权不完整时安全阻断并要求重新授权，不会自动覆盖或删除输入。
- 新隐藏任务使用 SGCM0004；SGCM0003 旧负载入口继续保留兼容。

## 验证
- `SafTreePermissionPolicy.kt` 独立 Kotlin 编译与 smoke harness：通过。
- 队列存储、1:1 配对策略、归档发布事务的独立 Kotlin smoke harness：通过。
- 项目 12 个主源码 XML 文件解析：通过。
- Android Gradle 全量构建、APK 安装、系统 SAF Provider 读写、Android 14 前台服务、vivo V2141A 真机授权弹窗顺序：尚未完成。

## 最终验收边界
三个大阶段的源码修改已整合，但完整 Android 构建和设备验收尚未完成；静态检查与纯 Kotlin harness 不能替代 APK 编译、安装及真实后台/SAF 测试。RAR5 创建目前仍为 STORE 模式限制，不能标注为支持完整压缩算法。
