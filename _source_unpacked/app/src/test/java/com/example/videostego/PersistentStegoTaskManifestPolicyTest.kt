package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersistentStegoTaskManifestPolicyTest {
    private val id = "123e4567-e89b-12d3-a456-426614174000"

    private fun valid(
        version: Int = 2,
        operation: String = "EMBED",
        inputCount: Int = 2,
        sourceCount: Int = 0,
        sourceUriCount: Int = 0,
        outputTreeUri: String = "content://tree/output",
        outputName: String = "hidden.bin",
        tag: String = "123456",
        hashIterations: Int = 120_000,
        createdAtMs: Long = 1_700_000_000_000L,
        encryptedPasswordPresent: Boolean = true,
        manifestId: String = id
    ) = PersistentStegoTaskManifestPolicy.isStructurallyValid(
        requestedId = id, manifestId = manifestId, version = version, operation = operation,
        inputCount = inputCount, sourceCount = sourceCount, sourceUriCount = sourceUriCount,
        outputTreeUri = outputTreeUri, outputName = outputName, tag = tag,
        hashIterations = hashIterations, createdAtMs = createdAtMs,
        encryptedPasswordPresent = encryptedPasswordPresent
    )

    @Test fun acceptsCurrentCommittedManifest() = assertTrue(valid())
    @Test fun acceptsLegacyManifestWithoutSourceUriArray() = assertTrue(valid(version = 1, inputCount = 0, sourceCount = 1))
    @Test fun acceptsPreparationManifestWithMatchingSourceUris() = assertTrue(valid(inputCount = 0, sourceCount = 2, sourceUriCount = 2))
    @Test fun rejectsMismatchedTaskId() = assertFalse(valid(manifestId = "123e4567-e89b-12d3-a456-426614174001"))
    @Test fun rejectsUnsupportedVersion() = assertFalse(valid(version = 3))
    @Test fun rejectsUnknownOperation() = assertFalse(valid(operation = "DELETE"))
    @Test fun rejectsEmptyOrMixedInputLists() {
        assertFalse(valid(inputCount = 0, sourceCount = 0))
        assertFalse(valid(inputCount = 1, sourceCount = 1))
    }
    @Test fun rejectsTooManyInputs() = assertFalse(valid(inputCount = 2049))
    @Test fun rejectsMismatchedSourceUriCount() = assertFalse(valid(inputCount = 0, sourceCount = 2, sourceUriCount = 1))
    @Test fun rejectsUnsafeOutputName() = assertFalse(valid(outputName = "../outside.bin"))
    @Test fun rejectsInvalidTagAndKdfBounds() {
        assertFalse(valid(tag = "short"))
        assertFalse(valid(hashIterations = 9_999))
        assertFalse(valid(hashIterations = 2_000_001))
    }
    @Test fun rejectsMissingEncryptedPasswordOrTimestamp() {
        assertFalse(valid(encryptedPasswordPresent = false))
        assertFalse(valid(createdAtMs = 0L))
    }
    @Test fun embedRequiresContentOutputTree() = assertFalse(valid(outputTreeUri = "file:///tmp/out"))
}
