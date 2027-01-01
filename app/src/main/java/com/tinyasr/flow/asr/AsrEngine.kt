package com.tinyasr.flow.asr

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

data class StreamingTranscriptState(
    val committed: String = "",
    val open: String = "",
    val tail: String = "",
    val isFinal: Boolean = false
) {
    val fullPreview: String
        get() = listOf(committed, open, tail)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .replace(Regex("\\s+([.,!?;:])"), "$1")
            .trim()
}

class AsrEngine private constructor(private val appContext: Context) {
    companion object {
        private const val SAMPLE_RATE = 16_000

        @Volatile
        private var instance: AsrEngine? = null

        fun get(context: Context): AsrEngine =
            instance ?: synchronized(this) {
                instance ?: AsrEngine(context.applicationContext).also { instance = it }
            }
    }

    private val modelManager = ModelManager(appContext)
    private val engineMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var loadedModelsPtr: Long = 0L
    private var loadedModelPath: String? = null

    private var recordingJob: Job? = null
    private var activeSessionPtr: Long = 0L
    private val sessionGeneration = AtomicLong(0L)

    private val committedWords = mutableListOf<String>()
    private var lastOpen = ""
    private var lastTail = ""

    suspend fun ensureLoaded(langCode: String? = null): Pair<Long, String> = engineMutex.withLock {
        val targetLang = langCode ?: modelManager.getAnyInstalledLanguage()
            ?: error("No TinyASR language pack downloaded yet. Open TinyASR Flow to download one.")
        val asrFile = modelManager.getInstalledModelForLang(targetLang)
            ?: error("Speech model for '$targetLang' not downloaded.")
        val vadFile = modelManager.getVadFile()
        if (!vadFile.exists()) error("Silero VAD model not downloaded.")

        val paraPath = modelManager.getParaFile().takeIf { it.exists() }?.absolutePath

        if (loadedModelsPtr != 0L && loadedModelPath == asrFile.absolutePath) {
            return@withLock loadedModelsPtr to targetLang
        }

        if (loadedModelsPtr != 0L) {
            TinyAsrNative.nativeFreeModels(loadedModelsPtr)
            loadedModelsPtr = 0L
            loadedModelPath = null
        }

        val ptr = TinyAsrNative.nativeLoadModels(asrFile.absolutePath, vadFile.absolutePath, paraPath)
        loadedModelsPtr = ptr
        loadedModelPath = asrFile.absolutePath
        return@withLock ptr to targetLang
    }

