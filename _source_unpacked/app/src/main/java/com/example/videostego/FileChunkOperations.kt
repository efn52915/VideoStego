package com.example.videostego

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** Ordinary, reversible file splitting and joining. No source is deleted or modified. */
internal object FileChunkOperations {
    data class Result(val output: File, val partCount: Int, val byteCount: Long, val sha256: String)

    private const val BUFFER_SIZE = 1024 * 1024
    private const val MANIFEST_SUFFIX = ".parts.json"

    fun originalNameOfManifest(manifest: File): String? = runCatching {
        JSONObject(manifest.readText(Charsets.UTF_8)).getString("originalName")
            .takeIf { it.isNotBlank() && it != "." && it != ".." && !it.contains('/') && !it.contains('\\') }
    }.getOrNull()

    fun split(
        source: File,
        chunkSize: Long,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): Result {
        require(source.isFile && source.canRead()) { "源文件不可读取" }
        require(chunkSize in (1L shl 20)..(8L shl 30)) { "分卷大小不在允许范围内" }
        val parent = source.canonicalFile.parentFile ?: error("无法确定源文件目录")
        require(parent.isDirectory && parent.canWrite()) { "源文件目录不可写" }
        val initialLength = source.length()
        val initialModified = source.lastModified()
        val countLong = if (initialLength == 0L) 1L else ((initialLength - 1L) / chunkSize) + 1L
        require(countLong <= 100_000L) { "分卷数量过多" }
        val count = countLong.toInt()
        val manifest = File(parent, source.name + MANIFEST_SUFFIX)
        require(!manifest.exists()) { "分卷清单已存在：${manifest.name}" }
        val outputs = ArrayList<File>(count)
        val tempFiles = ArrayList<File>(count + 1)
        val parts = JSONArray()
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            BufferedInputStream(FileInputStream(source), BUFFER_SIZE).use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                repeat(count) { index ->
                    checkCancelled(isCancelled)
                    val partName = String.format(Locale.ROOT, "%s.part%04d", source.name, index + 1)
                    val target = File(parent, partName)
                    require(!target.exists()) { "分卷文件已存在：${target.name}" }
                    val temp = File(parent, ".${partName}.${UUID.randomUUID()}.partial")
                    tempFiles += temp
                    var partBytes = 0L
                    FileOutputStream(temp).use { raw ->
                        BufferedOutputStream(raw, BUFFER_SIZE).use { out ->
                            while (partBytes < chunkSize) {
                                checkCancelled(isCancelled)
                                val wanted = minOf(buffer.size.toLong(), chunkSize - partBytes).toInt()
                                val read = input.read(buffer, 0, wanted)
                                if (read < 0) break
                                if (read == 0) continue
                                out.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                partBytes += read
                                total += read
                                val percent = if (initialLength == 0L) 100 else ((total * 100L) / initialLength).toInt().coerceIn(0, 99)
                                onProgress(percent, "写入分卷 ${index + 1}/$count · ${formatBytes(total)} / ${formatBytes(initialLength)}")
                            }
                            out.flush()
                            raw.fd.sync()
                        }
                    }
                    require(partBytes > 0L || initialLength == 0L) { "源文件读取提前结束" }
                    Files.move(temp.toPath(), target.toPath())
                    outputs += target
                    parts.put(JSONObject().put("name", partName).put("size", partBytes))
                }
                checkCancelled(isCancelled)
                require(input.read() == -1) { "源文件在拆分期间发生变化" }
            }
            require(total == initialLength && source.length() == initialLength && source.lastModified() == initialModified) {
                "源文件在拆分期间发生变化，请重试"
            }
            val hash = digest.digest().toHex()
            val json = JSONObject()
                .put("version", 1)
                .put("originalName", source.name)
                .put("originalSize", initialLength)
                .put("originalModified", initialModified)
                .put("chunkSize", chunkSize)
                .put("sha256", hash)
                .put("parts", parts)
            val manifestTemp = File(parent, ".${manifest.name}.${UUID.randomUUID()}.partial")
            tempFiles += manifestTemp
            FileOutputStream(manifestTemp).use { stream ->
                stream.write(json.toString(2).toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            checkCancelled(isCancelled)
            Files.move(manifestTemp.toPath(), manifest.toPath())
            onProgress(100, "拆分完成：$count 个分卷 · SHA-256 ${hash.take(16)}…")
            return Result(manifest, count, total, hash)
        } catch (error: Throwable) {
            tempFiles.forEach { runCatching { it.delete() } }
            outputs.forEach { runCatching { it.delete() } }
            throw error
        }
    }

