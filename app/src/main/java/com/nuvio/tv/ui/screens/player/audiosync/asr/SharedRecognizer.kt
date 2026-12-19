package com.nuvio.tv.ui.screens.player.audiosync.asr

import java.io.File

object SharedRecognizer {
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
