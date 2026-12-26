package com.example.videostego.core

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/** 第二阶段公共引擎。所有方法均为流式处理，避免把大文件整体载入内存。 */
object StegoProEngine {
    private const val JOURNAL_MAGIC = 0x56535452 // VSTR
    private const val ARGON_MEMORY_KIB = 32 * 1024
    private const val ARGON_ITERATIONS = 3
    private const val ARGON_PARALLELISM = 1

    /** Argon2id v1.3，输出 256-bit AES 密钥。salt 必须是每个负载独立生成的随机值。 */
    fun deriveArgon2id(password: CharArray, salt: ByteArray): ByteArray {
        try {
            require(password.isNotEmpty()) { "密码不能为空" }
            require(salt.size >= 16) { "Argon2id salt 至少需要 16 字节" }
            val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withIterations(ARGON_ITERATIONS)
                .withMemoryAsKB(ARGON_MEMORY_KIB)
                .withParallelism(ARGON_PARALLELISM)
                .withSalt(salt)
                .build()
            try {
                val output = ByteArray(32)
                val generator = Argon2BytesGenerator()
                generator.init(params)
                generator.generateBytes(password, output)
                return output
            } finally {
                params.clear()
            }
        } finally {
            // 无论参数校验或密钥派生是否成功，都清除调用方传入的密码字符数组。
            password.fill('\u0000')
        }
    }

