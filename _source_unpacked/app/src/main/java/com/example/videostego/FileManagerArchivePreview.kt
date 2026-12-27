package com.example.videostego

import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.concurrent.thread

/** Archive entry preview workflows kept outside the main Activity. */
internal fun FileManagerActivity.previewNonZipArchiveEntry(file: File, entryName: String, format: String, password: String = "") {
    val activity = this
    val extension = entryName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (extension !in FileManagerFileTypeIndex.ZIP_PREVIEW_IMAGE_EXTENSIONS &&
        extension !in FileManagerFileTypeIndex.ZIP_PREVIEW_TEXT_EXTENSIONS) {
        return toast("暂不支持预览此文件类型；可先提取后打开")
    }
    thread(name = "fm-$format-preview") {
        val bytes = try {
            when (format.uppercase(Locale.ROOT)) {
                "RAR" -> com.example.videostego.archive.ArchiveEntryPreviewReader.readRar(file, entryName, password)
                "7Z" -> com.example.videostego.archive.ArchiveEntryPreviewReader.readSevenZip(file, entryName, password)
                "TAR" -> com.example.videostego.archive.ArchiveEntryPreviewReader.readTar(file, entryName)
                else -> throw IOException("不支持的归档预览格式")
            }
        } catch (error: Exception) {
            runOnUiThread { if (!isFinishing && !isDestroyed) toast("无法预览：${error.message ?: "条目读取失败"}") }
            return@thread
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val title = entryName.substringAfterLast('/')
            if (extension in FileManagerFileTypeIndex.ZIP_PREVIEW_IMAGE_EXTENSIONS) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runOnUiThread toast("图片格式无效或暂不支持")
                var sample = 1
                while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048 ||
                    (bounds.outWidth.toLong() / sample) * (bounds.outHeight.toLong() / sample) > 4_000_000L) sample *= 2
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) })
                    ?: return@runOnUiThread toast("图片解码失败")
                val image = ImageView(this).apply {
                    setImageBitmap(bitmap)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                AlertDialog.Builder(this).setTitle(title)
                    .setView(ScrollView(this).apply { addView(image) })
                    .setPositiveButton("关闭", null).show().also {
                        com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity)
                    }
            } else {
                val utf8 = String(bytes, Charsets.UTF_8)
                val text = if ('\uFFFD' in utf8) String(bytes, java.nio.charset.Charset.forName("GBK")) else utf8
                val view = TextView(this).apply {
                    this.text = text.take(120_000)
                    textSize = 13f
                    setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                AlertDialog.Builder(this).setTitle(title)
                    .setView(ScrollView(this).apply { addView(view) })
                    .setPositiveButton("关闭", null).show().also {
                        com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity)
                    }
            }
        }
    }
}

internal fun FileManagerActivity.showZipEntryPreview(file: File, entryName: String, charsetName: String) {
    val activity = this
    val extension = entryName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (extension !in FileManagerFileTypeIndex.ZIP_PREVIEW_IMAGE_EXTENSIONS && extension !in FileManagerFileTypeIndex.ZIP_PREVIEW_TEXT_EXTENSIONS) return toast("暂不支持预览此文件类型；可先解压后用其他应用打开")
    withZipPassword(file) { password ->
        thread(name = "fm-zip-preview") {
            val bytes = try {
                com.example.videostego.archive.Zip4jArchiveReader.readPreview(file, entryName, password, charsetName)
            } catch (e: Exception) {
                runOnUiThread { toast("无法预览：${e.message ?: "条目读取失败"}") }
                return@thread
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val bitmap = if (extension in FileManagerFileTypeIndex.ZIP_PREVIEW_IMAGE_EXTENSIONS) {
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048 ||
                        (bounds.outWidth.toLong() / sample) * (bounds.outHeight.toLong() / sample) > 4_000_000L) sample *= 2
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) })
                } else null
                if (bitmap != null) {
                    val image = ImageView(this).apply {
                        setImageBitmap(bitmap)
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        setPadding(dp(8), dp(8), dp(8), dp(8))
                    }
                    AlertDialog.Builder(this).setTitle(entryName.substringAfterLast('/')).setView(ScrollView(this).apply { addView(image) }).setPositiveButton("关闭", null).show().also {
                        com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity)
                    }
                } else {
                    val utf8 = String(bytes, Charsets.UTF_8)
                    val text = if ('\uFFFD' in utf8) String(bytes, java.nio.charset.Charset.forName("GBK")) else utf8
                    val view = TextView(this).apply {
                        this.text = text.take(120_000)
                        textSize = 13f
                        setTextColor(com.example.videostego.ui.fm.FmDialogFactory.titleColor(com.example.videostego.ui.fm.FmDialogFactory.palette(activity)))
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                    }
                    AlertDialog.Builder(this).setTitle(entryName.substringAfterLast('/')).setView(ScrollView(this).apply { addView(view) }).setPositiveButton("关闭", null).show().also {
                        com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity)
                    }
                }
            }
        }
    }
}
