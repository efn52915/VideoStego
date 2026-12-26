package com.example.videostego

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

/** Streaming SHA-256 calculation that keeps memory usage independent of file size. */
internal object Sha256Calculator {
    data class Result(val hex: String, val bytesRead: Long)

    @Throws(IOException::class, InterruptedException::class)
    fun calculate(file: File, bufferSize: Int = 1024 * 1024, isCancelled: () -> Boolean = { false }, onBytesRead: (Long) -> Unit = {}): Result {
        if (!file.isFile || !file.canRead()) throw IOException("文件不可读取：${file.name}")
        val originalLength = file.length()
        val originalModified = file.lastModified()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(bufferSize.coerceIn(16 * 1024, 4 * 1024 * 1024))
        var total = 0L
        try {
            FileInputStream(file).use { input ->
                while (true) {
                    if (Thread.currentThread().isInterrupted || isCancelled()) throw InterruptedException("SHA-256 计算已取消")
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    digest.update(buffer, 0, count)
                    total += count.toLong()
                    onBytesRead(total)
                }
            }
            if (file.length() != originalLength || file.lastModified() != originalModified || total != originalLength) {
                throw IOException("文件在计算过程中发生变化：${file.name}")
            }
            val digestBytes = digest.digest()
            try {
                val hex = buildString(digestBytes.size * 2) {
                    digestBytes.forEach { byte ->
                        val value = byte.toInt() and 0xff
                        append(HEX[value ushr 4])
                        append(HEX[value and 0x0f])
                    }
                }
                return Result(hex, total)
            } finally {
                digestBytes.fill(0)
            }
        } finally {
            buffer.fill(0)
            digest.reset()
        }
    }

    private const val HEX = "0123456789abcdef"
}
