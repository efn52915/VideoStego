package com.example.videostego.archive

internal fun interface NativeSevenZipCancel {
    fun isCancelled(): Boolean
}

internal fun interface NativeSevenZipOutput {
    fun onOutput(line: String)
}

/** JNI entry point. The 7-Zip engine runs inside the app process, not as an extracted executable. */
internal object NativeSevenZipBridge {
    val isAvailable: Boolean = runCatching {
        System.loadLibrary("videostego_7zip")
        true
    }.getOrDefault(false)

    external fun nativeRun(
        args: Array<String>,
        workingDirectory: String,
        cancellation: NativeSevenZipCancel,
        output: NativeSevenZipOutput
    ): Int
}
