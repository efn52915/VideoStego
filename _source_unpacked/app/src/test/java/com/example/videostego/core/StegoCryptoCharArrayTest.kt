package com.example.videostego.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StegoCryptoCharArrayTest {
    @Test
    fun charArrayDerivationMatchesStringAndOptionallyZeroesInput() {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val expected = StegoCrypto.deriveKey("test-secret-123", salt, 10_000, useArgon2id = false)

        val chars = "test-secret-123".toCharArray()
        val preserved = StegoCrypto.deriveKey(chars, salt, 10_000, useArgon2id = false, clearPassword = false)
        assertArrayEquals(expected.encoded, preserved.encoded)
        assertTrue(chars.any { it != '\u0000' })

        val wiped = StegoCrypto.deriveKey(chars, salt, 10_000, useArgon2id = false, clearPassword = true)
        assertArrayEquals(expected.encoded, wiped.encoded)
        assertTrue(chars.all { it == '\u0000' })
    }

    @Test
    fun bundleKeyDerivationMatchesLegacyTagConcatenationAndZeroes() {
        val salt = ByteArray(16) { (it + 3).toByte() }
        val chars = "bundle-pass".toCharArray()
        val expected = StegoCrypto.deriveKey("bundle-pass\u0000VDSTG1", salt, 10_000, useArgon2id = true)
        val actual = StegoCrypto.deriveBundleKey(chars, "VDSTG1", salt, 10_000, clearPassword = true)

        assertArrayEquals(expected.encoded, actual.encoded)
        assertTrue(chars.all { it == '\u0000' })
    }
}
