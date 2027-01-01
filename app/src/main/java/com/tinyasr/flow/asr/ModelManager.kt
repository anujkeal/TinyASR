package com.tinyasr.flow.asr

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.GZIPInputStream

data class ModelEntry(
    val languages: List<String>,
    val modelUrl: String,
    val version: Int
)

data class LanguagePackInfo(
    val code: String,
    val baseCode: String,
    val displayName: String,
    val modelUrl: String,
    val version: Int,
    val fileName: String,
    val isDownloaded: Boolean,
    val sizeBytes: Long
)

class ModelManager(private val context: Context) {
    companion object {
        const val MODELS_JSON_URL =
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models.json"
        private const val PREFS = "tinyasr_models_prefs"
        private const val KEY_MODELS_JSON = "cached_models_json"
        private const val KEY_ACTIVE_LANG = "active_language"
    }

    private val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val libVersion: Int by lazy {
        runCatching { TinyAsrNative.nativeVersion() }.getOrDefault(10)
    }

    fun getActiveLanguage(): String = prefs.getString(KEY_ACTIVE_LANG, "en") ?: "en"

    fun setActiveLanguage(code: String) {
        prefs.edit().putString(KEY_ACTIVE_LANG, code).apply()
    }

    fun getVadFile(): File = File(modelsDir, "silero_vad.onnx")
    fun getParaFile(): File = File(modelsDir, "tinypar.tpar")
    fun getLidFile(): File = File(modelsDir, "tinylid.bin")

    fun hasVad(): Boolean = getVadFile().let { it.exists() && it.length() > 10_000 }

    fun getModelFileForUrl(url: String): File {
        val rawName = url.substringAfterLast('/').substringBefore('?').removeSuffix(".gz")
        return File(modelsDir, rawName)
    }

    fun getInstalledModelForLang(langCode: String): File? {
        val resolved = resolveCached()
        val entry = resolved[langCode.lowercase(Locale.ROOT)] ?: return null
        val file = getModelFileForUrl(entry.modelUrl)
        return if (file.exists() && file.length() > 100_000) file else null
    }

    fun getAnyInstalledLanguage(): String? {
        val active = getActiveLanguage()
        if (hasVad() && getInstalledModelForLang(active) != null) return active
        val resolved = resolveCached()
        for ((code, entry) in resolved) {
            if (code in setOf("silero-vad", "tinylid", "tinypar")) continue
            val f = getModelFileForUrl(entry.modelUrl)
            if (f.exists() && f.length() > 100_000) return code
        }
        return null
    }

    fun isReadyForDictation(): Boolean = getAnyInstalledLanguage() != null

    suspend fun fetchModelsCatalog(forceRefresh: Boolean = false): List<LanguagePackInfo> =
        withContext(Dispatchers.IO) {
            val jsonStr = if (!forceRefresh && prefs.getString(KEY_MODELS_JSON, null) != null) {
                prefs.getString(KEY_MODELS_JSON, null)!!
            } else {
                val fetched = downloadString(MODELS_JSON_URL)
                prefs.edit().putString(KEY_MODELS_JSON, fetched).apply()
                fetched
            }
            buildLanguageList(parseAndResolve(jsonStr))
        }

    fun getCachedLanguageList(): List<LanguagePackInfo> {
        val jsonStr = prefs.getString(KEY_MODELS_JSON, null) ?: return emptyList()
        return buildLanguageList(parseAndResolve(jsonStr))
    }

    private fun resolveCached(): Map<String, ModelEntry> {
        val jsonStr = prefs.getString(KEY_MODELS_JSON, null) ?: return emptyMap()
        return parseAndResolve(jsonStr)
    }

