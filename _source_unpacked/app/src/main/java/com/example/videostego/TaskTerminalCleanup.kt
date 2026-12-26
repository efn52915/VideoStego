package com.example.videostego

import android.content.Context

/** Idempotent task-owned cleanup. A false result keeps the registry pointer for recovery retry. */
internal object TaskTerminalCleanup {
    fun cleanup(context: Context, taskId: String): Boolean {
        val app = context.applicationContext
        val artifact = runCatching { PersistentTaskArtifactStore.clear(app.noBackupFilesDir, taskId) }.getOrDefault(false)
        val extraction = runCatching { PersistentTaskExtractionStore.clear(app.noBackupFilesDir, taskId) }.getOrDefault(false)
        val request = runCatching { PersistentStegoTaskRequestStore.cleanupTaskFiles(app, taskId) }.getOrDefault(false)
        return artifact && extraction && request
    }
}
