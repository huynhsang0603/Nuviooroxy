package com.nuvio.tv.ui.screens.player.audiosync.asr

import java.io.File

class SherpaSpeechToText(
    private val modelDir: File,
    private val numThreads: Int = 2,
    private val sampleRate: Int = 16000
) : SpeechToText, AutoCloseable {

    val modelFormat: String = "none"

    data class WordTimestamp(
        val word: String,
        val startSec: Double,
        val endSec: Double
    )

    override fun transcribe(samples: FloatArray): List<WordTimestamp> = emptyList()

    override fun close() {}
}
