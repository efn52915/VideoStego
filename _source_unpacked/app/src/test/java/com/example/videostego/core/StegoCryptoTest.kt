package com.example.videostego.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class StegoCryptoTest {
    private val key = SecretKeySpec(ByteArray(32) { (it * 7 + 3).toByte() }, "AES")
    private val iv = ByteArray(12) { (it + 11).toByte() }

    @Test
    fun chunkedStreamRoundTripsAcrossChunkBoundary() {
        val plain = ByteArray(1024 * 1024 + 37) { (it * 31).toByte() }
        val encrypted = ByteArrayOutputStream()
        StegoCrypto.ChunkedGcmOutputStream(encrypted, key, iv).use { it.write(plain) }

        val decoded = ByteArrayOutputStream()
        StegoCrypto.ChunkedGcmInputStream(ByteArrayInputStream(encrypted.toByteArray()), key, iv).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                decoded.write(buffer, 0, count)
            }
        }
        assertArrayEquals(plain, decoded.toByteArray())
    }

    @Test
    fun emptyPayloadRoundTrips() {
        val encrypted = ByteArrayOutputStream()
        StegoCrypto.ChunkedGcmOutputStream(encrypted, key, iv).use { }
        val decoded = StegoCrypto.ChunkedGcmInputStream(ByteArrayInputStream(encrypted.toByteArray()), key, iv).use { it.readBytes() }
        assertEquals(0, decoded.size)
    }

    @Test
    fun legacyPbkdf2DerivationRemainsByteCompatible() {
        val password = "legacy-password"
        val salt = ByteArray(16) { (it * 3).toByte() }
        val iterations = 150_000
        val expected = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, 256)).encoded
        val actual = StegoCrypto.deriveKey(password, salt, iterations, useArgon2id = false).encoded
        assertArrayEquals(expected, actual)
    }


    @Test
    fun streamsDefensivelyCopyNonceAndStillRoundTrip() {
        val originalIv = iv.copyOf()
        val plain = "nonce-copy-check".toByteArray()
        val encrypted = ByteArrayOutputStream()
        val output = StegoCrypto.ChunkedGcmOutputStream(encrypted, key, originalIv)
        originalIv.fill(0x55)
        output.use { it.write(plain) }

        val decryptIv = iv.copyOf()
        val input = StegoCrypto.ChunkedGcmInputStream(ByteArrayInputStream(encrypted.toByteArray()), key, decryptIv)
        decryptIv.fill(0x33)
        input.use { assertArrayEquals(plain, it.readBytes()) }
    }

    @Test
    fun invalidNonceLengthIsRejectedAtStreamConstruction() {
        assertThrows(IllegalArgumentException::class.java) {
            StegoCrypto.ChunkedGcmOutputStream(ByteArrayOutputStream(), key, ByteArray(8))
        }
        assertThrows(IllegalArgumentException::class.java) {
            StegoCrypto.ChunkedGcmInputStream(ByteArrayInputStream(byteArrayOf()), key, ByteArray(8))
        }
    }

    @Test
    fun modifiedCiphertextFailsAuthentication() {
        val encrypted = ByteArrayOutputStream()
        StegoCrypto.ChunkedGcmOutputStream(encrypted, key, iv).use { it.write(ByteArray(128) { it.toByte() }) }
        val bytes = encrypted.toByteArray()
        // First chunk: 4-byte plaintext length followed by ciphertext and 16-byte GCM tag.
        bytes[bytes.size - 8] = (bytes[bytes.size - 8].toInt() xor 0x40).toByte()
        val input = StegoCrypto.ChunkedGcmInputStream(ByteArrayInputStream(bytes), key, iv)
        assertThrows(Exception::class.java) { input.readBytes() }
    }
}
