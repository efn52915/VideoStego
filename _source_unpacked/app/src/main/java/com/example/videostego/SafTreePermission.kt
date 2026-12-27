package com.example.videostego

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.IOException

/** Persist and verify both SAF tree capabilities needed by background publication and read-back. */
internal object SafTreePermission {
    private const val REQUIRED = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    fun hasReadWrite(context: Context, uri: Uri): Boolean {
        val grants = context.applicationContext.contentResolver.persistedUriPermissions.filter { it.uri == uri }
        return SafTreePermissionPolicy.hasReadWrite(
            grants.any { it.isReadPermission }, grants.any { it.isWritePermission }
        )
    }

    fun persistPickerGrant(context: Context, uri: Uri, grantedFlags: Int) {
        if (uri.scheme != "content" || !SafTreePermissionPolicy.pickerGrantIsComplete(
                grantedFlags, Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )) {
            throw IOException("系统未同时授予输出目录读写权限，请重新选择目录")
        }
        try {
            context.applicationContext.contentResolver.takePersistableUriPermission(uri, REQUIRED)
        } catch (error: SecurityException) {
            throw IOException("无法保存输出目录的长期读写授权，请重新选择目录", error)
        }
        if (!hasReadWrite(context, uri)) throw IOException("输出目录读写授权未能持久化，请重新选择目录")
    }

    /** Upgrade a legacy write-only grant while its picker grant is still available. */
    fun ensureReadWrite(context: Context, uri: Uri) {
        if (uri.scheme != "content") throw IOException("输出目录 URI 无效")
        if (hasReadWrite(context, uri)) return
        try {
            context.applicationContext.contentResolver.takePersistableUriPermission(uri, REQUIRED)
        } catch (error: SecurityException) {
            throw IOException("输出目录缺少持久化读写授权，请重新选择输出目录", error)
        }
        if (!hasReadWrite(context, uri)) throw IOException("输出目录读写授权不完整，请重新选择输出目录")
    }
}
