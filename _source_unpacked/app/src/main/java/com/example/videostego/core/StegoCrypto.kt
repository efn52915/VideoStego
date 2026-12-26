package com.example.videostego.core

import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 与 Activity 解耦的隐写加密组件。
 * SGCM0002 使用 Argon2id + 独立认证的 1MiB AES-GCM 数据块；
 * SGCM0001/无版本标记旧文件继续使用 PBKDF2-HMAC-SHA256。
 * 分块头、nonce 派生及 AAD 均保持既有字节布局，确保历史文件兼容。
 */
object StegoCrypto {
    fun deriveKey(password: String, salt: ByteArray, iterations: Int, useArgon2id: Boolean = true): SecretKeySpec {
        val chars = password.toCharArray()
        return deriveKey(chars, salt, iterations, useArgon2id, clearPassword = true)
    }

    fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        useArgon2id: Boolean = true,
        clearPassword: Boolean = false
    ): SecretKeySpec {
        require(salt.size >= 16) { "密钥 salt 长度无效" }
        val working = password.copyOf()
        try {
            val raw = if (useArgon2id) {
                StegoProEngine.deriveArgon2id(working, salt)
            } else {
                val spec = PBEKeySpec(working, salt, iterations.coerceAtLeast(1), 256)
                try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
                finally { spec.clearPassword() }
            }
            return try { SecretKeySpec(raw, "AES") } finally { raw.fill(0) }
        } finally {
            working.fill('\u0000')
            if (clearPassword) password.fill('\u0000')
        }
    }

    fun deriveBundleKey(
        password: CharArray,
        tag: String,
        salt: ByteArray,
        iterations: Int,
        clearPassword: Boolean = false
    ): SecretKeySpec {
        val tagChars = tag.toCharArray()
        val combined = CharArray(password.size + 1 + tagChars.size)
        try {
            password.copyInto(combined, destinationOffset = 0)
            combined[password.size] = '\u0000'
            tagChars.copyInto(combined, destinationOffset = password.size + 1)
            return deriveKey(combined, salt, iterations, useArgon2id = true, clearPassword = true)
        } finally {
            tagChars.fill('\u0000')
            combined.fill('\u0000')
            if (clearPassword) password.fill('\u0000')
        }
    }

    class ChunkedGcmOutputStream(
        private val target: OutputStream,
        private val key: SecretKeySpec,
        baseIv: ByteArray
    ) : OutputStream() {
        // Keep a private nonce copy: callers may reuse or clear their header buffer.
        private val baseIv = baseIv.copyOf().also { require(it.size == 12) { "AES-GCM nonce长度错误" } }
        private val chunkSize = 1024 * 1024
        private val buffer = ByteArray(chunkSize)
        // 复用输出密文缓冲与长度头缓冲，避免每 1 MiB 分配新数组导致数 GB 的 GC 停顿
        private val cipherBuffer = ByteArray(chunkSize + 64)
        private val lenHeader = ByteArray(4)
        private val nonceBuffer = ByteArray(12)
        private val aadBuffer = ByteArray(12)
        private var buffered = 0
        private var chunkIndex = 0L
        private var closed = false
        // Cipher 实例复用，避免每个 1MiB 数据块都重新执行 getInstance。
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        override fun write(value: Int) {
            ensureOpen()
            buffer[buffered++] = value.toByte()
            if (buffered == chunkSize) writeChunk()
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            ensureOpen()
            if (offset < 0 || length < 0 || offset + length > bytes.size) {
                throw IndexOutOfBoundsException()
            }
            var pos = offset
            var left = length
            while (left > 0) {
                val amount = minOf(left, chunkSize - buffered)
                System.arraycopy(bytes, pos, buffer, buffered, amount)
                buffered += amount
                pos += amount
                left -= amount
                if (buffered == chunkSize) writeChunk()
            }
        }

        private fun writeChunk() {
            if (buffered <= 0) return
            if (chunkIndex > 0xffffffffL) throw IOException("加密数据块数量超出限制")
            System.arraycopy(baseIv, 0, nonceBuffer, 0, 12)
            val baseCounter = ((baseIv[8].toInt() and 0xff) shl 24) or
                ((baseIv[9].toInt() and 0xff) shl 16) or
                ((baseIv[10].toInt() and 0xff) shl 8) or
                (baseIv[11].toInt() and 0xff)
            val mixed = baseCounter xor chunkIndex.toInt()
            nonceBuffer[8] = (mixed ushr 24).toByte()
            nonceBuffer[9] = (mixed ushr 16).toByte()
            nonceBuffer[10] = (mixed ushr 8).toByte()
            nonceBuffer[11] = mixed.toByte()

            val idx = chunkIndex.toInt()
            aadBuffer[0] = 0x53; aadBuffer[1] = 0x47; aadBuffer[2] = 0x43; aadBuffer[3] = 0x4d
            aadBuffer[4] = (idx ushr 24).toByte()
            aadBuffer[5] = (idx ushr 16).toByte()
            aadBuffer[6] = (idx ushr 8).toByte()
            aadBuffer[7] = idx.toByte()
            aadBuffer[8] = (buffered ushr 24).toByte()
            aadBuffer[9] = (buffered ushr 16).toByte()
            aadBuffer[10] = (buffered ushr 8).toByte()
            aadBuffer[11] = buffered.toByte()

            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonceBuffer))
            cipher.updateAAD(aadBuffer)
            val encLen = cipher.doFinal(buffer, 0, buffered, cipherBuffer, 0)

            lenHeader[0] = (buffered ushr 24).toByte()
            lenHeader[1] = (buffered ushr 16).toByte()
            lenHeader[2] = (buffered ushr 8).toByte()
            lenHeader[3] = buffered.toByte()
            target.write(lenHeader, 0, 4)
            target.write(cipherBuffer, 0, encLen)
            chunkIndex++
            buffered = 0
        }

        override fun flush() {
            ensureOpen()
            target.flush()
        }

        override fun close() {
            if (closed) return
            try {
                writeChunk()
                // 0长度记录表示数据块结束。
                target.write(byteArrayOf(0, 0, 0, 0))
                target.flush()
            } finally {
                closed = true
                buffer.fill(0)
                cipherBuffer.fill(0)
                nonceBuffer.fill(0)
                aadBuffer.fill(0)
                baseIv.fill(0)
                buffered = 0
            }
        }

        private fun ensureOpen() {
            if (closed) throw IOException("加密输出流已关闭")
        }
    }

    class ChunkedGcmInputStream(
        input: InputStream,
        private val key: SecretKeySpec,
        baseIv: ByteArray
    ) : InputStream() {
        // Do not retain the caller's mutable IV array.
        private val baseIv = baseIv.copyOf().also { require(it.size == 12) { "AES-GCM nonce长度错误" } }
        private val source = DataInputStream(input)
        private val chunkSize = 1024 * 1024
        private var chunkIndex = 0L
        private var current = ByteArray(0)
        private var position = 0
        private var finished = false
        private var closed = false
        // 与输出端一样复用 Cipher；每块仍使用独立 nonce 和认证标签。
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        override fun read(): Int {
            val one = ByteArray(1)
            val count = read(one, 0, 1)
            return if (count < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (closed) throw IOException("解密输入流已关闭")
            if (offset < 0 || length < 0 || offset + length > bytes.size) {
                throw IndexOutOfBoundsException()
            }
            if (length == 0) return 0
            if (position >= current.size && !loadNextChunk()) return -1
            val amount = minOf(length, current.size - position)
            System.arraycopy(current, position, bytes, offset, amount)
            position += amount
            return amount
        }

        private fun loadNextChunk(): Boolean {
            if (finished) return false
            // The previous authenticated plaintext block is no longer needed.
            current.fill(0)
            current = ByteArray(0)
            position = 0
            val plainLength = try {
                source.readInt()
            } catch (e: EOFException) {
                throw IOException("分块加密数据意外结束", e)
            }

            if (plainLength == 0) {
                if (source.read() != -1) throw IOException("分块加密数据尾部存在多余内容")
                finished = true
                current = ByteArray(0)
                position = 0
                return false
            }
            if (plainLength < 0 || plainLength > chunkSize) {
                throw IOException("加密数据块长度无效：$plainLength")
            }
            if (chunkIndex > 0xffffffffL) throw IOException("加密数据块数量超出限制")

            val encrypted = ByteArray(plainLength + 16)
            source.readFully(encrypted)
            val nonce = StegoCrypto.makeChunkNonce(baseIv, chunkIndex)
            val aad = StegoCrypto.makeChunkAad(chunkIndex, plainLength)
            current = try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
                cipher.updateAAD(aad)
                cipher.doFinal(encrypted)
            } catch (e: Exception) {
                throw IOException("第 ${chunkIndex + 1} 个数据块认证失败，密码错误或文件已损坏", e)
            } finally {
                encrypted.fill(0)
                nonce.fill(0)
                aad.fill(0)
            }
            if (current.size != plainLength) throw IOException("解密数据块长度不匹配")
            chunkIndex++
            position = 0
            return true
        }

        override fun close() {
            if (closed) return
            closed = true
            current.fill(0)
            current = ByteArray(0)
            position = 0
            baseIv.fill(0)
            source.close()
        }
    }

    private fun makeChunkNonce(baseIv: ByteArray, index: Long): ByteArray {
        if (baseIv.size != 12) throw IOException("AES-GCM nonce长度错误")
        val nonce = baseIv.copyOf()
        val baseCounter = ByteBuffer.wrap(nonce, 8, 4).order(ByteOrder.BIG_ENDIAN).int
        ByteBuffer.wrap(nonce, 8, 4).order(ByteOrder.BIG_ENDIAN)
            .putInt(baseCounter xor index.toInt())
        return nonce
    }

    private fun makeChunkAad(index: Long, plainLength: Int): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(0x5347434D).putInt(index.toInt()).putInt(plainLength).array()
}
