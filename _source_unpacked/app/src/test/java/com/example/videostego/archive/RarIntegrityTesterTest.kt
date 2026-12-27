package com.example.videostego.archive

import org.junit.Test
import java.io.File

class RarIntegrityTesterTest {
    @Test fun rejectsNonRarInput() {
        val file = File.createTempFile("not-rar", ".rar")
        try {
            file.writeText("this is not a RAR archive")
            try {
                RarIntegrityTester.test(file)
                throw AssertionError("Expected invalid RAR input to be rejected")
            } catch (_: Exception) {
                // Expected.
            }
        } finally {
            file.delete()
        }
    }
}
