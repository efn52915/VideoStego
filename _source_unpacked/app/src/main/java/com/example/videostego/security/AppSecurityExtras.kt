package com.example.videostego.security

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.RandomAccessFile
import java.security.SecureRandom

/**
 * 专业级安全增强工具：
 * - 尽力覆写后删除文件（闪存和文件系统可能保留旧数据块）
 * - 轻量级隐写载体识别（仅检查尾部/头部魔数，毫秒级不卡顿）
 * - 剪贴板敏感密码定时清空
 */
internal object AppSecurityExtras {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rng = SecureRandom()

    private val STEGO_MARKERS = arrayOf(
        "SGCM0004".toByteArray(Charsets.US_ASCII),
        "SGCM0003".toByteArray(Charsets.US_ASCII),
        "SGCM0002".toByteArray(Charsets.US_ASCII),
        "SGCM0001".toByteArray(Charsets.US_ASCII)
    )

    /**
     * 安全覆写并删除单个文件或目录。
     * 注意：在闪存/F2FS 上属于尽力而为的应用层安全粉碎，不能保证从闪存、快照或底层存储中彻底清除。
     */
    fun shredFile(file: File, passes: Int = 1): Boolean {
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) return false
        if (!file.exists()) return true
        if (file.isDirectory) {
            // Stream children instead of retaining a File list proportional to the
            // directory size. Keep the directory itself until every child is removed;
            // an enumeration or child failure therefore cannot be mistaken for success.
            try {
                java.nio.file.Files.newDirectoryStream(file.toPath()).use { stream ->
                    for (path in stream) {
                        if (!shredFile(path.toFile(), passes)) return false
                    }
                }
            } catch (_: Exception) {
                return false
            }
            return file.delete() && !file.exists()
        }
        if (!file.isFile) return false
        val length = file.length()
        if (length > 0L) {
            val buf = ByteArray(256 * 1024)
            val overwritten = runCatching {
                RandomAccessFile(file, "rws").use { raf ->
                    repeat(passes.coerceIn(1, 3)) { passIdx ->
                        raf.seek(0L)
                        var remaining = length
                        while (remaining > 0L) {
                            val toWrite = minOf(remaining, buf.size.toLong()).toInt()
                            if (passIdx == 0) rng.nextBytes(buf) else buf.fill(0)
                            raf.write(buf, 0, toWrite)
                            remaining -= toWrite.toLong()
                        }
                        raf.fd.sync()
                    }
                }
                true
            }.getOrDefault(false)
            if (!overwritten) return false
        }
        // Do not delete a file that changed while it was being overwritten: otherwise
        // newly appended bytes could escape the requested overwrite passes.
        if (!file.isFile || file.length() != length || java.nio.file.Files.isSymbolicLink(file.toPath())) return false
        return file.delete() && !file.exists()
    }

    /**
     * 极速检测文件尾部是否包含隐写载体特征魔数（只读取末尾最多 16 KB）。
     */
    fun quickDetectStegoTail(file: File): String? {
        if (!file.isFile || file.length() < 16L) return null
        return runCatching {
            val len = file.length()
            val readLen = minOf(len, 16 * 1024L).toInt()
            val buf = ByteArray(readLen)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - readLen)
                raf.readFully(buf)
            }
            for (marker in STEGO_MARKERS) {
                if (indexOf(buf, marker) >= 0) return@runCatching String(marker, Charsets.US_ASCII)
            }
            null
        }.getOrNull()
    }

    fun copySensitiveWithAutoClear(context: Context, label: String, text: String, delayMs: Long = 60_000L) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        mainHandler.postDelayed({
            runCatching {
                val cur = cm.primaryClip?.getItemAt(0)?.text?.toString()
                if (cur == text) {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        }, delayMs)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