    private fun parseAndResolve(jsonStr: String): Map<String, ModelEntry> {
        val arr = JSONArray(jsonStr)
        val best = LinkedHashMap<String, ModelEntry>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val version = obj.optInt("version", 0)
            if (version > libVersion) continue
            val url = obj.optString("model", "")
            if (url.isBlank()) continue
            val langsArr = obj.optJSONArray("languages") ?: continue
            val langs = mutableListOf<String>()
            for (j in 0 until langsArr.length()) {
                langs.add(langsArr.getString(j))
            }
            val entry = ModelEntry(langs, url, version)
            for (code in langs) {
                val norm = code.lowercase(Locale.ROOT).replace('_', '-')
                val prev = best[norm]
                if (prev == null || version > prev.version) {
                    best[norm] = entry
                }
            }
        }
        return best
    }

    private fun buildLanguageList(resolved: Map<String, ModelEntry>): List<LanguagePackInfo> {
        val seenBase = HashSet<String>()
        val result = mutableListOf<LanguagePackInfo>()
        for ((code, entry) in resolved) {
            if (code in setOf("silero-vad", "tinylid", "tinypar")) continue
            val base = code.substringBefore('-')
            if (!seenBase.add(code)) continue
            val file = getModelFileForUrl(entry.modelUrl)
            val locale = Locale.forLanguageTag(code)
            val display = locale.getDisplayName(Locale.getDefault())
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.getDefault()) else it.toString() }
                .ifBlank { code }
            result.add(
                LanguagePackInfo(
                    code = code,
                    baseCode = base,
                    displayName = "$display ($code)",
                    modelUrl = entry.modelUrl,
                    version = entry.version,
                    fileName = file.name,
                    isDownloaded = file.exists() && file.length() > 100_000,
                    sizeBytes = if (file.exists()) file.length() else 0L
                )
            )
        }
        return result.sortedWith(
            compareByDescending<LanguagePackInfo> { it.isDownloaded }
                .thenByDescending { it.code == "en" }
                .thenBy { it.displayName }
        )
    }

    suspend fun downloadRequiredForLanguage(
        langCode: String,
        onProgress: (stage: String, progress: Float) -> Unit
    ) = withContext(Dispatchers.IO) {
        val jsonStr = prefs.getString(KEY_MODELS_JSON, null) ?: run {
            onProgress("Fetching catalog...", 0.05f)
            val fetched = downloadString(MODELS_JSON_URL)
            prefs.edit().putString(KEY_MODELS_JSON, fetched).apply()
            fetched
        }
        val resolved = parseAndResolve(jsonStr)

        // 1. Silero VAD (required)
        if (!hasVad()) {
            val vadEntry = resolved["silero-vad"]
                ?: error("silero-vad not found in models.json")
            onProgress("Downloading Silero VAD...", 0.1f)
            downloadAndUnpack(vadEntry.modelUrl, getVadFile()) { p ->
                onProgress("Downloading Silero VAD...", 0.1f + p * 0.15f)
            }
        }

        // 2. TinyPar paragraph model (optional, ~0.7 MB)
        if (!getParaFile().exists()) {
            resolved["tinypar"]?.let { paraEntry ->
                onProgress("Downloading paragraph model...", 0.25f)
                runCatching {
                    downloadAndUnpack(paraEntry.modelUrl, getParaFile()) { p ->
                        onProgress("Downloading paragraph model...", 0.25f + p * 0.1f)
                    }
                }
            }
        }

        // 3. Language pack (~30-38 MiB)
        val norm = langCode.lowercase(Locale.ROOT).replace('_', '-')
        val entry = resolved[norm] ?: error("Language '$langCode' not available for engine v$libVersion")
        val targetFile = getModelFileForUrl(entry.modelUrl)
        if (!targetFile.exists() || targetFile.length() < 100_000) {
            onProgress("Downloading $norm speech pack...", 0.35f)
            downloadAndUnpack(entry.modelUrl, targetFile) { p ->
                onProgress("Downloading $norm speech pack...", 0.35f + p * 0.65f)
            }
        }

        setActiveLanguage(norm)
        onProgress("Ready", 1.0f)
    }

    fun deleteModel(pack: LanguagePackInfo) {
        val file = getModelFileForUrl(pack.modelUrl)
        if (file.exists()) file.delete()
    }

    private fun downloadString(urlStr: String): String {
        val conn = openFollowRedirects(urlStr)
        conn.inputStream.bufferedReader().use { return it.readText() }
    }

    private fun downloadAndUnpack(
        urlStr: String,
        dest: File,
        onProgress: (Float) -> Unit
    ) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        if (tmp.exists()) tmp.delete()

        val conn = openFollowRedirects(urlStr)
        val total = conn.contentLengthLong.coerceAtLeast(1L)
        val isGz = urlStr.substringBefore('?').endsWith(".gz", ignoreCase = true)

        conn.inputStream.use { rawIn ->
            val countingIn = CountingInputStream(rawIn) { bytesRead ->
                onProgress((bytesRead.toFloat() / total.toFloat()).coerceIn(0f, 1f))
            }
            val stream = if (isGz) GZIPInputStream(countingIn) else countingIn
            stream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                }
            }
        }

        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun openFollowRedirects(urlStr: String): HttpURLConnection {
        var current = urlStr
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "TinyASRFlow-Android/1.0")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: error("Redirect without Location")
                conn.disconnect()
                current = URL(URL(current), loc).toString()
            } else if (code in 200..299) {
                return conn
            } else {
                val err = conn.errorStream?.bufferedReader()?.readText().orEmpty()
                conn.disconnect()
                error("HTTP $code downloading $current: $err")
            }
        }
        error("Too many redirects for $urlStr")
    }

    private class CountingInputStream(
        private val inner: java.io.InputStream,
        private val onBytes: (Long) -> Unit
    ) : java.io.InputStream() {
        private var count = 0L
        override fun read(): Int {
            val b = inner.read()
            if (b >= 0) {
                count++
                onBytes(count)
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n > 0) {
                count += n
                onBytes(count)
            }
            return n
        }

        override fun close() = inner.close()
    }
}
