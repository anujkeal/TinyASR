package com.tinyasr.flow.asr

object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    external fun nativeVersion(): Int
    external fun nativePinBigCores(): Int

    external fun nativeLoadModels(asrPath: String, vadPath: String, paraPath: String?): Long
    external fun nativeFreeModels(ptr: Long)
    external fun nativeGetLanguages(ptr: Long): Array<String>
    external fun nativeChunkMs(ptr: Long): Int

    external fun nativeSessionNew(modelsPtr: Long, lang: String, beam: Int, lowCpu: Boolean): Long
    external fun nativeSessionSetContext(
        sessionPtr: Long,
        title: String?,
        description: String?,
        caption: String?,
        score: Float
    )
    external fun nativeSessionPush(sessionPtr: Long, pcm: FloatArray, length: Int): String?
    external fun nativeSessionFinish(sessionPtr: Long): String?
    external fun nativeSessionFree(sessionPtr: Long)

    external fun nativeFileNew(modelsPtr: Long, lang: String, beam: Int): Long
    external fun nativeFilePush(filePtr: Long, pcm: FloatArray, length: Int)
    external fun nativeFileFinish(filePtr: Long)
    external fun nativeFileNext(filePtr: Long): String?
    external fun nativeFileProgress(filePtr: Long): Float
    external fun nativeFileFree(filePtr: Long)

    external fun nativeLidLoad(modelBytes: ByteArray, vadBytes: ByteArray?): Long
    external fun nativeLidDetect(lidPtr: Long, pcm: FloatArray, length: Int, candidates: String?): String?
    external fun nativeLidFree(lidPtr: Long)
}
