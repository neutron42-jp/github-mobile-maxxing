package dev.maxxing.github.network

import com.llamatik.core.platform.GenStream
import com.llamatik.core.platform.LlamaBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface OnDeviceModelState {
    data object NotDownloaded : OnDeviceModelState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long?) : OnDeviceModelState
    data class Ready(val modelPath: String, val sizeBytes: Long) : OnDeviceModelState
    data class Error(val message: String) : OnDeviceModelState
}

/**
 * Manages downloading and running the compact on-device PLaMo-3-Translate 0.8B GGUF model
 * via Llamatik (`llama.cpp` v1.1.0 with native `plamo3` architecture support).
 */
class OnDevicePlamoEngine(
    private val modelFileName: String = DEFAULT_MODEL_FILE_NAME,
    private val downloadUrl: String = DEFAULT_MODEL_DOWNLOAD_URL,
    private val expectedSizeBytes: Long = DEFAULT_MODEL_SIZE_BYTES
) {
    private val inferenceMutex = Mutex()
    private val downloadMutex = Mutex()
    private var loadedModelPath: String? = null

    private val _modelState = MutableStateFlow<OnDeviceModelState>(resolveInitialState())
    val modelState: StateFlow<OnDeviceModelState> = _modelState.asStateFlow()

    private fun resolveInitialState(): OnDeviceModelState {
        val path = defaultOnDeviceModelFilePath(modelFileName) ?: return OnDeviceModelState.NotDownloaded
        val size = onDeviceFileSizeOrNull(path)
        return if (size != null && size >= MIN_VALID_MODEL_BYTES) {
            OnDeviceModelState.Ready(path, size)
        } else {
            OnDeviceModelState.NotDownloaded
        }
    }

    fun refreshState(): OnDeviceModelState {
        val current = _modelState.value
        if (current is OnDeviceModelState.Downloading) return current
        val next = resolveInitialState()
        _modelState.value = next
        return next
    }

    suspend fun downloadModel(): Result<String> = downloadMutex.withLock {
        val existing = resolveInitialState()
        if (existing is OnDeviceModelState.Ready) {
            _modelState.value = existing
            return@withLock Result.success(existing.modelPath)
        }
        val destPath = defaultOnDeviceModelFilePath(modelFileName)
            ?: return@withLock Result.failure(IllegalStateException("Model storage directory unavailable"))

        _modelState.value = OnDeviceModelState.Downloading(0L, expectedSizeBytes)
        return@withLock try {
            downloadOnDeviceModelAtomically(
                url = downloadUrl,
                destinationPath = destPath,
                expectedSizeBytes = expectedSizeBytes
            ) { downloaded, total ->
                _modelState.value = OnDeviceModelState.Downloading(downloaded, total ?: expectedSizeBytes)
            }
            val finalSize = onDeviceFileSizeOrNull(destPath) ?: expectedSizeBytes
            _modelState.value = OnDeviceModelState.Ready(destPath, finalSize)
            Result.success(destPath)
        } catch (e: CancellationException) {
            _modelState.value = resolveInitialState()
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Download failed"
            _modelState.value = OnDeviceModelState.Error(msg)
            Result.failure(e)
        }
    }

    suspend fun deleteModel(): Boolean = inferenceMutex.withLock {
        downloadMutex.withLock {
            if (loadedModelPath != null) {
                runCatching { LlamaBridge.shutdown() }
                loadedModelPath = null
            }
            val path = defaultOnDeviceModelFilePath(modelFileName)
            val deleted = if (path != null) deleteOnDeviceFile(path) else true
            _modelState.value = OnDeviceModelState.NotDownloaded
            deleted
        }
    }

    suspend fun generateTranslation(prompt: String, maxTokens: Int): String = withContext(Dispatchers.Default) {
        inferenceMutex.withLock {
            val state = refreshState()
            val modelPath = (state as? OnDeviceModelState.Ready)?.modelPath
                ?: throw IllegalStateException("PLaMo-3 0.8B model is not downloaded yet. Download it in Settings.")

            if (loadedModelPath != modelPath) {
                LlamaBridge.updateGenerateParams(
                    temperature = 0.0f,
                    maxTokens = maxTokens,
                    topP = 1.0f,
                    topK = 1,
                    repeatPenalty = 1.0f,
                    contextLength = CONTEXT_LENGTH,
                    numThreads = DEFAULT_THREADS,
                    useMmap = true,
                    flashAttention = false,
                    batchSize = DEFAULT_BATCH_SIZE,
                    gpuLayers = 0
                )
                val ok = LlamaBridge.initGenerateModel(modelPath)
                if (!ok) {
                    throw IllegalStateException("Failed to initialize on-device PLaMo-3 model")
                }
                loadedModelPath = modelPath
            } else {
                LlamaBridge.updateGenerateParams(
                    temperature = 0.0f,
                    maxTokens = maxTokens,
                    topP = 1.0f,
                    topK = 1,
                    repeatPenalty = 1.0f,
                    contextLength = CONTEXT_LENGTH,
                    numThreads = DEFAULT_THREADS,
                    useMmap = true,
                    flashAttention = false,
                    batchSize = DEFAULT_BATCH_SIZE,
                    gpuLayers = 0
                )
            }

            val raw = generateWithStopDetection(prompt)
            cleanPlamo3Output(raw)
        }
    }

    /**
     * Streams tokens from [LlamaBridge.generateStream] and cancels native generation immediately
     * when a PLaMo-3 stop marker (`<|plamo:`) appears, avoiding generating up to `maxTokens`.
     */
    private suspend fun generateWithStopDetection(prompt: String): String {
        val output = StringBuilder()
        val done = CompletableDeferred<Unit>()
        var stoppedEarly = false
        var streamError: String? = null

        LlamaBridge.generateStream(
            prompt,
            object : GenStream {
                override fun onDelta(text: String) {
                    if (stoppedEarly) return
                    output.append(text)
                    val current = output.toString()
                    if (STOP_MARKERS.any { current.contains(it) }) {
                        stoppedEarly = true
                        runCatching { LlamaBridge.nativeCancelGenerate() }
                        done.complete(Unit)
                    }
                }

                override fun onComplete() {
                    done.complete(Unit)
                }

                override fun onError(message: String) {
                    if (!stoppedEarly) {
                        streamError = message
                    }
                    done.complete(Unit)
                }
            }
        )

        done.await()
        val err = streamError
        if (err != null && output.isEmpty()) {
            throw IllegalStateException("On-device translation failed: $err")
        }
        return output.toString()
    }

    companion object {
        const val DEFAULT_MODEL_FILE_NAME = "plamo-3-translate-0.8b-Q4_K_M.gguf"
        const val DEFAULT_MODEL_DOWNLOAD_URL =
            "https://huggingface.co/pfnet/plamo-3-translate-0.8b-GGUF/resolve/main/plamo-3-translate-0.8b-Q4_K_M.gguf"
        const val DEFAULT_MODEL_SIZE_BYTES = 573_126_848L
        private const val MIN_VALID_MODEL_BYTES = 100_000_000L
        private const val CONTEXT_LENGTH = 2048
        private const val DEFAULT_THREADS = 4
        private const val DEFAULT_BATCH_SIZE = 512
        private val STOP_MARKERS = listOf("<|plamo:tag|>", "<|plamo:bos|>", "<|plamo:eos|>", "<|plamo:")

        internal fun cleanPlamo3Output(raw: String): String {
            var result = raw
            for (marker in STOP_MARKERS) {
                val idx = result.indexOf(marker)
                if (idx >= 0) {
                    result = result.substring(0, idx)
                }
            }
            return result.trim()
        }
    }
}
