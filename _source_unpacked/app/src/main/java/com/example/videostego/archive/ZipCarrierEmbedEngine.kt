package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.example.videostego.core.DirectZipWriter
import com.example.videostego.core.Sgcm4Engine
import com.example.videostego.core.AsyncArgon2KeyDerivation
import com.example.videostego.core.AtomicFileCommit
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.zip.*
import javax.crypto.spec.SecretKeySpec

/** ZIP/APK carrier embed engine, independent from Activity and suitable for WorkManager. */
internal object ZipCarrierEmbedEngine {
    const val PAYLOAD_ENTRY = "META-INF/.videostego/hidden-payload.vdsteg"
    private val FORMAT_MAGIC = "SGCM0002".toByteArray(Charsets.US_ASCII)

    data class Progress(val percent: Int, val detail: String, val completedBytes: Long = 0L, val totalBytes: Long = 0L)

    fun embed(
        carrier: File,
        hiddenFiles: List<File>,
        output: File,
        password: CharArray,
        tag: String,
        hashIterations: Int,
        bufferSize: Int = com.example.videostego.core.DevicePerformanceProfile.resolveRuntimeBufferSize(16 * 1024 * 1024),
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit,
        preEncryptedPayload: File? = null
    ) {
        require(carrier.isFile && hasZipSignature(carrier)) { "ZIP 载体无效：未找到有效的 ZIP 文件头" }
        require(hiddenFiles.isNotEmpty()) { "请先选择要隐藏的文件" }
        require(tag.toByteArray(Charsets.UTF_8).size == 6) { "暗号必须是6字节" }
        val names = HashSet<String>()
        val hiddenLimit = ArchiveSafetyPolicy.MAX_TOTAL_BYTES + if (preEncryptedPayload != null) 256L * 1024L * 1024L else 0L
        var hiddenTotal = 0L
        hiddenFiles.forEach {
            require(it.isFile && it.length() > 0L) { "隐藏源文件不存在或为空：${it.name}" }
            if (preEncryptedPayload == null) {
                ArchiveSafetyPolicy.validateDeclaredSize(it.length(), "隐藏文件 ${it.name}")
            } else if (it.length() > hiddenLimit) {
                throw IOException("SGCM0003 加密负载超过安全处理上限")
            }
            if (it.length() > hiddenLimit - hiddenTotal) throw IOException("隐藏文件总量超过安全处理上限")
            hiddenTotal += it.length()
            require(names.add(it.name)) { "所选隐藏文件存在同名文件：${it.name}" }
        }
        val expectedNames = HashSet<String>()
        val seenNames = HashSet<String>()
        var validatedEntryCount = 0
        val stagedOutput = AtomicFileCommit.createSiblingTemp(output, "zip_output_")
        // Start Argon2id before traversing/copying the carrier archive so CPU work overlaps I/O.
        val directSalt = if (preEncryptedPayload == null) ByteArray(16).also { SecureRandom().nextBytes(it) } else null
        val directIv = if (preEncryptedPayload == null) ByteArray(12).also { SecureRandom().nextBytes(it) } else null
        val directKeyDerivation = if (directSalt != null && directIv != null) {
            AsyncArgon2KeyDerivation(password, directSalt, hashIterations)
        } else null
        try {
            if (preEncryptedPayload != null) {
                if (!preEncryptedPayload.isFile || preEncryptedPayload.length() <= 0L) throw IOException("SGCM0003 负载文件无效")
            }

            ZipFile(carrier).use { source ->
                // Validate and copy in one source-archive pass. This avoids reopening large APKs
                // just to repeat central-directory enumeration before the actual rewrite.
                DirectZipWriter(stagedOutput, minOf(bufferSize, 4 * 1024 * 1024)).use { out ->
                    out.copyEntriesFrom(
                        source = source,
                        excludeName = PAYLOAD_ENTRY,
                        isCancelled = isCancelled,
                        onEntryValidated = { entry ->
                            ArchiveSafetyPolicy.validateEntryCount(++validatedEntryCount, "原始 ZIP 载体")
                            ArchiveSafetyPolicy.validateDeclaredSize(entry.size, "ZIP 条目 ${entry.name}")
                            if (entry.name != PAYLOAD_ENTRY) {
                                if (!seenNames.add(entry.name)) {
                                    throw IOException("原 ZIP 包含重复条目名称，无法安全重写：${entry.name}")
                                }
                                expectedNames.add(entry.name)
                            }
                        },
                        onEntryCopied = { copied, totalEntries, _, _ ->
                            val entryPercent = (1 + copied.toDouble() / totalEntries.coerceAtLeast(1) * 4).toInt().coerceIn(1, 5)
                            onProgress(Progress(entryPercent, "正在保留原 ZIP 内容（$copied/$totalEntries 项）"))
                        }
                    )
                    out.addStoredEntry(PAYLOAD_ENTRY) { entryOut ->
                        if (preEncryptedPayload != null) {
                            val buf = ByteArray(1024 * 1024)
                            FileInputStream(preEncryptedPayload).use { input ->
                                var payloadCopied = 0L
                                val totalLen = preEncryptedPayload.length().coerceAtLeast(1L)
                                var lastEmit = 0L
                                try {
                                    while (true) {
                                        checkCancelled(isCancelled)
                                        val n = input.read(buf); if (n < 0) break
                                        if (n > 0) {
                                            entryOut.write(buf, 0, n)
                                            payloadCopied += n
                                            val now = System.currentTimeMillis()
                                            if (lastEmit == 0L || now - lastEmit >= 80L || payloadCopied >= totalLen) {
                                                lastEmit = now
                                                val payloadPercent = (6 + payloadCopied.toDouble() / totalLen * 92).toInt().coerceIn(6, 98)
                                                onProgress(Progress(payloadPercent, "正在写入加密负载（${payloadCopied / (1024 * 1024)} / ${(totalLen + 1024 * 1024 - 1) / (1024 * 1024)} MB）", payloadCopied, totalLen))
                                            }
                                        }
                                    }
                                } finally { buf.fill(0) }
                            }
                        } else {
                            val salt = directSalt ?: throw IOException("SGCM0004 salt 未初始化")
                            val iv = directIv ?: throw IOException("SGCM0004 nonce 未初始化")
                            val totalHidden = hiddenFiles.sumOf { it.length() }.coerceAtLeast(1L)
                            val cfg = Sgcm4Engine.autoConfig()
                            val key: SecretKeySpec = directKeyDerivation?.await(isCancelled)
                                ?: throw IOException("SGCM0004 密钥初始化任务缺失")
                            onProgress(Progress(6, "SGCM0004 极速直写（${cfg.chunkSize / (1024 * 1024)}MB×${cfg.threads}线程）写入 ${hiddenFiles.first().name}…", 0L, totalHidden))
                            entryOut.write(salt); entryOut.write(iv)
                            val payloadLength = Sgcm4Engine.encryptAndPack(
                                    hiddenFiles = hiddenFiles,
                                    target = entryOut,
                                    key = key,
                                    baseIv = iv,
                                    config = cfg,
                                    isCancelled = isCancelled,
                                    onProgress = { done, total, name ->
                                        val pct = (6 + done.toDouble() / total.coerceAtLeast(1L) * 92).toInt().coerceIn(6, 98)
                                        onProgress(Progress(pct, "SGCM0004 写入 $name（${done / (1024 * 1024)} / ${(total + 1024 * 1024 - 1) / (1024 * 1024)} MB）", done, total))
                                    }
                                )
                            entryOut.write(tag.toByteArray(Charsets.UTF_8))
                            entryOut.write(byteArrayOf(0x43, 0x47))
                            entryOut.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(payloadLength).array())
                        }
                    }
                    out.finish()
                }
            }
            onProgress(Progress(98, "ZIP 已写入，正在校验归档"))
            verifyOutput(stagedOutput, expectedNames)
            AtomicFileCommit.commit(stagedOutput, output)
            onProgress(Progress(99, "ZIP 完整性校验通过"))
        } finally {
            directKeyDerivation?.close()
            directSalt?.fill(0)
            directIv?.fill(0)
            stagedOutput.delete()
        }
    }

    private fun verifyOutput(output: File, expectedNames: Set<String>) {
        ZipFile(output).use { dst ->
            val names = HashSet<String>(); var payloadCount = 0
            val entries = dst.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!names.add(entry.name)) throw IOException("输出 ZIP 出现重复条目：${entry.name}")
                if (entry.name == PAYLOAD_ENTRY) payloadCount++
            }
            val retainedNames = names.filter { it != PAYLOAD_ENTRY }.toSet()
            if (retainedNames != expectedNames || payloadCount != 1) throw IOException("输出 ZIP 条目完整性校验失败")
            val payload = dst.getEntry(PAYLOAD_ENTRY) ?: throw IOException("隐藏载荷条目缺失")
            if (payload.size == 0L) throw IOException("隐藏载荷条目为空")
        }
    }

    private fun hasZipSignature(file: File): Boolean = FileInputStream(file).use { input ->
        val b = ByteArray(4); input.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4b.toByte() &&
            ((b[2] == 0x03.toByte() && b[3] == 0x04.toByte()) || (b[2] == 0x05.toByte() && b[3] == 0x06.toByte()) || (b[2] == 0x07.toByte() && b[3] == 0x08.toByte()))
    }
    private fun checkCancelled(cancelled: () -> Boolean) { if (cancelled()) throw java.util.concurrent.CancellationException("用户取消了 ZIP 隐藏任务") }
    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count = 0L; private set
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    }
    private class NonClosingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        override fun close() { flush() }
    }
}