    fun merge(
        manifest: File,
        outputName: String,
        isCancelled: () -> Boolean,
        onProgress: (Int, String) -> Unit
    ): Result {
        require(manifest.isFile && manifest.canRead() && manifest.name.endsWith(MANIFEST_SUFFIX, true)) { "请选择有效的分卷清单（.parts.json）" }
        val parent = manifest.canonicalFile.parentFile ?: error("无法确定分卷目录")
        val json = JSONObject(manifest.readText(Charsets.UTF_8))
        require(json.optInt("version") == 1) { "不支持的分卷清单版本" }
        val originalName = json.getString("originalName")
        require(originalName.isNotBlank() && originalName != "." && originalName != ".." &&
            !originalName.contains('/') && !originalName.contains('\\')) { "分卷清单中的原始文件名无效" }
        val safeName = outputName.trim()
        require(safeName.isNotBlank() && safeName != "." && safeName != ".." && !safeName.contains('/') && !safeName.contains('\\')) {
            "输出文件名无效"
        }
        val expectedSize = json.getLong("originalSize")
        val expectedHash = json.getString("sha256").lowercase(Locale.ROOT)
        require(expectedSize >= 0L && expectedHash.matches(Regex("[0-9a-f]{64}"))) { "分卷清单数据无效" }
        val partArray = json.getJSONArray("parts")
        require(partArray.length() in 1..100_000) { "分卷数量无效" }
        val parts = ArrayList<Pair<File, Long>>(partArray.length())
        var sum = 0L
        for (i in 0 until partArray.length()) {
            val item = partArray.getJSONObject(i)
            val name = item.getString("name")
            require(name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')) {
                "分卷文件名无效"
            }
            val part = File(parent, name).canonicalFile
            require(part.parentFile == parent && part.isFile && part.canRead()) { "缺少或无法读取分卷：$name" }
            val size = item.getLong("size")
            require(size >= 0L && part.length() == size) { "分卷大小不匹配：$name" }
            sum = Math.addExact(sum, size)
            parts += part to size
        }
        require(sum == expectedSize) { "分卷总大小与清单不一致" }
        val output = File(parent, safeName)
        require(!output.exists()) { "输出文件已存在：${output.name}" }
        val temp = File(parent, ".${safeName}.${UUID.randomUUID()}.partial")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        var published = false
        try {
            FileOutputStream(temp).use { raw ->
                BufferedOutputStream(raw, BUFFER_SIZE).use { out ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    parts.forEachIndexed { index, (part, partSize) ->
                        checkCancelled(isCancelled)
                        BufferedInputStream(FileInputStream(part), BUFFER_SIZE).use { input ->
                            var partRead = 0L
                            while (true) {
                                checkCancelled(isCancelled)
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                out.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                partRead += read
                                total += read
                                val percent = if (expectedSize == 0L) 100 else ((total * 100L) / expectedSize).toInt().coerceIn(0, 99)
                                onProgress(percent, "合并分卷 ${index + 1}/${parts.size} · ${formatBytes(total)} / ${formatBytes(expectedSize)}")
                            }
                            require(partRead == partSize) { "分卷读取不完整：${part.name}" }
                        }
                    }
                    out.flush()
                    raw.fd.sync()
                }
            }
            checkCancelled(isCancelled)
            require(total == expectedSize) { "合并文件大小不匹配" }
            val hash = digest.digest().toHex()
            require(hash == expectedHash) { "SHA-256 校验失败，未生成输出文件" }
            Files.move(temp.toPath(), output.toPath())
            published = true
            onProgress(100, "合并完成，SHA-256 校验通过")
            return Result(output, parts.size, total, hash)
        } catch (error: Throwable) {
            runCatching { temp.delete() }
            if (published) runCatching { output.delete() }
            throw error
        }
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("文件分卷任务已取消")
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun formatBytes(value: Long): String {
        if (value < 1024L) return "$value B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var size = value.toDouble()
        var index = -1
        do { size /= 1024.0; index++ } while (size >= 1024.0 && index < units.lastIndex)
        return String.format(Locale.ROOT, "%.2f %s", size, units[index])
    }
}
