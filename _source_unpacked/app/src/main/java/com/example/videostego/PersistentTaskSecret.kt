package com.example.videostego

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.charset.StandardCharsets
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import androidx.work.Data
import android.util.Base64

/** Encrypts short task secrets before they are persisted in WorkManager's input database. */
internal object PersistentTaskSecret {
    private const val KEY_ALIAS = "hidden_file_manager_task_secret_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    /** New queue protocol: encrypted bytes are stored as one Base64 String under a versioned key. */
    const val KEY_SECRET_V2 = "encrypted_task_secret_v2"

    fun putEncrypted(builder: Data.Builder, password: CharArray) {
        val encrypted = encrypt(password)
        try {
            putEncryptedBytes(builder, encrypted)
        } finally {
            encrypted.fill(0)
        }
    }

    /** Writes already-encrypted bytes using the single versioned WorkManager representation. */
    fun putEncryptedBytes(builder: Data.Builder, encrypted: ByteArray) {
        validatePayload(encrypted, "后台任务密码密文结构无效")
        builder.putString(KEY_SECRET_V2, Base64.encodeToString(encrypted, Base64.NO_WRAP))
    }

    /**
     * Reads values from WorkManager's raw map rather than typed getters. Old app builds
     * wrote this field as ByteArray, while intermediate builds accidentally persisted
     * String[]; calling getByteArray/getString against the wrong stored type throws a
     * ClassCastException before compatibility handling can run.
     */
    fun readEncrypted(data: Data): ByteArray? {
        val values = data.keyValueMap
        val (key, raw) = when {
            values.containsKey(KEY_SECRET_V2) -> KEY_SECRET_V2 to values[KEY_SECRET_V2]
            values.containsKey("encrypted_task_secret") -> "encrypted_task_secret" to values["encrypted_task_secret"]
            else -> return null
        }
        val label = if (key == KEY_SECRET_V2) "后台任务密码" else "旧版后台任务密码"
        val decoded = when (raw) {
            is ByteArray -> raw.copyOf()
            is String -> {
                if (raw.isBlank()) throw IllegalArgumentException("${label}编码为空")
                try { Base64.decode(raw, Base64.DEFAULT) }
                catch (e: IllegalArgumentException) { throw IllegalArgumentException("${label}编码损坏", e) }
            }
            is Array<*> -> {
                if (raw.isEmpty() || raw.any { it !is String }) {
                    throw IllegalArgumentException("${label}数组类型无效")
                }
                val joined = raw.joinToString(separator = "") { it as String }
                if (joined.isBlank()) throw IllegalArgumentException("${label}数组为空")
                try { Base64.decode(joined, Base64.DEFAULT) }
                catch (e: IllegalArgumentException) { throw IllegalArgumentException("${label}数组编码损坏", e) }
            }
            else -> throw IllegalArgumentException(
                "${label}存储类型不支持：${raw?.javaClass?.simpleName ?: "null"}"
            )
        }
        try {
            validatePayload(decoded, "${label}密文结构损坏")
            return decoded
        } catch (error: Throwable) {
            decoded.fill(0)
            throw error
        }
    }

    /** Decrypts a task payload and always wipes the encrypted input buffer. */
    fun decryptAndWipe(payload: ByteArray?): CharArray? {
        if (payload == null) return null
        return try {
            decrypt(payload)
        } finally {
            payload.fill(0)
        }
    }

    fun encrypt(password: CharArray): ByteArray {
        val encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(password))
        val plain = ByteArray(encoded.remaining()).also { encoded.get(it) }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.doFinal(plain)
            val iv = cipher.iv
            require(iv.size in 12..16) { "Android Keystore 返回了无效的 GCM IV" }
            return byteArrayOf(iv.size.toByte()) + iv + encrypted
        } finally {
            plain.fill(0)
            if (encoded.hasArray()) encoded.array().fill(0)
        }
    }

    fun decrypt(payload: ByteArray): CharArray {
        validatePayload(payload, "后台任务密码数据无效")
        val ivLength = payload[0].toInt() and 0xff
        val iv = payload.copyOfRange(1, 1 + ivLength)
        val encrypted = payload.copyOfRange(1 + ivLength, payload.size)
        var plain: ByteArray? = null
        var decoded: CharBuffer? = null
        try {
            plain = Cipher.getInstance(TRANSFORMATION).run {
                init(Cipher.DECRYPT_MODE, getExistingKey(), GCMParameterSpec(TAG_BITS, iv))
                doFinal(encrypted)
            }
            val buffer = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(plain))
            decoded = buffer
            return CharArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            plain?.fill(0)
            iv.fill(0)
            encrypted.fill(0)
            decoded?.let { if (it.hasArray()) it.array().fill('\u0000') }
        }
    }

    /** Validate the stable V1 envelope: one IV-length byte, a 12–16 byte GCM IV,
     * followed by ciphertext and the 16-byte authentication tag. Empty passwords
     * are valid GCM plaintexts and therefore have exactly a 16-byte ciphertext.
     */
    private fun validatePayload(payload: ByteArray, message: String) {
        require(payload.isNotEmpty()) { message }
        val ivLength = payload[0].toInt() and 0xff
        require(ivLength in 12..16 && payload.size >= 1 + ivLength + 16) { message }
    }

    @Synchronized
    private fun getExistingKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(KEY_ALIAS, null) as? SecretKey)
            ?: throw IllegalStateException("后台任务加密密钥不可用，无法解密已保存的密码；为保护任务数据，未自动重建密钥")
    }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
