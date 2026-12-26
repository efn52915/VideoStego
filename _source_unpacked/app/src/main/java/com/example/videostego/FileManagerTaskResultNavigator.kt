package com.example.videostego

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.IOException

/**
 * SAF-aware navigation for files produced by durable background tasks.
 * Kept outside FileManagerActivity so result browsing does not enlarge the main UI controller.
 */
internal fun FileManagerActivity.openTaskResults(record: FileTaskHistory.Record) {
    val uris = record.resultUris.mapNotNull { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
    if (uris.isEmpty()) {
        toast("没有可打开的结果文件记录")
        return
    }
    fun displayName(uri: Uri, index: Int): String {
        var name: String? = null
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) name = cursor.getString(0)
            }
        }
        return name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "结果文件 ${index + 1}"
    }
    val names = uris.mapIndexed { index, uri -> displayName(uri, index) }.toTypedArray()
    fun open(uri: Uri) {
        runCatching {
            val mime = contentResolver.getType(uri) ?: "*/*"
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(view, "打开任务结果"))
        }.onFailure { toast("无法打开结果：${it.message ?: "没有可用的文件查看应用"}") }
    }
    fun chooseAction(uri: Uri, name: String) {
        val actions = arrayOf("打开文件", "打开所在目录")
        AlertDialog.Builder(this).setTitle(name).setItems(actions) { _, which ->
            if (which == 0) open(uri) else openResultParentDirectory(uri)
        }.setNegativeButton("取消", null).show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
    }
    if (uris.size == 1) chooseAction(uris.first(), names.first())
    else AlertDialog.Builder(this)
        .setTitle("选择任务结果")
        .setItems(names) { _, which -> if (which in uris.indices) chooseAction(uris[which], names[which]) }
        .setNegativeButton("关闭", null)
        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
}

/** Browse the SAF parent directory of a result without assuming a filesystem path. */
private fun FileManagerActivity.openResultParentDirectory(resultUri: Uri) {
    if (resultUri.scheme != "content" || resultUri.authority.isNullOrBlank()) {
        toast("此结果不是可导航的 SAF 文档 URI")
        return
    }
    runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(resultUri)
        val documentId = DocumentsContract.getDocumentId(resultUri)
        val slash = documentId.lastIndexOf('/')
        val parentId = if (slash >= 0) documentId.substring(0, slash) else treeId
        val treeUri = DocumentsContract.buildTreeDocumentUri(resultUri.authority!!, treeId)
        browseResultDirectory(treeUri, parentId, "结果所在目录")
    }.onFailure { toast("无法打开所在目录：${it.message ?: "Provider 不支持目录导航"}") }
}

private fun FileManagerActivity.browseResultDirectory(treeUri: Uri, documentId: String, title: String) {
    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
    val rows = mutableListOf<Triple<String, String, String>>()
    contentResolver.query(
        childrenUri,
        arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        ), null, null, null
    )?.use { cursor ->
        val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
        val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
        while (cursor.moveToNext()) rows += Triple(cursor.getString(idCol), cursor.getString(nameCol), cursor.getString(mimeCol))
    } ?: throw IOException("无法读取该 Provider 的目录内容")
    val labels = rows.map { (id, name, mime) ->
        (if (mime == DocumentsContract.Document.MIME_TYPE_DIR) "文件夹  " else "文件  ") + name
    }.toTypedArray()
    AlertDialog.Builder(this)
        .setTitle(title)
        .setItems(labels) { dialog, which ->
            val (childId, childName, mime) = rows.getOrNull(which) ?: return@setItems
            dialog.dismiss()
            val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                browseResultDirectory(treeUri, childId, childName)
            } else {
                runCatching { openResultDocument(childUri) }
                    .onFailure { toast("无法打开文件：${it.message ?: "未知错误"}") }
            }
        }
        .setPositiveButton("返回上级") { _, _ ->
            val slash = documentId.lastIndexOf('/')
            if (documentId != DocumentsContract.getTreeDocumentId(treeUri) && slash >= 0) {
                browseResultDirectory(treeUri, documentId.substring(0, slash), "上级目录")
            }
        }
        .setNegativeButton("关闭", null)
        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, this) }
}

private fun FileManagerActivity.openResultDocument(uri: Uri) {
    val mime = contentResolver.getType(uri) ?: "*/*"
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startActivity(Intent.createChooser(view, "打开任务结果"))
}
