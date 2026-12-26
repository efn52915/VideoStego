package com.example.videostego.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Authenticated, encrypted index for SGCM0003 per-file payloads. */
internal object ResumableAeadManifest {
    private val MAGIC = "SG3MAN01".toByteArray(StandardCharsets.US_ASCII)
    private const val VERSION = 1
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val MAX_ENTRIES = 100_000
    private const val MAX_PATH_BYTES = 4096
    private const val MAX_PAYLOAD_NAME_BYTES = 128
    private const val MAX_MANIFEST_BYTES = 64 * 1024 * 1024

    data class Entry(
        val relativePath: String,
        val payloadName: String,
        val size: Long,
        val modifiedMillis: Long,
        val sha256: ByteArray
    )

    fun encode(entries: List<Entry>, archiveId: ByteArray, key: SecretKeySpec): ByteArray {
        validateArchiveId(archiveId)
        validateKey(key)
        validateEntries(entries)
        val plain = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeInt(VERSION)
                out.writeInt(entries.size)
                entries.forEach { entry ->
                    writeUtf8(out, entry.relativePath, MAX_PATH_BYTES)
                    writeUtf8(out, entry.payloadName, MAX_PAYLOAD_NAME_BYTES)
                    out.writeLong(entry.size)
                    out.writeLong(entry.modifiedMillis)
                    out.write(entry.sha256)
                }
            }
            bytes.toByteArray()
        }
        if (plain.size > MAX_MANIFEST_BYTES) throw IOException("清单超过大小限制")
        val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
        val aad = aad(archiveId)
        val manifestKey = deriveManifestKey(key)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, manifestKey, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            val encrypted = cipher.doFinal(plain)
            try {
                ByteArrayOutputStream(MAGIC.size + archiveId.size + nonce.size + 4 + encrypted.size).use { bytes ->
                    DataOutputStream(bytes).use { out ->
                        out.write(MAGIC)
                        out.write(archiveId)
                        out.write(nonce)
                        out.writeInt(encrypted.size)
                        out.write(encrypted)
                    }
                    bytes.toByteArray()
                }
            } finally { encrypted.fill(0) }
        } finally {
            plain.fill(0)
            nonce.fill(0)
            aad.fill(0)
            manifestKey.encoded.fill(0)
        }
    }

    fun archiveId(encoded: ByteArray): ByteArray {
        if (encoded.size < MAGIC.size + 16 + NONCE_BYTES + 4 + TAG_BYTES || encoded.size > MAX_MANIFEST_BYTES + 128) {
            throw IOException("清单长度无效")
        }
        val input = DataInputStream(ByteArrayInputStream(encoded))
        val magic = ByteArray(MAGIC.size).also(input::readFully)
        if (!MessageDigest.isEqual(magic, MAGIC)) throw IOException("清单格式不支持")
        return ByteArray(16).also(input::readFully)
    }

    fun decode(encoded: ByteArray, expectedArchiveId: ByteArray, key: SecretKeySpec): List<Entry> {
        validateArchiveId(expectedArchiveId)
        validateKey(key)
        if (encoded.size < MAGIC.size + 16 + NONCE_BYTES + 4 + TAG_BYTES || encoded.size > MAX_MANIFEST_BYTES + 128) {
            throw IOException("清单长度无效")
        }
        val input = DataInputStream(ByteArrayInputStream(encoded))
        val magic = ByteArray(MAGIC.size).also(input::readFully)
        if (!MessageDigest.isEqual(magic, MAGIC)) throw IOException("清单格式不支持")
        val archiveId = ByteArray(16).also(input::readFully)
        if (!MessageDigest.isEqual(archiveId, expectedArchiveId)) throw IOException("清单所属归档不匹配")
        val nonce = ByteArray(NONCE_BYTES).also(input::readFully)
        val encryptedLength = input.readInt()
        if (encryptedLength < TAG_BYTES || encryptedLength > MAX_MANIFEST_BYTES + TAG_BYTES || encryptedLength != input.available()) {
            throw IOException("清单密文长度无效")
        }
        val encrypted = ByteArray(encryptedLength).also(input::readFully)
        val aad = aad(archiveId)
        val manifestKey = deriveManifestKey(key)
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, manifestKey, GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(encrypted)
        } catch (e: Exception) {
            throw IOException("清单认证失败", e)
        } finally {
            nonce.fill(0)
            encrypted.fill(0)
            aad.fill(0)
            archiveId.fill(0)
            manifestKey.encoded.fill(0)
        }
        return try {
            if (plain.size > MAX_MANIFEST_BYTES) throw IOException("清单明文超过大小限制")
            val data = DataInputStream(ByteArrayInputStream(plain))
            if (data.readInt() != VERSION) throw IOException("清单版本不支持")
            val count = data.readInt()
            if (count !in 0..MAX_ENTRIES) throw IOException("清单文件数量无效")
            val result = ArrayList<Entry>(count)
            repeat(count) {
                val path = readUtf8(data, MAX_PATH_BYTES)
                val payload = readUtf8(data, MAX_PAYLOAD_NAME_BYTES)
                val size = data.readLong()
                val modified = data.readLong()
                val digest = ByteArray(32).also(data::readFully)
                result += Entry(path, payload, size, modified, digest)
            }
            if (data.available() != 0) throw IOException("清单包含多余数据")
            validateEntries(result)
            result
        } catch (e: EOFException) {
            throw IOException("清单数据不完整", e)
        } finally {
            plain.fill(0)
        }
    }

    private fun validateEntries(entries: List<Entry>) {
        if (entries.size > MAX_ENTRIES) throw IOException("清单文件数量超限")
        val paths = HashSet<String>(entries.size)
        val payloads = HashSet<String>(entries.size)
        entries.forEach { entry ->
            val path = entry.relativePath
            if (path.isBlank() || path.length > MAX_PATH_BYTES || path.startsWith('/') || path.startsWith('\\') ||
                path.contains('\\') || path.split('/').any { it.isEmpty() || it == "." || it == ".." } ||
                path.contains(':') || path.any { it.code < 0x20 }
            ) throw IOException("清单包含不安全路径")
            if (!paths.add(path)) throw IOException("清单包含重复路径")
            if (!entry.payloadName.matches(Regex("[A-Za-z0-9_-]{1,128}\\.sgcm3"))) {
                throw IOException("清单负载名称无效")
            }
            if (!payloads.add(entry.payloadName)) throw IOException("清单包含重复负载")
            if (entry.size < 0L || entry.modifiedMillis < 0L || entry.sha256.size != 32) {
                throw IOException("清单文件元数据无效")
            }
        }
        paths.forEach { path ->
            if (paths.any { other -> other != path && other.startsWith(path + "/") }) {
                throw IOException("清单路径存在文件/目录前缀冲突")
            }
        }
    }

    private fun writeUtf8(out: DataOutputStream, value: String, maxBytes: Int) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > maxBytes) throw IOException("清单文本字段长度无效")
        out.writeInt(bytes.size)
        out.write(bytes)
        bytes.fill(0)
    }

    private fun readUtf8(input: DataInputStream, maxBytes: Int): String {
        val size = input.readInt()
        if (size !in 1..maxBytes || size > input.available()) throw IOException("清单文本字段长度无效")
        val bytes = ByteArray(size).also(input::readFully)
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            throw IOException("清单文本编码无效", e)
        } finally { bytes.fill(0) }
    }

    private fun validateArchiveId(value: ByteArray) {
        require(value.size == 16) { "归档 ID 长度无效" }
    }

    private fun validateKey(key: SecretKeySpec) {
        require(key.algorithm.equals("AES", true) && key.encoded.size in setOf(16, 24, 32)) { "AES 密钥无效" }
    }

    private fun deriveManifestKey(masterKey: SecretKeySpec): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        val raw = masterKey.encoded
        return try {
            mac.init(SecretKeySpec(raw, "HmacSHA256"))
            SecretKeySpec(mac.doFinal("SGCM0003-MANIFEST-KEY".toByteArray(StandardCharsets.US_ASCII)), "AES")
        } finally { raw.fill(0) }
    }

    private fun aad(archiveId: ByteArray): ByteArray = MAGIC + byteArrayOf(0, 0, 0, VERSION.toByte()) + archiveId
}
