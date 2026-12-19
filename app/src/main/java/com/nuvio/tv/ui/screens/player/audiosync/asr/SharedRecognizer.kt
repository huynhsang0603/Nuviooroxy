package com.nuvio.tv.ui.screens.player.audiosync.asr

import java.io.File

object SharedRecognizer {
    val isLoaded: Boolean = false

    fun acquire(
        modelDir: File,
        numThreads: Int = 2,
        lowMemory: Boolean = false
    ): SherpaSpeechToText {
        return SherpaSpeechToText(modelDir, numThreads)
    }

    fun <R> withRecognizer(
        modelDir: File,
        numThreads: Int = 2,
        block: (SherpaSpeechToText) -> R
    ): R {
        val dummy = SherpaSpeechToText(modelDir, numThreads)
        return try {
            block(dummy)
        } finally {
            dummy.close()
        }
    }

    fun release() {}
}