    fun sha256(
        input: InputStream,
        onProgress: ((Long) -> Unit)? = null,
        cancelled: () -> Boolean = { false }
    ): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(chooseBufferSize())
        var total = 0L
        try {
            while (true) {
                if (cancelled() || Thread.currentThread().isInterrupted) {
                    throw java.util.concurrent.CancellationException("SHA-256 校验已取消")
                }
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                digest.update(buffer, 0, count)
                total += count
                onProgress?.invoke(total)
            }
            return digest.digest()
        } finally { buffer.fill(0) }
    }

    fun sha256(file: File, cancelled: () -> Boolean = { false }): ByteArray =
        FileInputStream(file).use { sha256(it, cancelled = cancelled) }
    fun sha256Hex(file: File): String = sha256(file).joinToString("") { "%02x".format(it) }

    /** 与外部清单中的 SHA-256 比对；MessageDigest.isEqual 避免普通字符串逐字符比较。 */
    fun verifySha256(file: File, expectedDigest: ByteArray): Boolean =
        expectedDigest.size == 32 && MessageDigest.isEqual(sha256(file), expectedDigest)

    fun parseSha256Hex(hex: String): ByteArray? {
        if (hex.length != 64 || !hex.matches(Regex("[0-9a-fA-F]{64}"))) return null
        return ByteArray(32) { index -> hex.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
    }

    /** 根据文件大小与当前可用堆内存选择读写缓冲区，不固定占用大块内存。 */
    fun chooseBufferSize(fileSize: Long = 0L, maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Int {
        val freeBudget = (maxHeapBytes / 12).coerceIn(512L * 1024L, 8L * 1024L * 1024L)
        val sizeBudget = when {
            fileSize in 1..(8L * 1024 * 1024) -> 512L * 1024L
            fileSize in (8L * 1024 * 1024 + 1)..(64L * 1024 * 1024) -> 2L * 1024L * 1024L
            else -> 8L * 1024L * 1024L
        }
        return minOf(freeBudget, sizeBudget).toInt().coerceAtLeast(512 * 1024)
    }

    /**
     * 可恢复的文件复制日志。只用于可安全按字节偏移续传的原始文件复制；
     * 不用于跨进程恢复 AES-GCM 分块加密（后者必须同时恢复 nonce/认证块状态）。
     */
    class ResumeJournal(private val journalFile: File) {
        data class State(val sourceLength: Long, val sourceModified: Long, val copiedBytes: Long, val sourceSha256: ByteArray)

        @Synchronized fun save(state: State) {
            require(state.copiedBytes in 0..state.sourceLength)
            val temp = File(journalFile.parentFile ?: File("."), journalFile.name + ".tmp")
            try {
                FileOutputStream(temp).use { fileOut ->
                    DataOutputStream(BufferedOutputStream(fileOut)).use { out ->
                        out.writeInt(JOURNAL_MAGIC)
                        out.writeLong(state.sourceLength)
                        out.writeLong(state.sourceModified)
                        out.writeLong(state.copiedBytes)
                        out.writeInt(state.sourceSha256.size)
                        out.write(state.sourceSha256)
                        out.flush()
                        fileOut.fd.sync()
                    }
                }
                try {
                    Files.move(
                        temp.toPath(), journalFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    // REPLACE_EXISTING is essential here: renameTo() commonly refuses to
                    // replace an existing journal on Android filesystems.
                    Files.move(temp.toPath(), journalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (error: Exception) {
                    throw java.io.IOException("无法提交恢复日志", error)
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }

        @Synchronized fun loadFor(source: File): State? {
            if (!journalFile.isFile) return null
            return try {
                loadFor(source, sha256(source))
            } catch (cancelled: java.util.concurrent.CancellationException) {
                // Cancellation while hashing a large source is not evidence that the
                // checkpoint is corrupt. Preserve the journal and let the caller stop.
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

        @Synchronized internal fun loadFor(source: File, expectedSourceHash: ByteArray): State? {
            if (!journalFile.isFile) return null
            return try {
                DataInputStream(BufferedInputStream(FileInputStream(journalFile))).use { input ->
                    if (input.readInt() != JOURNAL_MAGIC) return null
                    val length = input.readLong()
                    val modified = input.readLong()
                    val copied = input.readLong()
                    val hashLength = input.readInt()
                    if (hashLength != 32) return null
                    val hash = ByteArray(hashLength)
                    input.readFully(hash)
                    if (input.read() != -1 || length != source.length() || modified != source.lastModified() || copied !in 0..length) return null
                    if (!MessageDigest.isEqual(hash, expectedSourceHash)) return null
                    State(length, modified, copied, hash)
                }
            } catch (_: Exception) { null }
        }

        fun clear() { if (journalFile.exists()) journalFile.delete() }
    }

    /** 可恢复的原始文件复制；每 8MiB 原子更新一次日志。加密流本身不应直接调用此方法。 */
    fun copyResumable(
        source: File,
        destination: File,
        journal: ResumeJournal,
        cancelled: () -> Boolean = { false },
        onProgress: ((copied: Long, total: Long) -> Unit)? = null,
        onHashProgress: ((hashed: Long, total: Long) -> Unit)? = null
    ): Long {
        require(source.isFile) { "源文件不存在" }
        val sourceHash = FileInputStream(source).use { input ->
            sha256(input, onProgress = { hashed -> onHashProgress?.invoke(hashed, source.length()) }, cancelled = cancelled)
        }
        val state = journal.loadFor(source, sourceHash)
        var copied = state?.copiedBytes ?: 0L
        if (!destination.exists() || destination.length() < copied) {
            copied = 0L
            if (destination.exists() && !destination.delete()) throw java.io.IOException("无法清理不匹配的续传目标")
        }
        val copiedDigest = MessageDigest.getInstance("SHA-256")
        // A resumed prefix is part of the output and must be included in the digest.
        // Hash only that prefix; newly copied bytes are hashed in the write loop below.
        if (copied > 0L) {
            FileInputStream(destination).use { prefix ->
                val prefixBuffer = ByteArray(chooseBufferSize(source.length()))
                var hashedPrefix = 0L
                while (hashedPrefix < copied) {
                    if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("复制校验已取消")
                    val wanted = minOf(prefixBuffer.size.toLong(), copied - hashedPrefix).toInt()
                    val n = prefix.read(prefixBuffer, 0, wanted)
                    if (n <= 0) throw java.io.IOException("续传目标前缀读取不完整")
                    copiedDigest.update(prefixBuffer, 0, n)
                    hashedPrefix += n
                    onHashProgress?.invoke(hashedPrefix, source.length())
                }
                prefixBuffer.fill(0)
            }
        }
        RandomAccessFile(destination, "rw").use { output ->
            output.setLength(copied)
            output.seek(copied)
            FileInputStream(source).use { input ->
                var skipped = 0L
                while (skipped < copied) {
                    if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("复制任务已取消")
                    val n = input.skip(copied - skipped)
                    if (n <= 0) throw java.io.IOException("源文件无法定位到续传偏移")
                    skipped += n
                }
                val buffer = ByteArray(chooseBufferSize(source.length()))
                var lastCheckpoint = copied
                while (true) {
                    if (cancelled() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException("复制任务已取消")
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    output.write(buffer, 0, n)
                    copiedDigest.update(buffer, 0, n)
                    copied += n
                    onProgress?.invoke(copied, source.length())
                    onHashProgress?.invoke(copied, source.length())
                    if (copied - lastCheckpoint >= 8L * 1024 * 1024) {
                        output.fd.sync()
                        journal.save(ResumeJournal.State(source.length(), source.lastModified(), copied, sourceHash))
                        lastCheckpoint = copied
                    }
                }
                output.fd.sync()
                buffer.fill(0)
            }
        }
        if (copied != source.length()) throw java.io.IOException("复制长度校验失败")
        val destinationHash = copiedDigest.digest()
        if (!MessageDigest.isEqual(sourceHash, destinationHash)) throw java.io.IOException("复制后 SHA-256 校验失败")
        destinationHash.fill(0)
        sourceHash.fill(0)
        journal.clear()
        return copied
    }

    data class CarrierInfo(val type: String, val supported: Boolean, val reason: String)

    /** 以文件签名/结构识别载体，不信任扩展名。 */
    fun detectCarrier(file: File): CarrierInfo {
        if (!file.isFile || file.length() < 4) return CarrierInfo("未知", false, "文件不存在或长度不足")
        FileInputStream(file).use { input ->
            val head = ByteArray(32)
            val n = input.read(head)
            if (n >= 4 && head.copyOfRange(0, 4).contentEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04))) {
                val isVst = try { java.util.zip.ZipFile(file).use { it.getEntry("META-INF/videostego/format.marker") != null } } catch (_: Exception) { false }
                return if (isVst) CarrierInfo("VST", true, "检测到 VIDEOSTEGO 格式标记") else CarrierInfo("ZIP", true, "检测到 ZIP 本地文件头")
            }
            if (n >= 5 && String(head, 0, 5, Charsets.US_ASCII) == "%PDF-")
                return CarrierInfo("PDF", true, "检测到 PDF 文件头")
            if (n >= 8 && String(head, 4, 4, Charsets.US_ASCII) == "ftyp")
                return CarrierInfo("MP4/ISO-BMFF", true, "检测到 ISO-BMFF ftyp Box")
            if (n >= 4 && head[0] == 0x50.toByte() && head[1] == 0x4b.toByte())
                return CarrierInfo("ZIP 类容器", true, "检测到 ZIP 家族签名，需进一步验证")
        }
        return CarrierInfo("通用 VST", true, "未知载体将以 VST 容器封装，不修改原文件内部结构")
    }

    /** SAF URI 持久授权及流访问工具，避免依赖 /storage/emulated/0 的硬编码路径。 */
    object Saf {
        fun persistReadWritePermission(context: Context, uri: Uri, flags: Int) {
            val persistable = flags and (android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            try { context.contentResolver.takePersistableUriPermission(uri, persistable) } catch (_: SecurityException) { }
        }
        fun openInput(resolver: ContentResolver, uri: Uri): InputStream =
            BufferedInputStream(resolver.openInputStream(uri) ?: throw java.io.IOException("无法打开 SAF 文件"), chooseBufferSize())
        fun openOutput(resolver: ContentResolver, uri: Uri): OutputStream =
            BufferedOutputStream(resolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("无法创建 SAF 文件"), chooseBufferSize())
        fun displayName(resolver: ContentResolver, uri: Uri): String? = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    /** 顺序批处理，单任务失败不阻止后续任务；可取消队列中的任务。 */
    class BatchQueue {
        private val executor = Executors.newSingleThreadExecutor()
        private val cancelled = AtomicBoolean(false)
        private val futures = mutableListOf<Future<*>>()
        @Synchronized fun <T> submit(task: Callable<T>): Future<T> {
            check(!cancelled.get()) { "批量队列已取消" }
            val future = executor.submit(Callable {
                if (cancelled.get()) throw java.util.concurrent.CancellationException()
                task.call()
            })
            futures.add(future)
            return future
        }
        @Synchronized fun cancelAll() {
            cancelled.set(true)
            futures.forEach { it.cancel(true) }
            executor.shutdownNow()
        }
        fun shutdown() = executor.shutdown()
    }

    data class Diagnostic(val name: String, val passed: Boolean, val detail: String)
    fun diagnose(file: File): List<Diagnostic> {
        val carrier = detectCarrier(file)
        val readable = file.canRead()
        val writableParent = file.parentFile?.canWrite() ?: false
        val digest = try { sha256Hex(file).take(16) } catch (e: Exception) { "计算失败：${e.javaClass.simpleName}" }
        return listOf(
            Diagnostic("文件可读", readable, if (readable) "可以读取" else "无读取权限"),
            Diagnostic("文件结构", carrier.supported, "${carrier.type}：${carrier.reason}"),
            Diagnostic("输出目录", writableParent, if (writableParent) "父目录可写" else "父目录不可写或由 SAF 管理"),
            Diagnostic("SHA-256", digest.startsWith("计算失败").not(), digest)
        )
    }
}