    @SuppressLint("MissingPermission")
    suspend fun startLiveDictation(
        langCode: String? = null,
        contextHints: List<String> = emptyList(),
        appTitle: String? = null,
        onAmplitude: (Float) -> Unit,
        onState: (StreamingTranscriptState) -> Unit,
        onError: (Throwable) -> Unit
    ) {
        stopAndCancelInternal()
        val myGen = sessionGeneration.incrementAndGet()

        val (modelsPtr, lang) = try {
            withContext(Dispatchers.IO) { ensureLoaded(langCode) }
        } catch (t: Throwable) {
            if (sessionGeneration.get() == myGen) onError(t)
            return
        }

        if (sessionGeneration.get() != myGen) return

        val chunkMs = TinyAsrNative.nativeChunkMs(modelsPtr).coerceIn(40, 200)
        val chunkSamples = (SAMPLE_RATE * chunkMs) / 1000
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(chunkSamples * 4)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBufBytes * 2
        )

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            if (sessionGeneration.get() == myGen) {
                onError(IllegalStateException("Microphone initialization failed"))
            }
            return
        }

        if (sessionGeneration.get() != myGen) {
            recorder.release()
            return
        }

        val sessionPtr = try {
            TinyAsrNative.nativeSessionNew(modelsPtr, lang, 4, false)
        } catch (t: Throwable) {
            recorder.release()
            if (sessionGeneration.get() == myGen) onError(t)
            return
        }

        if (sessionGeneration.get() != myGen) {
            recorder.release()
            TinyAsrNative.nativeSessionFree(sessionPtr)
            return
        }

        if (contextHints.isNotEmpty() || !appTitle.isNullOrBlank()) {
            val desc = contextHints.joinToString(", ").take(1024)
            TinyAsrNative.nativeSessionSetContext(sessionPtr, appTitle, desc, null, 1.5f)
        }

        activeSessionPtr = sessionPtr
        committedWords.clear()
        lastOpen = ""
        lastTail = ""

        recordingJob = scope.launch {
            TinyAsrNative.nativePinBigCores()
            val shortBuf = ShortArray(chunkSamples)
            val floatBuf = FloatArray(chunkSamples)
            try {
                recorder.startRecording()
                while (isActive && sessionGeneration.get() == myGen) {
                    val read = recorder.read(shortBuf, 0, chunkSamples)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val f = shortBuf[i] / 32768.0f
                            floatBuf[i] = f
                            sumSq += f * f
                        }
                        val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                        onAmplitude((rms * 4.5f).coerceIn(0.05f, 1f))

                        val eventsJson = TinyAsrNative.nativeSessionPush(sessionPtr, floatBuf, read)
                        if (!eventsJson.isNullOrBlank() && sessionGeneration.get() == myGen) {
                            parseEvents(eventsJson)
                            onState(
                                StreamingTranscriptState(
                                    committed = joinWords(committedWords),
                                    open = lastOpen,
                                    tail = lastTail,
                                    isFinal = false
                                )
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (sessionGeneration.get() == myGen) onError(t)
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }
    }

    suspend fun finishLiveDictation(): String = withContext(Dispatchers.Default) {
        sessionGeneration.incrementAndGet()
        recordingJob?.cancel()
        recordingJob?.join()
        recordingJob = null

        val ptr = activeSessionPtr
        activeSessionPtr = 0L
        if (ptr == 0L) return@withContext ""

        return@withContext try {
            val finishJson = TinyAsrNative.nativeSessionFinish(ptr)
            if (!finishJson.isNullOrBlank()) {
                parseEvents(finishJson)
            }
            joinWords(committedWords).ifBlank {
                listOf(lastOpen, lastTail).filter { it.isNotBlank() }.joinToString(" ")
            }
        } finally {
            committedWords.clear()
            lastOpen = ""
            lastTail = ""
            TinyAsrNative.nativeSessionFree(ptr)
        }
    }

    suspend fun stopAndCancelInternal() {
        sessionGeneration.incrementAndGet()
        recordingJob?.cancel()
        recordingJob?.join()
        recordingJob = null
        committedWords.clear()
        lastOpen = ""
        lastTail = ""
        val ptr = activeSessionPtr
        activeSessionPtr = 0L
        if (ptr != 0L) {
            TinyAsrNative.nativeSessionFree(ptr)
        }
    }

    fun cancelImmediately() {
        sessionGeneration.incrementAndGet()
        val job = recordingJob
        recordingJob = null
        job?.cancel()
        committedWords.clear()
        lastOpen = ""
        lastTail = ""
        scope.launch {
            job?.join()
            val ptr = activeSessionPtr
            activeSessionPtr = 0L
            if (ptr != 0L) {
                TinyAsrNative.nativeSessionFree(ptr)
            }
        }
    }

    suspend fun transcribePcm16k(pcm: FloatArray, langCode: String? = null): String =
        withContext(Dispatchers.Default) {
            val (modelsPtr, lang) = ensureLoaded(langCode)
            TinyAsrNative.nativePinBigCores()
            val filePtr = TinyAsrNative.nativeFileNew(modelsPtr, lang, 4)
            try {
                val step = 16_000
                var offset = 0
                while (offset < pcm.size) {
                    val count = minOf(step, pcm.size - offset)
                    val slice = pcm.copyOfRange(offset, offset + count)
                    TinyAsrNative.nativeFilePush(filePtr, slice, count)
                    offset += count
                }
                TinyAsrNative.nativeFileFinish(filePtr)
                val out = StringBuilder()
                while (true) {
                    val nextJson = TinyAsrNative.nativeFileNext(filePtr) ?: break
                    val arr = JSONArray(nextJson)
                    for (i in 0 until arr.length()) {
                        val w = arr.getJSONObject(i).optString("text", "")
                        if (w.isNotEmpty()) {
                            if (out.isNotEmpty() && !w.startsWith("\n")) out.append(' ')
                            out.append(w)
                        }
                    }
                }
                out.toString().trim()
            } finally {
                TinyAsrNative.nativeFileFree(filePtr)
            }
        }

    private fun parseEvents(jsonStr: String) {
        val arr = runCatching { JSONArray(jsonStr) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val ev = arr.optJSONObject(i) ?: continue
            when (ev.optString("type")) {
                "commit" -> {
                    val words = ev.optJSONArray("words")
                    if (words != null) {
                        for (j in 0 until words.length()) {
                            val t = words.optJSONObject(j)?.optString("text", "") ?: ""
                            if (t.isNotEmpty()) committedWords.add(t)
                        }
                    }
                    lastOpen = ""
                    lastTail = ""
                }
                "replace" -> {
                    committedWords.clear()
                    val words = ev.optJSONArray("words")
                    if (words != null) {
                        for (j in 0 until words.length()) {
                            val t = words.optJSONObject(j)?.optString("text", "") ?: ""
                            if (t.isNotEmpty()) committedWords.add(t)
                        }
                    }
                    lastOpen = ""
                    lastTail = ""
                }
                "partial" -> {
                    lastOpen = extractWords(ev.optJSONArray("open"))
                    lastTail = extractWords(ev.optJSONArray("tail"))
                }
            }
        }
    }

    private fun extractWords(arr: JSONArray?): String {
        if (arr == null) return ""
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i)?.optString("text", "") ?: ""
            if (t.isNotEmpty()) list.add(t)
        }
        return joinWords(list)
    }

    private fun joinWords(words: List<String>): String {
        if (words.isEmpty()) return ""
        val sb = StringBuilder()
        for (w in words) {
            if (w == "\n" || w == "\n\n") {
                sb.append(w)
            } else if (sb.isEmpty() || sb.last() == '\n') {
                sb.append(w)
            } else {
                sb.append(' ').append(w)
            }
        }
        return sb.toString().trim()
    }
}
