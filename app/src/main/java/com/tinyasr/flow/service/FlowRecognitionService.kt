package com.tinyasr.flow.service

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.tinyasr.flow.asr.AsrEngine
import com.tinyasr.flow.engine.FlowPreferences
import com.tinyasr.flow.engine.FlowProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class FlowRecognitionService : RecognitionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var asrEngine: AsrEngine
    private lateinit var prefs: FlowPreferences

    override fun onCreate() {
        super.onCreate()
        asrEngine = AsrEngine.get(this)
        prefs = FlowPreferences(this)
    }

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        if (listener == null) return
        val lang = recognizerIntent?.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)
            ?.substringBefore('-')
            ?.takeIf { it.isNotBlank() }

        listener.readyForSpeech(Bundle())
        scope.launch {
            asrEngine.startLiveDictation(
                langCode = lang,
                contextHints = prefs.getDictionary().map { it.word },
                onAmplitude = { amp -> listener.rmsChanged(amp * 10f) },
                onState = { state ->
                    if (state.fullPreview.isNotBlank()) {
                        val b = Bundle().apply {
                            putStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION,
                                arrayListOf(state.fullPreview)
                            )
                        }
                        listener.partialResults(b)
                    }
                },
                onError = { listener.error(SpeechRecognizer.ERROR_AUDIO) }
            )
        }
    }

    override fun onStopListening(listener: Callback?) {
        if (listener == null) return
        scope.launch {
            val raw = asrEngine.finishLiveDictation()
            val cleaned = FlowProcessor.process(raw, prefs)
            val b = Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(cleaned))
            }
            listener.results(b)
        }
    }

    override fun onCancel(listener: Callback?) {
        scope.launch { asrEngine.stopAndCancelInternal() }
    }

    override fun onDestroy() {
        scope.launch { asrEngine.stopAndCancelInternal() }
        scope.cancel()
        super.onDestroy()
    }
}
