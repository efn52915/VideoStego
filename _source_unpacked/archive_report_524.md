# stage21 编译错误修复补充报告（2026-12-26）

## 对应用户构建日志
- FileManagerArchiveIntegrity.kt：Unresolved label（`this@FileManagerActivity`）
- FileManagerArchivePreview.kt：Unresolved label（`this@FileManagerActivity`）
- FileManagerPersistentBatchObserver.kt：Unresolved label（`this@FileManagerActivity`）
- FileManagerTaskHistory.kt：Unresolved label（`this@FileManagerActivity`）
- MainActivityProgressDialog.kt：Unresolved label（`this@MainActivity`）
- FileManagerThumbnailDiskCache.kt：缺少 `Locale` 引用
- PersistentTaskSecret.kt：`$label编码为空` 等字符串模板被错误解析为单个变量标识符

## 修改
1. 在相关顶层 Activity 扩展函数入口捕获 `val activity = this`，嵌套 `apply` 和回调中引用 `activity`，避免不存在的类标签。
2. 增加 `java.util.Locale` 导入。
3. 将所有相关密码错误信息模板改成 `${label}...`，不改变密文格式、加密流程或历史数据读取分支。

## 验证边界
- 静态扫描确认上述文件不再包含错误的 `this@FileManagerActivity` / `this@MainActivity` 标签及 `$label中文` 模板。
- 尚未执行完整 Android Gradle 构建；当前环境不具备已验证的 Android SDK/Gradle 构建链。
- 用户日志还提到 `processDebugResources` 失败，但未提供其首条 AAPT2/资源错误，因此该项仍待日志定位。
