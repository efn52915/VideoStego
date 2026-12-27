package com.example.videostego.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class PinCredentialHasherTest {
    @Test
    fun newCredentialsUseSaltedSlowHashAndVerifyCorrectPin() {
        val first = PinCredentialHasher.create("123456")
        val second = PinCredentialHasher.create("123456")

        assertNotEquals(first.first, second.first)
        assertNotEquals(first.second, second.second)
        assertTrue(first.second.startsWith("pbkdf2-sha256$"))
        assertTrue(PinCredentialHasher.verify("123456", first.first, first.second))
        assertFalse(PinCredentialHasher.verify("654321", first.first, first.second))
        assertFalse(PinCredentialHasher.needsUpgrade(first.second))
    }

    @Test
    fun legacySha256CredentialCanBeVerifiedAndMarkedForUpgrade() {
        val salt = "00112233445566778899aabbccddeeff"
        val legacy = MessageDigest.getInstance("SHA-256")
            .digest("$salt:246810".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        assertTrue(PinCredentialHasher.verify("246810", salt, legacy))
        assertFalse(PinCredentialHasher.verify("000000", salt, legacy))
        assertTrue(PinCredentialHasher.needsUpgrade(legacy))
    }

    @Test
    fun malformedOrExcessiveCredentialParametersAreRejected() {
        val salt = "00112233445566778899aabbccddeeff"
        assertFalse(PinCredentialHasher.verify("123456", salt, "pbkdf2-sha256$999999999$00"))
        assertFalse(PinCredentialHasher.verify("123456", "bad-salt", "pbkdf2-sha256$150000$00"))
    }
}
