package dev.maxxing.github.network

import dev.maxxing.github.auth.TranslationBackend
import dev.maxxing.github.auth.TranslationPreferences
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Client for translating GitHub content (READMEs, descriptions, issues, comments, releases)
 * using a local PLaMo-3-Translate model (PFML3 format) hosted via Ollama or llama.cpp (`llama-server`).
 */
class LocalTranslationService(
    private val httpClient: HttpClient = createDefaultTranslationHttpClient(),
    val onDeviceEngine: OnDevicePlamoEngine = OnDevicePlamoEngine(),
    private val diskCache: PersistentCacheStore = NoOpPersistentCacheStore
) {
    private val cacheMutex = Mutex()
    private val cache = LinkedHashMap<String, String>(MAX_CACHE_ENTRIES)

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    data class ConnectionCheckResult(
        val reachable: Boolean,
        val detail: String,
        val availableModels: List<String> = emptyList()
    )

    suspend fun checkConnection(prefs: TranslationPreferences): ConnectionCheckResult {
        if (prefs.backend == TranslationBackend.ON_DEVICE) {
            return when (val st = onDeviceEngine.refreshState()) {
                is OnDeviceModelState.Ready -> ConnectionCheckResult(true, "PLaMo-3 0.8B ready")
                is OnDeviceModelState.Downloading -> ConnectionCheckResult(false, "Downloading model...")
                is OnDeviceModelState.Error -> ConnectionCheckResult(false, st.message)
                OnDeviceModelState.NotDownloaded -> ConnectionCheckResult(false, "Model not downloaded")
            }
        }
        if (prefs.backend == TranslationBackend.GOOGLE_TRANSLATE) {
            return try {
                val sample = requestGoogleTranslate("Hello", "ja")
                ConnectionCheckResult(sample.isNotBlank(), "Google Translate OK")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ConnectionCheckResult(false, e.message ?: "Connection failed")
            }
        }
        val baseUrl = normalizeBaseUrl(prefs.baseUrl)
            ?: return ConnectionCheckResult(false, "Invalid server URL (must start with http:// or https://)")
        return try {
            when (prefs.backend) {
                TranslationBackend.ON_DEVICE -> ConnectionCheckResult(true, "PLaMo-3 0.8B")
                TranslationBackend.GOOGLE_TRANSLATE -> ConnectionCheckResult(true, "Google Translate")
                TranslationBackend.OLLAMA -> {
                    val res = httpClient.get("$baseUrl/api/tags")
                    if (!res.status.isSuccess()) {
                        return ConnectionCheckResult(false, "HTTP ${res.status.value}")
                    }
                    val root = json.parseToJsonElement(res.body<String>()).jsonObject
                    val models = root["models"]?.jsonArray.orEmpty()
                        .mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }
                    val configured = prefs.modelName.trim()
                    val matched = configured.isNotEmpty() && models.any {
                        it.equals(configured, ignoreCase = true) ||
                            it.substringBefore(':').equals(configured, ignoreCase = true)
                    }
                    val summary = if (matched) {
                        "Ollama OK ($configured)"
                    } else if (models.isNotEmpty()) {
                        "Ollama OK (${models.size} models)"
                    } else {
                        "Ollama OK"
                    }
                    ConnectionCheckResult(true, summary, models)
                }

                TranslationBackend.LLAMA_CPP -> {
                    val healthRes = runCatching { httpClient.get("$baseUrl/health") }.getOrNull()
                    if (healthRes != null && healthRes.status.isSuccess()) {
                        return ConnectionCheckResult(true, "llama.cpp OK")
                    }
                    val modelsRes = httpClient.get("$baseUrl/v1/models")
                    if (modelsRes.status.isSuccess()) {
                        ConnectionCheckResult(true, "llama.cpp OK")
                    } else {
                        ConnectionCheckResult(false, "HTTP ${modelsRes.status.value}")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ConnectionCheckResult(false, e.message ?: "Connection failed")
        }
    }

    /**
     * Translates plain text or Markdown using the configured local PLaMo-3-Translate server.
     * Fenced code blocks are preserved verbatim and long documents are chunked on paragraph boundaries.
     */
    suspend fun translateMarkdown(
        content: String,
        prefs: TranslationPreferences,
        onPartialResult: ((String) -> Unit)? = null
    ): Result<String> {
        if (content.isBlank()) return Result.success(content)
        val baseUrl = when (prefs.backend) {
            TranslationBackend.ON_DEVICE -> "on-device"
            TranslationBackend.GOOGLE_TRANSLATE -> "google-translate"
            TranslationBackend.OLLAMA, TranslationBackend.LLAMA_CPP -> normalizeBaseUrl(prefs.baseUrl)
                ?: return Result.failure(IllegalArgumentException("Invalid translation server URL"))
        }
        val model = when (prefs.backend) {
            TranslationBackend.ON_DEVICE -> OnDevicePlamoEngine.DEFAULT_MODEL_FILE_NAME
            TranslationBackend.GOOGLE_TRANSLATE -> "google"
            TranslationBackend.OLLAMA, TranslationBackend.LLAMA_CPP ->
                prefs.modelName.trim().ifBlank { TranslationPreferences.DEFAULT_MODEL_NAME }
        }
        val targetLang = normalizeLanguageCode(prefs.targetLanguage)
        val cacheKey = "v3|${prefs.backend.name}|$baseUrl|$model|$targetLang|${content.hashCode()}|${content.length}"
        val diskKey = "tr_v3_${cacheKey.hashCode().toUInt().toString(16)}_${content.length}"

        cacheMutex.withLock {
            cache[cacheKey]?.let { return Result.success(it) }
        }
        diskCache.read(diskKey)?.takeIf { it.isNotBlank() }?.let { cachedDisk ->
            cacheMutex.withLock { cache[cacheKey] = cachedDisk }
            return Result.success(cachedDisk)
        }

        return try {
            val chunkLimit = when (prefs.backend) {
                TranslationBackend.ON_DEVICE -> ON_DEVICE_CHUNK_CHARS
                TranslationBackend.GOOGLE_TRANSLATE -> GOOGLE_CHUNK_CHARS
                TranslationBackend.OLLAMA, TranslationBackend.LLAMA_CPP -> MAX_CHUNK_CHARS
            }
            val translated = MarkdownPreservingTranslator.translate(
                markdown = content,
                chunkLimit = chunkLimit,
                translateText = { batchText ->
                    requestTranslation(
                        baseUrl = baseUrl,
                        backend = prefs.backend,
                        model = model,
                        text = batchText,
                        targetLang = targetLang
                    )
                },
                onPartialResult = onPartialResult
            )
            cacheMutex.withLock {
                if (cache.size >= MAX_CACHE_ENTRIES) {
                    val oldest = cache.entries.firstOrNull()?.key
                    if (oldest != null) cache.remove(oldest)
                }
                cache[cacheKey] = translated
            }
            diskCache.write(diskKey, translated)
            Result.success(translated)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun clearCache() {
        cacheMutex.withLock { cache.clear() }
    }

    private suspend fun requestTranslation(
        baseUrl: String,
        backend: TranslationBackend,
        model: String,
        text: String,
        targetLang: String
    ): String {
        val prompt = buildPlamo3Prompt(text, targetLang)
        val maxTokens = adaptiveMaxTokens(text)
        return when (backend) {
            TranslationBackend.ON_DEVICE -> {
                onDeviceEngine.generateTranslation(prompt, maxTokens).ifBlank { text }
            }

            TranslationBackend.GOOGLE_TRANSLATE -> {
                requestGoogleTranslate(text, targetLang).ifBlank { text }
            }

            TranslationBackend.OLLAMA -> {
                val res = httpClient.post("$baseUrl/api/generate") {
                    contentType(ContentType.Application.Json)
                    setBody(
                        OllamaGenerateRequest(
                            model = model,
                            prompt = prompt,
                            raw = true,
                            stream = false,
                            options = OllamaGenerateOptions(
                                temperature = 0.0,
                                numPredict = maxTokens,
                                stop = PLAMO_STOP_TOKENS
                            )
                        )
                    )
                }
                if (!res.status.isSuccess()) {
                    throw GitHubApiException(res.status.value, "Ollama translation failed (${res.status.value})")
                }
                val parsed = json.decodeFromString<OllamaGenerateResponse>(res.body())
                parsed.response.trim().ifBlank { text }
            }

            TranslationBackend.LLAMA_CPP -> {
                val res = httpClient.post("$baseUrl/v1/completions") {
                    contentType(ContentType.Application.Json)
                    setBody(
                        LlamaCppCompletionRequest(
                            model = model,
                            prompt = prompt,
                            temperature = 0.0,
                            maxTokens = maxTokens,
                            stop = PLAMO_STOP_TOKENS,
                            stream = false
                        )
                    )
                }
                if (!res.status.isSuccess()) {
                    throw GitHubApiException(res.status.value, "llama.cpp translation failed (${res.status.value})")
                }
                val parsed = json.decodeFromString<LlamaCppCompletionResponse>(res.body())
                parsed.choices.firstOrNull()?.text?.trim()?.ifBlank { text } ?: text
            }
        }
    }

    private suspend fun requestGoogleTranslate(text: String, targetLang: String): String {
        val clients = listOf("gtx", "dict-chrome-ex")
        var lastError: Exception? = null
        for (client in clients) {
            try {
                val res = httpClient.post("https://translate.googleapis.com/translate_a/single") {
                    parameter("client", client)
                    parameter("sl", "auto")
                    parameter("tl", targetLang)
                    parameter("dt", "t")
                    setBody(
                        FormDataContent(
                            Parameters.build {
                                append("q", text)
                            }
                        )
                    )
                }
                if (res.status.value == 429 || res.status.value >= 500) {
                    lastError = GitHubApiException(res.status.value, "Google Translate HTTP ${res.status.value}")
                    continue
                }
                if (!res.status.isSuccess()) {
                    throw GitHubApiException(res.status.value, "Google Translate failed (${res.status.value})")
                }
                val root = json.parseToJsonElement(res.body<String>()).jsonArray
                val sentences = root.firstOrNull()?.jsonArray ?: return text
                val result = buildString {
                    for (entry in sentences) {
                        val segment = entry.jsonArray.firstOrNull()?.jsonPrimitive?.content ?: continue
                        append(segment)
                    }
                }
                if (result.isNotBlank()) return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("Google Translate request failed")
    }

    @Serializable
    private data class OllamaGenerateOptions(
        val temperature: Double = 0.0,
        @SerialName("num_predict") val numPredict: Int = 512,
        val stop: List<String> = PLAMO_STOP_TOKENS
    )

    @Serializable
    private data class OllamaGenerateRequest(
        val model: String,
        val prompt: String,
        val raw: Boolean = true,
        val stream: Boolean = false,
        val options: OllamaGenerateOptions = OllamaGenerateOptions()
    )

    @Serializable
    private data class OllamaGenerateResponse(
        val response: String = ""
    )

    @Serializable
    private data class LlamaCppCompletionRequest(
        val model: String,
        val prompt: String,
        val temperature: Double = 0.0,
        @SerialName("max_tokens") val maxTokens: Int = 512,
        val stop: List<String> = PLAMO_STOP_TOKENS,
        val stream: Boolean = false
    )

    @Serializable
    private data class LlamaCppChoice(
        val text: String = ""
    )

    @Serializable
    private data class LlamaCppCompletionResponse(
        val choices: List<LlamaCppChoice> = emptyList()
    )

    internal sealed interface MarkdownSegment {
        data class Verbatim(val text: String) : MarkdownSegment
        data class Prose(val text: String) : MarkdownSegment
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 128
        internal const val MAX_CHUNK_CHARS = 1200
        internal const val ON_DEVICE_CHUNK_CHARS = 600
        internal const val GOOGLE_CHUNK_CHARS = 3000
        private const val MAX_OUTPUT_TOKENS = 768
        internal val PLAMO_STOP_TOKENS = listOf("<|plamo:tag|>", "<|plamo:bos|>")

        internal fun createDefaultTranslationHttpClient(): HttpClient = createDefaultPlatformHttpClient {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true })
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000L
                requestTimeoutMillis = 120_000L
                socketTimeoutMillis = 120_000L
            }
        }

        internal fun normalizeBaseUrl(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return null
            val parsed = runCatching { Url(trimmed) }.getOrNull() ?: return null
            val scheme = parsed.protocol.name.lowercase()
            if (scheme != "http" && scheme != "https") return null
            if (parsed.host.isBlank()) return null
            return trimmed
        }

        internal fun normalizeLanguageCode(lang: String): String = when (lang.trim().lowercase()) {
            "ja", "japanese", "日本語" -> "ja"
            "en", "english", "英語" -> "en"
            else -> lang.trim().lowercase().ifBlank { TranslationPreferences.DEFAULT_TARGET_LANGUAGE }
        }

        /**
         * Builds a PFML3 translation prompt for PLaMo-3-Translate.
         * Does not prepend `<|plamo:bos|>` because Ollama / llama.cpp add BOS automatically.
         */
        internal fun buildPlamo3Prompt(text: String, targetLang: String): String {
            val tgt = normalizeLanguageCode(targetLang)
            return buildString {
                append("<|plamo:tag|>dataset<|plamo:msg|>translation")
                append("<|plamo:tag|>input<|plamo:msg|>")
                append(text.trim())
                append("<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>")
                append(tgt)
                append("<|plamo:msg|>")
            }
        }

        internal fun adaptiveMaxTokens(text: String): Int {
            val n = text.trim().length.coerceAtLeast(1)
            return (n * 2 + 64).coerceIn(96, MAX_OUTPUT_TOKENS)
        }

        internal fun hasTranslatableText(text: String): Boolean {
            val stripped = text
                .replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
                .replace(Regex("https?://\\S+"), "")
                .trim()
            return stripped.any { it.isLetter() }
        }

        /**
         * Splits Markdown into alternating prose and verbatim fenced code block segments
         * so code blocks are never altered by the translation model.
         */
        internal fun splitMarkdownSegments(markdown: String): List<MarkdownSegment> {
            val lines = markdown.split('\n')
            val segments = mutableListOf<MarkdownSegment>()
            val buffer = StringBuilder()
            var inFence = false
            var fenceChar = '`'
            var fenceLen = 0

            fun flush(asVerbatim: Boolean) {
                if (buffer.isEmpty()) return
                val text = buffer.toString()
                buffer.setLength(0)
                segments += if (asVerbatim) MarkdownSegment.Verbatim(text) else MarkdownSegment.Prose(text)
            }

            lines.forEachIndexed { idx, line ->
                val trimmed = line.trimStart()
                val suffix = if (idx < lines.lastIndex) "\n" else ""
                if (!inFence) {
                    val match = FENCE_OPEN_REGEX.matchEntire(trimmed)
                    if (match != null) {
                        flush(asVerbatim = false)
                        inFence = true
                        val marker = match.groupValues[1]
                        fenceChar = marker[0]
                        fenceLen = marker.length
                        buffer.append(line).append(suffix)
                    } else {
                        buffer.append(line).append(suffix)
                    }
                } else {
                    buffer.append(line).append(suffix)
                    val isClose = trimmed.isNotEmpty() &&
                        trimmed.all { it == fenceChar || it == ' ' || it == '\t' } &&
                        trimmed.count { it == fenceChar } >= fenceLen &&
                        trimmed.trimEnd().all { it == fenceChar }
                    if (isClose) {
                        flush(asVerbatim = true)
                        inFence = false
                    }
                }
            }
            flush(asVerbatim = inFence)
            return segments
        }

        internal fun chunkProse(text: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
            if (text.length <= maxChars) return listOf(text)
            val paragraphs = text.split("\n\n")
            val chunks = mutableListOf<String>()
            val current = StringBuilder()

            for (para in paragraphs) {
                if (current.isNotEmpty() && current.length + 2 + para.length > maxChars) {
                    chunks += current.toString()
                    current.setLength(0)
                }
                if (para.length > maxChars) {
                    if (current.isNotEmpty()) {
                        chunks += current.toString()
                        current.setLength(0)
                    }
                    // Split oversized paragraph by single newlines if possible
                    val lines = para.split('\n')
                    val lineBuf = StringBuilder()
                    for (line in lines) {
                        if (lineBuf.isNotEmpty() && lineBuf.length + 1 + line.length > maxChars) {
                            chunks += lineBuf.toString()
                            lineBuf.setLength(0)
                        }
                        if (lineBuf.isNotEmpty()) lineBuf.append('\n')
                        lineBuf.append(line)
                    }
                    if (lineBuf.isNotEmpty()) chunks += lineBuf.toString()
                } else {
                    if (current.isNotEmpty()) current.append("\n\n")
                    current.append(para)
                }
            }
            if (current.isNotEmpty()) chunks += current.toString()
            return chunks
        }

        private val FENCE_OPEN_REGEX = Regex("""^(`{3,}|~{3,}).*""")
    }
}
