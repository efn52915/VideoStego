package com.example.videostego.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

class PrivacyVaultCryptoTest {
    private fun tempDir(): File = Files.createTempDirectory("vault-crypto-test").toFile()

    private fun testKey() = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")

    @Test
    fun encryptAndDecryptPreserveEmptySmallAndLargeFiles() {
        val dir = tempDir()
        try {
            val samples = listOf(
                ByteArray(0),
                "中文文件名与内容🙂".toByteArray(Charsets.UTF_8),
                ByteArray(2 * 1024 * 1024 + 137) { (it * 31).toByte() }
            )
            samples.forEachIndexed { index, bytes ->
                val source = File(dir, "source-$index.bin")
                val encrypted = File(dir, "encrypted-$index.bin")
                val restored = File(dir, "restored-$index.bin")
                source.writeBytes(bytes)

                PrivacyVaultCrypto.encrypt(source, encrypted, testKey())

                assertTrue(PrivacyVaultCrypto.isEncrypted(encrypted))
                assertFalse(encrypted.readBytes().contentEquals(bytes))

                PrivacyVaultCrypto.decrypt(encrypted, restored, testKey())
                assertArrayEquals(bytes, restored.readBytes())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun modifiedAuthenticationTagIsRejectedAndPartialOutputRemoved() {
        val dir = tempDir()
        try {
            val source = File(dir, "source.bin").apply { writeBytes(ByteArray(700_000) { it.toByte() }) }
            val encrypted = File(dir, "encrypted.bin")
            val restored = File(dir, "restored.bin")
            PrivacyVaultCrypto.encrypt(source, encrypted, testKey())

            val damaged = encrypted.readBytes()
            damaged[damaged.lastIndex] = (damaged.last().toInt() xor 0x40).toByte()
            encrypted.writeBytes(damaged)

            val result = runCatching { PrivacyVaultCrypto.decrypt(encrypted, restored, testKey()) }
            assertTrue("Tampered ciphertext must fail authentication", result.isFailure)
            assertFalse("Unauthenticated plaintext must not remain on disk", restored.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun truncatedEncryptedFileIsRejected() {
        val dir = tempDir()
        try {
            val source = File(dir, "source.bin").apply { writeBytes("secret".toByteArray()) }
            val encrypted = File(dir, "encrypted.bin")
            val restored = File(dir, "restored.bin")
            PrivacyVaultCrypto.encrypt(source, encrypted, testKey())

            encrypted.writeBytes(encrypted.readBytes().copyOf(10))
            val result = runCatching { PrivacyVaultCrypto.decrypt(encrypted, restored, testKey()) }

            assertTrue(result.isFailure)
            assertFalse(restored.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
