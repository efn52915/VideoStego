package com.example.videostego

/** Maps each engine's local progress domain into the user-visible task timeline. */
internal object StegoProgressMapping {
    fun processing(percent: Int): Int =
        (1.0 + percent.coerceIn(0, 100) * 0.93).toInt().coerceIn(1, 94)

    fun carrierWrite(percent: Int): Int =
        (82.0 + percent.coerceIn(0, 100) * 0.12).toInt().coerceIn(82, 94)
}
