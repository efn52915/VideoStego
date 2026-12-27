package com.example.videostego.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Slow, salted PIN hashing with transparent migration from the former single SHA-256 hash. */
internal object PinCredentialHasher {
    private const val PREFIX = "pbkdf2-sha256"
    private const val ITERATIONS = 150_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val MIN_ACCEPTED_ITERATIONS = 100_000
    private const val MAX_ACCEPTED_ITERATIONS = 500_000

    fun create(pin: String): Pair<String, String> {
        val saltBytes = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val salt = saltBytes.toHex()
        val derived = derive(pin, saltBytes, ITERATIONS)
        val encoded = PREFIX + "$" + ITERATIONS + "$" + derived.toHex()
        return salt to encoded
    }

    fun verify(pin: String, salt: String, storedHash: String): Boolean {
        val saltBytes = salt.hexToBytes() ?: return false
        if (saltBytes.size != SALT_BYTES) return false
        if (storedHash.startsWith(PREFIX + "$")) {
            val parts = storedHash.split('$')
            if (parts.size != 3) return false
            val iterations = parts[1].toIntOrNull() ?: return false
            if (iterations !in MIN_ACCEPTED_ITERATIONS..MAX_ACCEPTED_ITERATIONS) return false
            val expected = parts[2].hexToBytes() ?: return false
            if (expected.size != KEY_BITS / 8) return false
            val actual = runCatching { derive(pin, saltBytes, iterations) }.getOrNull() ?: return false
            return MessageDigest.isEqual(actual, expected)
        }

        // Legacy format: SHA-256 of salt + colon + PIN. A successful check is upgraded by AppLockManager.
        val legacy = MessageDigest.getInstance("SHA-256")
            .digest((salt + ":" + pin).toByteArray(Charsets.UTF_8))
            .toHex()
        return MessageDigest.isEqual(legacy.toByteArray(Charsets.US_ASCII), storedHash.toByteArray(Charsets.US_ASCII))
    }

    fun needsUpgrade(storedHash: String): Boolean = !storedHash.startsWith(PREFIX + "$")

    private fun derive(pin: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        val value = byte.toInt() and 0xff
        HEX[value ushr 4].toString() + HEX[value and 0x0f]
    }

    private fun String.hexToBytes(): ByteArray? {
        if (isEmpty() || length % 2 != 0 || any { it.digitToIntOrNull(16) == null }) return null
        return ByteArray(length / 2) { index ->
            substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    private const val HEX = "0123456789abcdef"
}
