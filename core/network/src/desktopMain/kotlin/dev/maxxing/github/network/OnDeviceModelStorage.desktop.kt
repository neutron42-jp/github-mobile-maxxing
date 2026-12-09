package dev.maxxing.github.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

internal actual fun defaultOnDeviceModelFilePath(fileName: String): String? = runCatching {
    val xdgData = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
        ?: "${System.getProperty("user.home")}/.local/share"
    val dir = File(File(xdgData, "github-mobile-maxxing"), "models").apply {
        if (!exists()) mkdirs()
    }
    File(dir, fileName).absolutePath
}.getOrNull()

internal actual fun onDeviceFileSizeOrNull(path: String): Long? = runCatching {
    val file = File(path)
    if (file.isFile && file.length() > 0L) file.length() else null
}.getOrNull()

internal actual fun deleteOnDeviceFile(path: String): Boolean = runCatching {
    val file = File(path)
    if (file.exists()) file.delete() else true
}.getOrDefault(false)

internal actual suspend fun downloadOnDeviceModelAtomically(
    url: String,
    destinationPath: String,
    expectedSizeBytes: Long?,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit
) = withContext(Dispatchers.IO) {
    val target = File(destinationPath)
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "${target.name}.part")
    if (tmp.exists()) tmp.delete()
    try {
        BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
            var lastReported = 0L
            downloadBinaryAsset(
                url = url,
                expectedSizeBytes = expectedSizeBytes
            ) { bytes, length, downloaded, total ->
                out.write(bytes, 0, length)
                if (downloaded - lastReported >= 256 * 1024L || (total != null && downloaded >= total)) {
                    lastReported = downloaded
                    onProgress(downloaded, total)
                }
            }
            out.flush()
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                throw IllegalStateException("Failed to move downloaded model to ${target.absolutePath}")
            }
        }
    } catch (t: Throwable) {
        tmp.delete()
        throw t
    }
}
