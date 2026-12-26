package com.example.videostego.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resumable, independently authenticated SGCM0003 single-file payload.
 *
 * This is the per-file block engine used by the SGCM0003 archive/bundle and carrier
 * integration. Each nonce index is durably reserved in the authenticated
 * journal BEFORE ciphertext is written, so a crash can never cause an index to be
 * reused when the output is truncated back to its last committed record.
 */
internal object ResumableAeadFile {
    private val MAGIC = "SGCM0003".toByteArray(Charsets.US_ASCII)
    private val END_LABEL = "SGCM0003-END".toByteArray(Charsets.US_ASCII)
    private const val JOURNAL_MAGIC = 0x5347334A // SG3J
    private const val JOURNAL_VERSION = 1
    private const val CHUNK_SIZE = 1024 * 1024
    private const val TAG_BYTES = 16
    private const val HMAC_BYTES = 32
    private const val HEADER_BYTES = 8 + 16 + 8 + 4 + 32
    // Journal records are fixed-size apart from the validated ASCII task id (max 128 bytes).
    private const val MAX_JOURNAL_BYTES = 323
    private const val MAX_DECRYPT_JOURNAL_BYTES = 271

    data class Progress(val completedBytes: Long, val totalBytes: Long)

    fun encrypt(
        source: File,
        destination: File,
        taskId: String,
        key: SecretKeySpec,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Progress) -> Unit = {},
        faultInjector: ((String) -> Unit)? = null,
        syncBatchChunks: Int = 1,
        onSourceDigest: (ByteArray) -> Unit = {}
    ): File {
        require(source.isFile && source.length() >= 0L) { "加密源文件无效" }
        require(taskId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "任务编号无效" }
        require(source.canonicalFile != destination.canonicalFile) { "加密源文件与输出文件不能相同" }
        require(key.algorithm.equals("AES", ignoreCase = true) && key.encoded.size in setOf(16, 24, 32)) {
            "AES 密钥长度无效"
        }
        val parent = destination.absoluteFile.parentFile ?: throw IOException("输出目录无效")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建加密输出目录")
        val part = File(parent, ".${destination.name}.$taskId.sgcm3.part")
        val journal = File(parent, ".${destination.name}.$taskId.sgcm3.resume")
        // SGCM0003 commits the source digest in the header and every AES-GCM block's AAD,
        // so the initial digest pass is required before the first ciphertext block is written.
        // On resume, verifyCommittedPrefix feeds authenticated plaintext into this digest.
        // That avoids reading the same committed source prefix a second time just to rebuild
        // the digest state before appending new encrypted blocks.
        val sourceDigest = digestFile(source, cancelled)
        val macKey = deriveJournalMacKey(key)
        val md = MessageDigest.getInstance("SHA-256")
        // Hash the exact SGCM bytes as they are written. On resume, the same digest is
        // reconstructed from the authenticated committed prefix. This avoids a second
        // full read of a multi-GB ciphertext file after encryption has finished.
        val outputMd = MessageDigest.getInstance("SHA-256")
        try {
            var state = loadJournal(journal, taskId, sourceDigest, macKey)
            if (state?.complete == true) {
                val completed = when {
                    destination.isFile && constantTimeEquals(digestFile(destination, cancelled), state.outputDigest) -> destination
                    part.isFile && constantTimeEquals(digestFile(part, cancelled), state.outputDigest) -> {
                        replaceFile(part, destination)
                        destination
                    }
                    else -> null
                }
                if (completed != null) {
                    onSourceDigest(sourceDigest.copyOf())
                    return completed
                }
                reset(part, journal)
                state = null
            }
            if (state == null || !part.isFile || part.length() < state.committedOutput) {
                reset(part, journal)
                val fresh = newState(taskId, sourceDigest, key)
                RandomAccessFile(part, "rw").use { file ->
                    writeHeader(file, fresh, outputMd)
                    file.fd.sync()
                }
                val initialized = fresh.copy(committedOutput = HEADER_BYTES.toLong())
                state = initialized
                saveJournal(journal, initialized, macKey)
            } else {
                val existingState = checkNotNull(state)
                // Discard bytes that reached storage but were not committed by the journal.
                RandomAccessFile(part, "rw").use { file ->
                    if (file.length() > existingState.committedOutput) file.setLength(existingState.committedOutput)
                }
                if (!verifyCommittedPrefix(part, source, existingState, key, cancelled, md, outputMd)) {
                    md.reset()
                    outputMd.reset()
                    reset(part, journal)
                    val fresh = newState(taskId, sourceDigest, key)
                    RandomAccessFile(part, "rw").use { file ->
                        writeHeader(file, fresh, outputMd)
                        file.fd.sync()
                    }
                    val initialized = fresh.copy(committedOutput = HEADER_BYTES.toLong())
                    state = initialized
                    saveJournal(journal, initialized, macKey)
                } else {
                    state = existingState
                }
            }

            val active = checkNotNull(state)
            val dataKey = deriveArchiveKey(key, active.archiveId)
            var durableState = active
            val buffer = ByteArray(CHUNK_SIZE)
            var total = active.committedPlain
            try {
                FileInputStream(source).use { input ->
                    skipSourcePrefix(input, active.committedPlain, buffer, cancelled)
                    RandomAccessFile(part, "rw").use { output ->
                        output.seek(active.committedOutput)
                        var nextIndex = active.nextNonceIndex
                        val batchLimit = syncBatchChunks.coerceIn(1, 32)
                        while (true) {
                            checkCancelled(cancelled)
                            if (nextIndex > 0xffff_ffffL - batchLimit + 1L) {
                                throw IOException("加密数据块数量超出限制")
                            }
                            // Reserve a nonce range durably before writing any ciphertext in it.
                            // If the process dies mid-batch, the uncommitted output is truncated
                            // and the whole reserved range is skipped on resume: no nonce reuse.
                            val reserved = durableState.copy(nextNonceIndex = nextIndex + batchLimit)
                            saveJournal(journal, reserved, macKey)
                            faultInjector?.invoke("nonce_reserved")
                            var batchChunks = 0
                            var batchPlain = total
                            while (batchChunks < batchLimit) {
                                checkCancelled(cancelled)
                                val count = readChunk(input, buffer, cancelled)
                                if (count < 0) break
                                md.update(buffer, 0, count)
                                val nonceIndex = nextIndex + batchChunks
                                val nonce = makeNonce(active.noncePrefix, nonceIndex)
                                val aad = makeAad(active, nonceIndex, count)
                                val encrypted = try {
                                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                                    cipher.init(Cipher.ENCRYPT_MODE, dataKey, GCMParameterSpec(128, nonce))
                                    cipher.updateAAD(aad)
                                    cipher.doFinal(buffer, 0, count)
                                } finally {
                                    nonce.fill(0)
                                    aad.fill(0)
                                }
                                try {
                                    val recordHeader = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                                        .putInt(nonceIndex.toInt()).putInt(count).array()
                                    output.write(recordHeader)
                                    output.write(encrypted)
                                    outputMd.update(recordHeader)
                                    outputMd.update(encrypted)
                                    recordHeader.fill(0)
                                } finally {
                                    encrypted.fill(0)
                                    buffer.fill(0)
                                }
                                batchPlain += count.toLong()
                                batchChunks++
                                onProgress(Progress(batchPlain, source.length()))
                            }
                            if (batchChunks == 0) {
                                // The final reservation may be unused; keeping it skipped is safe.
                                durableState = reserved
                                break
                            }
                            output.fd.sync()
                            faultInjector?.invoke("block_synced")
                            val committed = reserved.copy(
                                committedPlain = batchPlain,
                                committedOutput = output.filePointer,
                                committedChunks = durableState.committedChunks + batchChunks
                            )
                            saveJournal(journal, committed, macKey)
                            faultInjector?.invoke("block_committed")
                            durableState = committed
                            total = batchPlain
                            nextIndex = reserved.nextNonceIndex
                            if (batchChunks < batchLimit) break
                        }
                    }
                }
                checkCancelled(cancelled)
                val finalDigest = md.digest()
                if (!constantTimeEquals(finalDigest, sourceDigest) || total != source.length()) {
                    finalDigest.fill(0)
                    throw IOException("加密期间源文件发生变化，已拒绝提交")
                }
                onSourceDigest(finalDigest.copyOf())
                finalDigest.fill(0)
                val finalState = durableState
                RandomAccessFile(part, "rw").use { output ->
                    output.seek(finalState.committedOutput)
                    val footerMac = makeFooterMac(dataKey, finalState, total, finalState.committedChunks)
                    val footerRecord = ByteBuffer.allocate(20 + footerMac.size).order(ByteOrder.BIG_ENDIAN)
                        .putInt(-1).putInt(0).putLong(total).putInt(finalState.committedChunks).put(footerMac).array()
                    try {
                        output.write(footerRecord)
                        outputMd.update(footerRecord)
                        output.fd.sync()
                    } finally {
                        footerMac.fill(0)
                        footerRecord.fill(0)
                    }
                    faultInjector?.invoke("footer_synced")
                }
                val completeLength = part.length()
                val outputDigest = outputMd.digest()
                try {
                    val completeState = finalState.copy(
                        committedOutput = completeLength,
                        complete = true,
                        outputDigest = outputDigest
                    )
                    saveJournal(journal, completeState, macKey)
                    faultInjector?.invoke("complete_journal_committed")
                    replaceFile(part, destination)
                    return destination
                } finally { outputDigest.fill(0) }
            } finally {
                buffer.fill(0)
                dataKey.encoded.fill(0)
            }
        } finally {
            macKey.fill(0)
            sourceDigest.fill(0)
        }
    }

    /**
     * Resumable SGCM0003 decryption. The encrypted payload is treated as immutable input;
     * each authenticated plaintext block is synced before its HMAC-protected journal entry
     * is committed. On restart the committed prefix is re-decrypted and compared with the
     * private plaintext part before appending more data.
     */
    fun decryptResumable(
        encryptedFile: File,
        destination: File,
        taskId: String,
        key: SecretKeySpec,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (Progress) -> Unit = {},
        faultInjector: ((String) -> Unit)? = null,
        preserveOnFailure: (Throwable) -> Boolean = { false },
        syncBatchChunks: Int = 1,
        onPlaintextDigest: (ByteArray) -> Unit = {}
    ): File {
        require(taskId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "任务编号无效" }
        require(encryptedFile.isFile && encryptedFile.length() >= HEADER_BYTES + 8L) { "SGCM0003 输入无效" }
        require(key.algorithm.equals("AES", ignoreCase = true) && key.encoded.size in setOf(16, 24, 32)) { "AES 密钥长度无效" }
        if (encryptedFile.canonicalFile == destination.canonicalFile) throw IOException("输入与输出不能相同")
        val parent = destination.absoluteFile.parentFile ?: throw IOException("输出目录无效")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建解密输出目录")
        val part = File(parent, ".${destination.name}.$taskId.sgcm3.decrypt.part")
        val journal = File(parent, ".${destination.name}.$taskId.sgcm3.decrypt.resume")
        // A complete SHA-256 pre-scan of a multi-GB ciphertext followed by a second full
        // decrypt read doubled input I/O. The authenticated SGCM header plus exact file
        // length bind the resume journal to this stream; each committed prefix is re-read,
        // AES-GCM authenticated and compared byte-for-byte with its private plaintext part.
        // The remaining ciphertext is authenticated as it is decrypted.
        val inputIdentity = encryptedInputIdentity(encryptedFile, cancelled)
        val macKey = deriveDecryptJournalMacKey(key)
        var legacyInputDigest: ByteArray? = null
        val plaintextDigest = MessageDigest.getInstance("SHA-256")
        try {
            // Only legacy v1 journals used the expensive whole-ciphertext digest. Retain
            // that scan once for migration; all new v2 checkpoints use the header identity.
            if (readDecryptJournalVersion(journal) == 1) legacyInputDigest = digestFile(encryptedFile, cancelled)
            var state = loadDecryptJournal(journal, taskId, inputIdentity, legacyInputDigest, macKey)
            if (state?.complete == true) {
                // A complete journal can survive the crash between writing the destination
                // and deleting the journal. Re-run authenticated decryption instead of
                // trusting a cached plaintext while the ciphertext may have changed.
                reset(part, journal)
                state = null
            }
            var resumeValid = state != null && part.isFile && part.length() >= state.outputOffset
            if (resumeValid) {
                // A crash may leave a fully synced plaintext block after the last
                // committed journal. Truncate that uncommitted tail before validation.
                RandomAccessFile(part, "rw").use { output ->
                    if (output.length() > state!!.outputOffset) output.setLength(state!!.outputOffset)
                    output.fd.sync()
                }
                resumeValid = verifyDecryptedPrefix(encryptedFile, part, state!!, key, cancelled, plaintextDigest)
            }
            if (!resumeValid) {
                plaintextDigest.reset()
                reset(part, journal)
                RandomAccessFile(part, "rw").use { it.setLength(0L); it.fd.sync() }
                state = DecryptState(taskId, inputIdentity.copyOf(), HEADER_BYTES.toLong(), 0L, 0L, 0, false, ByteArray(32))
                saveDecryptJournal(journal, state, macKey)
            }

            val active = checkNotNull(state)
            RandomAccessFile(encryptedFile, "r").use { input ->
                val header = readHeader(input)
                val dataKey = deriveArchiveKey(key, header.archiveId)
                try {
                    // plaintextDigest already contains the authenticated plaintext prefix
                    // assembled during verifyDecryptedPrefix(); do not read that prefix again.
                    val digest = plaintextDigest
                    input.seek(active.inputOffset)
                    RandomAccessFile(part, "rw").use { output ->
                        output.seek(active.outputOffset)
                        var total = active.outputOffset
                        var records = active.records
                        var previousIndex = active.lastIndex
                        var pendingBatchRecords = 0
                        val batchLimit = syncBatchChunks.coerceIn(1, 32)
                        while (true) {
                            checkCancelled(cancelled)
                            val index = try { input.readInt() } catch (e: EOFException) {
                                throw IOException("SGCM0003 数据意外结束", e)
                            }
                            val length = input.readInt()
                            if (index == -1) {
                                if (length != 0) throw IOException("SGCM0003 结束记录无效")
                                val footerTotal = input.readLong()
                                val footerRecords = input.readInt()
                                val footerMac = ByteArray(HMAC_BYTES).also(input::readFully)
                                val expected = makeFooterMac(dataKey, header, footerTotal, footerRecords)
                                if (!constantTimeEquals(footerMac, expected) || footerTotal != total || footerRecords != records ||
                                    input.filePointer != input.length()) throw IOException("SGCM0003 结束记录认证失败")
                                val actualDigest = digest.digest()
                                val actualCommitment = makeSourceCommitment(dataKey, actualDigest)
                                val valid = constantTimeEquals(actualCommitment, header.sourceCommitment)
                                actualCommitment.fill(0); footerMac.fill(0); expected.fill(0)
                                if (!valid) {
                                    actualDigest.fill(0)
                                    throw IOException("SGCM0003 明文摘要认证失败")
                                }
                                onPlaintextDigest(actualDigest.copyOf())
                                output.fd.sync()
                                faultInjector?.invoke("decrypt_footer_synced")
                                val done = DecryptState(taskId, inputIdentity.copyOf(), input.filePointer, total, records.toLong(), records,
                                    true, actualDigest.copyOf(), previousIndex)
                                actualDigest.fill(0)
                                saveDecryptJournal(journal, done, macKey)
                                faultInjector?.invoke("decrypt_complete_journal")
                                replaceFile(part, destination)
                                journal.delete()
                                onProgress(Progress(total, total))
                                return destination
                            }
                            val unsignedIndex = index.toLong() and 0xffffffffL
                            if (unsignedIndex <= previousIndex || length !in 1..CHUNK_SIZE) throw IOException("SGCM0003 数据块索引或长度无效")
                            val ciphertext = ByteArray(length + TAG_BYTES).also(input::readFully)
                            val nonce = makeNonce(header.noncePrefix, unsignedIndex)
                            val aad = makeAad(header, unsignedIndex, length)
                            val plain = try {
                                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                                cipher.init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, nonce))
                                cipher.updateAAD(aad)
                                cipher.doFinal(ciphertext)
                            } catch (e: Exception) {
                                throw IOException("SGCM0003 第 ${records + 1} 块认证失败", e)
                            } finally { ciphertext.fill(0); nonce.fill(0); aad.fill(0) }
                            try {
                                if (plain.size != length) throw IOException("SGCM0003 解密块长度不匹配")
                                output.write(plain)
                                digest.update(plain)
                                total += plain.size.toLong()
                                records++
                                previousIndex = unsignedIndex
                                pendingBatchRecords++
                                if (pendingBatchRecords >= batchLimit) {
                                    output.fd.sync()
                                    faultInjector?.invoke("decrypt_block_synced")
                                    val committed = DecryptState(taskId, inputIdentity.copyOf(), input.filePointer, total,
                                        records.toLong(), records, false, ByteArray(32), previousIndex)
                                    saveDecryptJournal(journal, committed, macKey)
                                    faultInjector?.invoke("decrypt_block_committed")
                                    pendingBatchRecords = 0
                                }
                                onProgress(Progress(total, -1L))
                            } finally { plain.fill(0) }
                        }
                    }
                } finally { dataKey.encoded.fill(0) }
            }
        } catch (e: CancellationException) {
            throw e // Keep the last synced, journaled prefix for a later retry.
        } catch (e: Throwable) {
            if (!preserveOnFailure(e)) reset(part, journal)
            throw e
        } finally {
            macKey.fill(0)
            inputIdentity.fill(0)
            legacyInputDigest?.fill(0)
        }
    }

    private data class DecryptState(
        val taskId: String,
        val inputDigest: ByteArray,
        val inputOffset: Long,
        val outputOffset: Long,
        val totalPlain: Long,
        val records: Int,
        val complete: Boolean,
        val outputDigest: ByteArray,
        val lastIndex: Long = -1L
    )

    private fun saveDecryptJournal(file: File, state: DecryptState, macKey: ByteArray) {
        val bytes = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(0x53473344) // SG3D
                out.writeInt(2)
                out.writeUTF(state.taskId)
                out.write(state.inputDigest)
                out.writeLong(state.inputOffset)
                out.writeLong(state.outputOffset)
                out.writeLong(state.totalPlain)
                out.writeInt(state.records)
                out.writeBoolean(state.complete)
                out.write(state.outputDigest)
                out.writeLong(state.lastIndex)
            }
            buffer.toByteArray()
        }
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(macKey, "HmacSHA256")) }.doFinal(bytes)
        val all = bytes + mac
        val temp = File(file.parentFile, ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { out -> out.write(all); out.fd.sync() }
            try { Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { if (file.exists()) file.delete(); if (!temp.renameTo(file)) throw IOException("无法提交解密检查点") }
        } finally { bytes.fill(0); mac.fill(0); all.fill(0); temp.delete() }
    }

    private fun readDecryptJournalVersion(file: File): Int? {
        if (!file.isFile) return null
        return try {
            DataInputStream(FileInputStream(file)).use { input ->
                if (input.readInt() != 0x53473344) null else input.readInt()
            }
        } catch (_: Exception) { null }
    }

    /** Hash only the immutable SGCM header and stream length; block/footer authentication
     * validates the actual encrypted content during the decryption pass. */
    private fun encryptedInputIdentity(file: File, cancelled: () -> Boolean): ByteArray {
        checkCancelled(cancelled)
        val md = MessageDigest.getInstance("SHA-256")
        val header = ByteArray(HEADER_BYTES)
        val lengthBytes = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(file.length()).array()
        try {
            RandomAccessFile(file, "r").use { input ->
                readHeader(input)
                input.seek(0L)
                input.readFully(header)
            }
            md.update(header)
            md.update(lengthBytes)
            return md.digest()
        } finally {
            header.fill(0)
            lengthBytes.fill(0)
        }
    }

    private fun loadDecryptJournal(
        file: File,
        taskId: String,
        inputIdentity: ByteArray,
        legacyInputDigest: ByteArray?,
        macKey: ByteArray
    ): DecryptState? {
        val all = readBoundedJournal(file, MAX_DECRYPT_JOURNAL_BYTES) ?: return null
        var payload: ByteArray? = null
        var supplied: ByteArray? = null
        var expected: ByteArray? = null
        return try {
            if (all.size < 4 + 4 + 2 + 32 + 8 * 3 + 4 + 1 + 32 + 8 + HMAC_BYTES) return null
            val payloadBytes = all.copyOfRange(0, all.size - HMAC_BYTES)
            val suppliedBytes = all.copyOfRange(all.size - HMAC_BYTES, all.size)
            payload = payloadBytes
            supplied = suppliedBytes
            val expectedBytes = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(macKey, "HmacSHA256")) }.doFinal(payloadBytes)
            expected = expectedBytes
            if (!constantTimeEquals(suppliedBytes, expectedBytes)) return null
            DataInputStream(ByteArrayInputStream(payloadBytes)).use { input ->
                if (input.readInt() != 0x53473344) return null
                val version = input.readInt()
                if (version !in 1..2) return null
                val id = input.readUTF()
                val digest = ByteArray(32).also(input::readFully)
                val expectedIdentity = if (version == 1) legacyInputDigest else inputIdentity
                val inputOffset = input.readLong(); val outputOffset = input.readLong(); val total = input.readLong()
                val records = input.readInt(); val complete = input.readBoolean()
                val outputDigest = ByteArray(32).also(input::readFully); val lastIndex = input.readLong()
                if (input.available() != 0 || id != taskId || expectedIdentity == null || !constantTimeEquals(digest, expectedIdentity) ||
                    inputOffset < HEADER_BYTES || outputOffset < 0 || total != outputOffset || records < 0 || lastIndex < -1L) return null
                return DecryptState(id, inputIdentity.copyOf(), inputOffset, outputOffset, total, records, complete, outputDigest, lastIndex)
            }
        } catch (_: Exception) {
            null
        } finally {
            all.fill(0)
            payload?.fill(0)
            supplied?.fill(0)
            expected?.fill(0)
        }
    }

    private fun verifyDecryptedPrefix(
        encryptedFile: File,
        part: File,
        state: DecryptState,
        key: SecretKeySpec,
        cancelled: () -> Boolean,
        prefixDigest: MessageDigest
    ): Boolean {
        val dataKey = try {
            RandomAccessFile(encryptedFile, "r").use { input -> deriveArchiveKey(key, readHeader(input).archiveId) }
        } catch (_: Exception) { return false }
        return try {
            RandomAccessFile(encryptedFile, "r").use { input ->
                val header = readHeader(input)
                FileInputStream(part).use { plainInput ->
                    var total = 0L; var records = 0; var previous = -1L
                    while (input.filePointer < state.inputOffset) {
                        checkCancelled(cancelled)
                        val index = input.readInt()
                        val length = input.readInt()
                        val unsignedIndex = index.toLong() and 0xffffffffL
                        if (index == -1 || unsignedIndex <= previous || length !in 1..CHUNK_SIZE) return false
                        val encrypted = ByteArray(length + TAG_BYTES).also(input::readFully)
                        val nonce = makeNonce(header.noncePrefix, unsignedIndex)
                        val aad = makeAad(header, unsignedIndex, length)
                        val decoded = try {
                            Cipher.getInstance("AES/GCM/NoPadding").run {
                                init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, nonce)); updateAAD(aad); doFinal(encrypted)
                            }
                        } finally { encrypted.fill(0); nonce.fill(0); aad.fill(0) }
                        try {
                            val expected = ByteArray(decoded.size)
                            var offset = 0
                            while (offset < expected.size) {
                                val count = plainInput.read(expected, offset, expected.size - offset)
                                if (count < 0) return false
                                offset += count
                            }
                            if (!MessageDigest.isEqual(decoded, expected)) return false
                            // These bytes have both passed AES-GCM authentication and matched
                            // the saved plaintext prefix; reuse them as the final digest state.
                            prefixDigest.update(decoded)
                            total += decoded.size; records++; previous = unsignedIndex
                        } finally { decoded.fill(0) }
                    }
                    // Every plaintext byte read from the part was compared against an
                    // independently AES-GCM-authenticated block above. Length and record
                    // counters prove that the entire committed part was covered, so another
                    // complete SHA-256 read of the part would be redundant disk I/O.
                    input.filePointer == state.inputOffset && total == state.totalPlain && records == state.records &&
                        previous == state.lastIndex && part.length() == state.outputOffset
                }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        finally { dataKey.encoded.fill(0) }
    }

    /** Decrypts to a private sibling .part file and publishes only after all checks pass. */
    fun decrypt(
        encryptedFile: File,
        destination: File,
        key: SecretKeySpec,
        cancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): File {
        val parent = destination.absoluteFile.parentFile ?: throw IOException("输出目录无效")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建解密输出目录")
        val temporary = File(parent, ".${destination.name}.${UUID.randomUUID()}.decrypting")
        try {
            RandomAccessFile(encryptedFile, "r").use { input ->
                val header = readHeader(input)
                val dataKey = deriveArchiveKey(key, header.archiveId)
                try {
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                var records = 0
                var previousIndex = -1L
                FileOutputStream(temporary).use { output ->
                    while (true) {
                        checkCancelled(cancelled)
                        val index = try { input.readInt() } catch (e: EOFException) {
                            throw IOException("SGCM0003 数据意外结束", e)
                        }
                        val length = input.readInt()
                        if (index == -1) {
                            if (length != 0) throw IOException("SGCM0003 结束记录无效")
                            val footerTotal = input.readLong()
                            val footerRecords = input.readInt()
                            val footerMac = ByteArray(HMAC_BYTES).also(input::readFully)
                            val expected = makeFooterMac(dataKey, header, footerTotal, footerRecords)
                            if (!constantTimeEquals(footerMac, expected) || footerTotal != total || footerRecords != records) {
                                throw IOException("SGCM0003 结束记录认证失败")
                            }
                            if (input.filePointer != input.length()) throw IOException("SGCM0003 尾部存在多余数据")
                            val actualDigest = digest.digest()
                            val actualCommitment = makeSourceCommitment(dataKey, actualDigest)
                            val validCommitment = constantTimeEquals(actualCommitment, header.sourceCommitment)
                            actualDigest.fill(0)
                            actualCommitment.fill(0)
                            if (!validCommitment) throw IOException("SGCM0003 明文摘要认证失败")
                            break
                        }
                        val unsignedIndex = index.toLong() and 0xffffffffL
                        if (index == -1 || unsignedIndex <= previousIndex || length !in 1..CHUNK_SIZE) {
                            throw IOException("SGCM0003 数据块索引或长度无效")
                        }
                        val ciphertext = ByteArray(length + TAG_BYTES).also(input::readFully)
                        val nonce = makeNonce(header.noncePrefix, unsignedIndex)
                        val aad = makeAad(header, unsignedIndex, length)
                        val plain = try {
                            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                            cipher.init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, nonce))
                            cipher.updateAAD(aad)
                            cipher.doFinal(ciphertext)
                        } catch (e: Exception) {
                            throw IOException("SGCM0003 第 ${records + 1} 块认证失败", e)
                        } finally {
                            ciphertext.fill(0)
                            nonce.fill(0)
                            aad.fill(0)
                        }
                        try {
                            if (plain.size != length) throw IOException("SGCM0003 解密块长度不匹配")
                            output.write(plain)
                            digest.update(plain)
                            total += plain.size.toLong()
                            records++
                            previousIndex = unsignedIndex
                        } finally { plain.fill(0) }
                    }
                    output.fd.sync()
                }
                } finally { dataKey.encoded.fill(0) }
            }
            replaceFile(temporary, destination)
            return destination
        } catch (e: Throwable) {
            temporary.delete()
            throw e
        }
    }

    private data class State(
        val taskId: String,
        val sourceDigest: ByteArray,
        val archiveId: ByteArray,
        val noncePrefix: ByteArray,
        val committedPlain: Long = 0L,
        val committedOutput: Long = HEADER_BYTES.toLong(),
        val committedChunks: Int = 0,
        val nextNonceIndex: Long = 0L,
        val complete: Boolean = false,
        val outputDigest: ByteArray = ByteArray(32),
        val sourceCommitment: ByteArray = ByteArray(32)
    )

    private fun newState(taskId: String, sourceDigest: ByteArray, masterKey: SecretKeySpec): State {
        val random = SecureRandom()
        val archiveId = ByteArray(16).also(random::nextBytes)
        val dataKey = deriveArchiveKey(masterKey, archiveId)
        return try {
            State(
                taskId = taskId,
                sourceDigest = sourceDigest.copyOf(),
                archiveId = archiveId,
                noncePrefix = ByteArray(8).also(random::nextBytes),
                sourceCommitment = makeSourceCommitment(dataKey, sourceDigest)
            )
        } finally { dataKey.encoded.fill(0) }
    }

    private fun writeHeader(file: RandomAccessFile, state: State, outputDigest: MessageDigest) {
        file.setLength(0L)
        val chunkSizeBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(CHUNK_SIZE).array()
        file.write(MAGIC)
        file.write(state.archiveId)
        file.write(state.noncePrefix)
        file.write(chunkSizeBytes)
        file.write(state.sourceCommitment)
        outputDigest.update(MAGIC)
        outputDigest.update(state.archiveId)
        outputDigest.update(state.noncePrefix)
        outputDigest.update(chunkSizeBytes)
        outputDigest.update(state.sourceCommitment)
        chunkSizeBytes.fill(0)
    }

    private fun readHeader(file: RandomAccessFile): State {
        file.seek(0L)
        val magic = ByteArray(MAGIC.size).also(file::readFully)
        if (!magic.contentEquals(MAGIC)) throw IOException("不支持的加密格式")
        val archive = ByteArray(16).also(file::readFully)
        val nonce = ByteArray(8).also(file::readFully)
        if (file.readInt() != CHUNK_SIZE) throw IOException("SGCM0003 分块参数无效")
        val commitment = ByteArray(32).also(file::readFully)
        return State("", ByteArray(32), archive, nonce, sourceCommitment = commitment)
    }

    private fun makeNonce(prefix: ByteArray, index: Long): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).put(prefix).putInt(index.toInt()).array()

    private fun makeAad(state: State, index: Long, length: Int): ByteArray =
        ByteBuffer.allocate(MAGIC.size + 16 + 32 + 4 + 4).order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC).put(state.archiveId).put(state.sourceCommitment).putInt(index.toInt()).putInt(length).array()

    private fun deriveArchiveKey(masterKey: SecretKeySpec, archiveId: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(masterKey.encoded, "HmacSHA256"))
        mac.update("VideoStego SGCM0003 data key v1".toByteArray(Charsets.US_ASCII))
        val raw = mac.doFinal(archiveId)
        return try { SecretKeySpec(raw, "AES") } finally { raw.fill(0) }
    }

    private fun makeSourceCommitment(dataKey: SecretKeySpec, sourceDigest: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(dataKey.encoded, "HmacSHA256"))
        mac.update("VideoStego SGCM0003 source commitment v1".toByteArray(Charsets.US_ASCII))
        return mac.doFinal(sourceDigest)
    }

    private fun makeFooterMac(key: SecretKeySpec, state: State, total: Long, chunks: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val footerKeyMac = Mac.getInstance("HmacSHA256")
        footerKeyMac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
        val footerKey = footerKeyMac.doFinal("VideoStego SGCM0003 footer v1".toByteArray(Charsets.US_ASCII))
        mac.init(SecretKeySpec(footerKey, "HmacSHA256"))
        footerKey.fill(0)
        mac.update(END_LABEL)
        mac.update(state.archiveId)
        mac.update(state.sourceCommitment)
        mac.update(state.noncePrefix)
        mac.update(ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).putInt(CHUNK_SIZE).putLong(total).putInt(chunks).array())
        return mac.doFinal()
    }

    private fun deriveJournalMacKey(key: SecretKeySpec): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
        return mac.doFinal("VideoStego SGCM0003 journal v1".toByteArray(Charsets.US_ASCII))
    }

    private fun deriveDecryptJournalMacKey(key: SecretKeySpec): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.encoded, "HmacSHA256"))
        return mac.doFinal("VideoStego SGCM0003 decrypt journal v1".toByteArray(Charsets.US_ASCII))
    }

    private fun saveJournal(file: File, state: State, macKey: ByteArray) {
        val bytes = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(JOURNAL_MAGIC)
                out.writeInt(JOURNAL_VERSION)
                out.writeUTF(state.taskId)
                out.write(state.sourceDigest)
                out.write(state.sourceCommitment)
                out.write(state.archiveId)
                out.write(state.noncePrefix)
                out.writeInt(CHUNK_SIZE)
                out.writeLong(state.committedPlain)
                out.writeLong(state.committedOutput)
                out.writeInt(state.committedChunks)
                out.writeLong(state.nextNonceIndex)
                out.writeBoolean(state.complete)
                out.write(state.outputDigest)
            }
            buffer.toByteArray()
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(macKey, "HmacSHA256"))
        val authenticated = bytes + mac.doFinal(bytes)
        val temp = File(file.parentFile, ".${file.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { output -> output.write(authenticated); output.fd.sync() }
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                if (file.exists() && !file.delete()) throw IOException("无法替换加密恢复日志")
                if (!temp.renameTo(file)) throw IOException("无法提交加密恢复日志")
            }
        } finally {
            bytes.fill(0)
            authenticated.fill(0)
            temp.delete()
        }
    }

    private fun readBoundedJournal(file: File, maxBytes: Int): ByteArray? {
        if (!file.isFile) return null
        return try {
            RandomAccessFile(file, "r").use { input ->
                val length = input.length()
                if (length !in 1L..maxBytes.toLong()) return null
                val bytes = ByteArray(length.toInt())
                input.readFully(bytes)
                if (input.read() != -1) {
                    bytes.fill(0)
                    null
                } else bytes
            }
        } catch (_: Exception) { null }
    }

    private fun loadJournal(file: File, taskId: String, sourceDigest: ByteArray, macKey: ByteArray): State? {
        val all = readBoundedJournal(file, MAX_JOURNAL_BYTES) ?: return null
        var payload: ByteArray? = null
        var suppliedMac: ByteArray? = null
        return try {
            if (all.size < 4 + 4 + 32 + HMAC_BYTES) return null
            val payloadBytes = all.copyOfRange(0, all.size - HMAC_BYTES)
            val suppliedMacBytes = all.copyOfRange(all.size - HMAC_BYTES, all.size)
            payload = payloadBytes
            suppliedMac = suppliedMacBytes
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(macKey, "HmacSHA256"))
            if (!constantTimeEquals(suppliedMacBytes, mac.doFinal(payloadBytes))) return null
            DataInputStream(ByteArrayInputStream(payloadBytes)).use { input ->
                if (input.readInt() != JOURNAL_MAGIC || input.readInt() != JOURNAL_VERSION) return null
                val id = input.readUTF()
                val digest = ByteArray(32).also(input::readFully)
                val commitment = ByteArray(32).also(input::readFully)
                val archive = ByteArray(16).also(input::readFully)
                val nonce = ByteArray(8).also(input::readFully)
                val chunkSize = input.readInt()
                val plain = input.readLong()
                val output = input.readLong()
                val chunks = input.readInt()
                val next = input.readLong()
                val complete = input.readBoolean()
                val outputDigest = ByteArray(32).also(input::readFully)
                if (input.available() != 0 || id != taskId || !constantTimeEquals(digest, sourceDigest) ||
                    chunkSize != CHUNK_SIZE || plain < 0L || output < HEADER_BYTES || chunks < 0 || next < 0L ||
                    next > 0x1_0000_0000L || chunks.toLong() > next) return null
                State(id, digest, archive, nonce, plain, output, chunks, next, complete, outputDigest, commitment)
            }
        } catch (_: Exception) {
            null
        } finally {
            all.fill(0)
            payload?.fill(0)
            suppliedMac?.fill(0)
        }
    }

    private fun verifyCommittedPrefix(
        part: File,
        source: File,
        state: State,
        key: SecretKeySpec,
        cancelled: () -> Boolean,
        prefixDigest: MessageDigest,
        outputPrefixDigest: MessageDigest
    ): Boolean {
        val dataKey = deriveArchiveKey(key, state.archiveId)
        return try {
            RandomAccessFile(part, "r").use { input ->
                val header = readHeader(input)
                outputPrefixDigest.update(MAGIC)
                outputPrefixDigest.update(header.archiveId)
                outputPrefixDigest.update(header.noncePrefix)
                outputPrefixDigest.update(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(CHUNK_SIZE).array())
                outputPrefixDigest.update(header.sourceCommitment)
                if (!constantTimeEquals(header.archiveId, state.archiveId) ||
                    !constantTimeEquals(header.noncePrefix, state.noncePrefix) ||
                    !constantTimeEquals(header.sourceCommitment, state.sourceCommitment) ||
                    input.filePointer != HEADER_BYTES.toLong()) return false
                FileInputStream(source).use { sourceInput ->
                    var plainTotal = 0L
                    var recordCount = 0
                    var previous = -1L
                    while (input.filePointer < state.committedOutput) {
                        checkCancelled(cancelled)
                        if (state.committedOutput - input.filePointer < 8L) return false
                        val rawIndex = input.readInt()
                        val index = rawIndex.toLong() and 0xffffffffL
                        val length = input.readInt()
                        if (length !in 1..CHUNK_SIZE || index <= previous || index >= state.nextNonceIndex) return false
                        val recordHeader = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                            .putInt(rawIndex).putInt(length).array()
                        val cipherText = ByteArray(length + TAG_BYTES)
                        input.readFully(cipherText)
                        outputPrefixDigest.update(recordHeader)
                        outputPrefixDigest.update(cipherText)
                        recordHeader.fill(0)
                        val nonce = makeNonce(state.noncePrefix, index)
                        val aad = makeAad(state, index, length)
                        val decrypted = try {
                            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                            cipher.init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, nonce))
                            cipher.updateAAD(aad)
                            cipher.doFinal(cipherText)
                        } finally { cipherText.fill(0); nonce.fill(0); aad.fill(0) }
                        try {
                            val sourceChunk = ByteArray(length)
                            readFully(sourceInput, sourceChunk)
                            val equal = MessageDigest.isEqual(decrypted, sourceChunk)
                            sourceChunk.fill(0)
                            if (!equal) return false
                            // The compared plaintext is exactly the source prefix, in order.
                            // Feed it into the final digest while this validation read is open.
                            prefixDigest.update(decrypted)
                        } finally { decrypted.fill(0) }
                        plainTotal += length
                        recordCount++
                        previous = index
                    }
                    return input.filePointer == state.committedOutput && plainTotal == state.committedPlain &&
                        recordCount == state.committedChunks && (recordCount == 0 || previous < state.nextNonceIndex)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
        finally { dataKey.encoded.fill(0) }
    }

    private fun skipSourcePrefix(
        input: InputStream,
        bytes: Long,
        buffer: ByteArray,
        cancelled: () -> Boolean
    ) {
        var left = bytes
        while (left > 0L) {
            checkCancelled(cancelled)
            val skipped = input.skip(left)
            if (skipped > 0L) {
                left -= skipped
            } else {
                // Defensive fallback for streams whose skip() makes no progress.
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (count < 0) throw IOException("源文件在恢复期间意外缩短")
                if (count == 0) continue
                left -= count
            }
        }
    }

    private fun readChunk(input: InputStream, buffer: ByteArray, cancelled: () -> Boolean): Int {
        var count = 0
        while (count < buffer.size) {
            checkCancelled(cancelled)
            val read = input.read(buffer, count, buffer.size - count)
            if (read < 0) break
            if (read == 0) continue
            count += read
        }
        return if (count == 0) -1 else count
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw EOFException("源文件在恢复时被截断")
            if (count > 0) offset += count
        }
    }

    private fun digestFile(file: File, cancelled: () -> Boolean): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                checkCancelled(cancelled)
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) md.update(buffer, 0, count)
            }
        }
        buffer.fill(0)
        return md.digest()
    }

    private fun reset(part: File, journal: File) {
        if (part.exists() && !part.delete()) throw IOException("无法重置加密暂存文件")
        if (journal.exists() && !journal.delete()) throw IOException("无法重置加密恢复日志")
    }

    private fun replaceFile(source: File, destination: File) {
        try {
            Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            if (destination.exists() && !destination.delete()) throw IOException("无法替换加密输出")
            if (!source.renameTo(destination)) throw IOException("加密结果提交失败")
        }
    }

    private fun checkCancelled(cancelled: () -> Boolean) {
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException("加密任务已取消；安全检查点已保留")
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)
}
