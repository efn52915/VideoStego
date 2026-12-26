package com.example.videostego

import android.content.Intent
import android.net.Uri
import java.io.File
import java.io.IOException

internal data class SafImportResult(val files: List<File>, val failed: Int)

/** Imports picker-granted documents independently so one revoked/provider-broken URI cannot abort the batch. */
internal fun MainActivity.importSafUrisToCache(uris: List<Uri>, grantedFlags: Int): SafImportResult {
    val readGranted = grantedFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0
    if (!readGranted) return SafImportResult(emptyList(), uris.distinct().size)
    val imported = ArrayList<File>(uris.size)
    var failed = 0
    uris.distinct().forEach { uri ->
        try {
            if (uri.scheme != "content") throw IOException("不是有效的 SAF 文档 URI")
            // Persist only when the provider actually granted a persistable permission.
            if (grantedFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
                runCatching { UnifiedStorage(applicationContext).rememberDocument(uri, grantedFlags) }
            }
            val staged = copySafUriToCache(uri) ?: throw IOException("无法创建持久化副本")
            imported += staged
        } catch (error: Exception) {
            failed++
            DiagnosticCenter.record(
                applicationContext, "SAF 导入", "单个文档导入失败",
                "uri=${uri.toString().take(180)}; error=${error.message?.take(240)}",
                error, "WARN"
            )
        }
    }
    return SafImportResult(imported, failed)
}
