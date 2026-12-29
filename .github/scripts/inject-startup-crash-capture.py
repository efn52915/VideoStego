from pathlib import Path

path = Path("app/src/main/java/com/example/videostego/VideoStegoApplication.kt")
source = path.read_text(encoding="utf-8")
anchor = "    override fun onCreate() {"
if source.count(anchor) != 1:
    raise SystemExit("VideoStegoApplication onCreate anchor mismatch; refusing partial patch")

addition = r'''    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(base)
        installEarlyCrashLogger(base)
        markStartupStage(base, "attachBaseContext-complete")
    }

    private fun appendStartupRecord(base: android.content.Context, message: String) {
        val line = "\${System.currentTimeMillis()} $message\n"
        runCatching {
            val directory = base.getExternalFilesDir(null) ?: base.filesDir
            val output = File(directory, "startup-crash.txt")
            java.io.FileOutputStream(output, true).use { stream ->
                stream.write(line.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
        }
        android.util.Log.e("VideoStegoStartup", message)
    }

    private fun markStartupStage(base: android.content.Context, stage: String) {
        appendStartupRecord(base, "STARTUP_STAGE=$stage")
    }

    private fun installEarlyCrashLogger(base: android.content.Context) {
        appendStartupRecord(base, "EARLY_CRASH_HANDLER_INSTALLED")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val trace = java.io.StringWriter().also { writer ->
                throwable.printStackTrace(java.io.PrintWriter(writer))
            }.toString()
            appendStartupRecord(base, "UNCAUGHT thread=\${thread.name} type=\${throwable.javaClass.name} message=\${throwable.message}\n$trace")
            if (previous != null) previous.uncaughtException(thread, throwable)
            else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

'''
source = source.replace(anchor, addition + anchor, 1)
replacements = [
    ('        super.onCreate()\n', '        super.onCreate()\n        markStartupStage(this, "onCreate-enter")\n'),
    ('        com.example.videostego.core.DevicePerformanceProfile.initialize(this)\n', '        markStartupStage(this, "before-DevicePerformanceProfile")\n        com.example.videostego.core.DevicePerformanceProfile.initialize(this)\n        markStartupStage(this, "after-DevicePerformanceProfile")\n'),
    ('        DiagnosticLog.bind(this)\n', '        markStartupStage(this, "before-DiagnosticLog-bind")\n        DiagnosticLog.bind(this)\n        markStartupStage(this, "after-DiagnosticLog-bind")\n'),
    ('        runCatching { PersistentTaskMetadataReconcileWorker.schedule(this) }\n', '        markStartupStage(this, "before-WorkManager-schedule")\n        runCatching { PersistentTaskMetadataReconcileWorker.schedule(this) }\n        markStartupStage(this, "after-WorkManager-schedule")\n'),
]
for old, new in replacements:
    if source.count(old) != 1:
        raise SystemExit(f"Startup injection anchor mismatch: {old!r}")
    source = source.replace(old, new, 1)
path.write_text(source, encoding="utf-8")
