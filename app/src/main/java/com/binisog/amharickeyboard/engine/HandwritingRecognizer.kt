package com.binisog.amharickeyboard.engine

import com.binisog.amharickeyboard.keyboard.HandwritingView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.Ink
import com.google.mlkit.vision.digitalink.RecognitionContext
import com.google.mlkit.vision.digitalink.WritingArea

/**
 * On-device handwriting recognition (Google ML Kit Digital Ink). Each language's model is
 * downloaded once (it needs internet the first time), then recognition works offline.
 * Callbacks arrive on the main thread.
 */
class HandwritingRecognizer(val languageTag: String) {

    enum class State { NOT_READY, DOWNLOADING, READY, FAILED, UNSUPPORTED }

    var state = State.NOT_READY
        private set

    private val model: DigitalInkRecognitionModel? = runCatching {
        DigitalInkRecognitionModelIdentifier.fromLanguageTag(languageTag)
    }.getOrNull()?.let { DigitalInkRecognitionModel.builder(it).build() }

    private var recognizer: DigitalInkRecognizer? = null

    /** Makes sure the model is on the device, downloading it if needed. */
    fun prepare(onState: (State, String?) -> Unit) {
        val m = model ?: run { state = State.UNSUPPORTED; onState(state, null); return }
        if (state == State.READY || state == State.DOWNLOADING) { onState(state, null); return }
        val manager = RemoteModelManager.getInstance()
        manager.isModelDownloaded(m)
            .addOnSuccessListener { downloaded ->
                if (downloaded) {
                    ready(m); onState(state, null)
                } else {
                    state = State.DOWNLOADING
                    onState(state, null)
                    manager.download(m, DownloadConditions.Builder().build())
                        .addOnSuccessListener { ready(m); onState(state, null) }
                        .addOnFailureListener { e -> state = State.FAILED; onState(state, e.message) }
                }
            }
            .addOnFailureListener { e -> state = State.FAILED; onState(state, e.message) }
    }

    private fun ready(m: DigitalInkRecognitionModel) {
        if (recognizer == null) {
            recognizer = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(m).build())
        }
        state = State.READY
    }

    /**
     * Recognises [strokes] written on a [width]×[height] pad. [preContext] (the text before the
     * cursor) helps with the first letters of a word. Returns candidate texts, best first.
     */
    fun recognize(
        strokes: List<HandwritingView.Stroke>, width: Int, height: Int, preContext: String,
        onResult: (List<String>) -> Unit,
    ) {
        val r = recognizer ?: return onResult(emptyList())
        val ink = Ink.builder()
        for (s in strokes) {
            val sb = Ink.Stroke.builder()
            for (i in 0 until s.size) sb.addPoint(Ink.Point.create(s.xs[i], s.ys[i], s.ts[i]))
            ink.addStroke(sb.build())
        }
        val context = RecognitionContext.builder()
            .setPreContext(preContext.takeLast(20))
            .setWritingArea(WritingArea(width.toFloat(), height.toFloat()))
            .build()
        r.recognize(ink.build(), context)
            .addOnSuccessListener { result -> onResult(result.candidates.map { it.text }.filter { it.isNotBlank() }.distinct()) }
            .addOnFailureListener { onResult(emptyList()) }
    }

    fun close() {
        recognizer?.close()
        recognizer = null
        if (state == State.READY) state = State.NOT_READY
    }
}
