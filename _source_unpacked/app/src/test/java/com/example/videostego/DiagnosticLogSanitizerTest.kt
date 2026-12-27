package com.example.videostego

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogSanitizerTest {
    @Test
    fun redactsCommonCredentialFormats() {
        val raw = """
            password=hunter2
            client_secret=client-value
            session_id=session-value
            Authorization: Bearer abc.def.ghi
            Authorization: Basic dXNlcjpwYXNz
            authorization=Bearer assignment-secret
            https://example.invalid/callback?access_token=url-secret&next=home
            {"refresh_token":"json-secret"}
        """.trimIndent()

        val sanitized = DiagnosticLogSanitizer.sanitize(raw)

        listOf("hunter2", "client-value", "session-value", "abc.def.ghi", "dXNlcjpwYXNz", "assignment-secret", "url-secret", "json-secret")
            .forEach { assertFalse("Credential leaked: $it", sanitized.contains(it)) }
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun redactsEntireCookieHeadersAndExtendedTokenNames() {
        val raw = """
            Cookie: sid=first-secret; refresh=second-secret
            Set-Cookie: session=third-secret; HttpOnly; Secure
            id_token=id-secret
            https://example.invalid/cb?jwt=query-jwt&code=query-code&next=home
            {"private_key": "json-private"}
        """.trimIndent()

        val sanitized = DiagnosticLogSanitizer.sanitize(raw)
        listOf("first-secret", "second-secret", "third-secret", "id-secret", "query-jwt", "query-code", "json-private")
            .forEach { assertFalse("Credential leaked: $it", sanitized.contains(it)) }
        assertTrue(sanitized.contains("Cookie: [REDACTED]"))
        assertTrue(sanitized.contains("Set-Cookie: [REDACTED]"))
    }

    @Test
    fun redactsPrivateStoragePathsButKeepsUsefulFileExtension() {
        val sanitized = DiagnosticLogSanitizer.sanitize(
            "input=/storage/emulated/0/Android/data/private/files/archive.zip"
        )
        assertFalse(sanitized.contains("/storage/emulated/0"))
        assertTrue(sanitized.contains("[redacted-path].zip"))
    }
    @Test
    fun redactsProviderUrisWindowsPathsAndApiKeys() {
        val raw = """
            source=content://com.example.provider/private/document/secret-id
            cache=D:\Users\private-user\AppData\Local\secret.db
            x-api-key=api-key-value
            https://example.invalid/callback?signature=url-signature&next=home
        """.trimIndent()

        val sanitized = DiagnosticLogSanitizer.sanitize(raw)
        listOf("com.example.provider", "private-user", "secret-id", "api-key-value", "url-signature")
            .forEach { assertFalse("Private value leaked: $it", sanitized.contains(it)) }
        assertTrue(sanitized.contains("[REDACTED]"))
        assertTrue(sanitized.contains("[redacted-path]"))
    }

    @Test
    fun redactsAllSupportedAndroidStorageRootsAndFileUris() {
        val raw = """
            primary=/storage/self/primary/DCIM/secret-photo.jpg
            volume=/storage/ABCD-1234/Documents/private.txt
            media=/mnt/media_rw/ABCD-1234/Android/data/private/cache.bin
            device=/data/user_de/0/com.example.app/files/private.db
            uri=file:///storage/emulated/0/Download/secret.zip
            query=https://example.invalid/cb?password=query-secret&next=ok
        """.trimIndent()
        val sanitized = DiagnosticLogSanitizer.sanitize(raw)
        listOf("/storage/self/primary", "ABCD-1234", "private-photo", "secret-photo", "private.txt", "private/cache", "com.example.app", "secret.zip", "query-secret")
            .forEach { assertFalse("Private value leaked: $it", sanitized.contains(it)) }
        assertTrue(sanitized.contains("[redacted-path]"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun rotatesWithinConfiguredLimitAndKeepsEventBoundaries() {
        val directory = java.io.File(System.getProperty("java.io.tmpdir"), "diagnostic-retention-${System.nanoTime()}")
        check(directory.mkdirs())
        val log = java.io.File(directory, "diagnostic.log")
        val event = "========== DIAGNOSTIC EVENT ==========\ntime=2026-12-20\nseverity=INFO\n" + "x".repeat(1800) + "\n"
        repeat(12) { DiagnosticLogSanitizer.appendSanitized(log, event, 8192L) }
        val rotated = java.io.File(directory, "diagnostic.log.1")
        assertTrue(log.length() <= 8192L)
        assertTrue(rotated.length() <= 8192L)
        assertTrue(log.readText().startsWith("========== DIAGNOSTIC EVENT =========="))
        if (rotated.length() > 0L) assertTrue(rotated.readText().startsWith("========== DIAGNOSTIC EVENT =========="))
        log.delete(); rotated.delete(); directory.delete()
    }

    @Test
    fun legacyFileMigrationReadsOnlyBoundedTailAndKeepsNewestEvents() {
        val directory = java.io.File(System.getProperty("java.io.tmpdir"), "diagnostic-tail-${System.nanoTime()}")
        check(directory.mkdirs())
        val legacy = java.io.File(directory, "legacy.log")
        val target = java.io.File(directory, "current.log")
        val oldEvent = "========== DIAGNOSTIC EVENT ==========\nold-event\n" + "o".repeat(12_000) + "\n"
        val newEvent = "========== DIAGNOSTIC EVENT ==========\nnew-event\n" + "n".repeat(4_000) + "\n"
        legacy.writeText(oldEvent + newEvent)

        DiagnosticLogSanitizer.appendSanitizedFromFile(target, legacy, 8192L)

        val migrated = target.readText()
        assertTrue(migrated.contains("new-event"))
        assertTrue(target.length() <= 8192L)
        assertFalse(migrated.contains("old-event"))
        legacy.delete(); target.delete(); directory.delete()
    }

}
