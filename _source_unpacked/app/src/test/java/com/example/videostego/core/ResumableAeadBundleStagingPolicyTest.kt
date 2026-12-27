package com.example.videostego.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumableAeadBundleStagingPolicyTest {
    @Test fun acceptsFixedPayloadAndJournalNames() {
        val payloads = setOf("payload-A.sgcm3")
        listOf("manifest.sg3m", ".complete", ".complete.tmp", ".manifest.sg3m.part", "payload-A.sgcm3",
            ".payload-A.sgcm3.part", ".payload-A.sgcm3.resume", ".payload-A.sgcm3.resume.tmp").forEach {
            assertTrue(it, ResumableAeadBundleStagingPolicy.isAllowedStagingName(it, payloads))
        }
    }

    @Test fun rejectsUnknownAndLookalikeJournalNames() {
        val payloads = setOf("payload-A.sgcm3")
        listOf("unknown.sgcm3", ".unknown.sgcm3.part", "payload-A.sgcm3.resume", "..payload-A.sgcm3.part").forEach {
            assertFalse(it, ResumableAeadBundleStagingPolicy.isAllowedStagingName(it, payloads))
        }
    }
}
