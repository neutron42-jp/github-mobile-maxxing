@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.maxxing.github.network

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.Foundation.closeFile
import platform.Foundation.create
import platform.Foundation.fileHandleForWritingAtPath
import platform.Foundation.writeData

internal actual fun defaultOnDeviceModelFilePath(fileName: String): String? {
    val dirs = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
    val base = dirs.firstOrNull() as? String ?: return null
    val dir = "$base/github-mobile-maxxing/models"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = dir,
        withIntermediateDirectories = true,
        attributes = null,
        error = null
    )
    return "$dir/$fileName"
}

internal actual fun onDeviceFileSizeOrNull(path: String): Long? {
    val fm = NSFileManager.defaultManager
    if (!fm.fileExistsAtPath(path)) return null
    val attrs = fm.attributesOfItemAtPath(path, error = null) ?: return null
    val size = (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: return null
    return size.takeIf { it > 0L }
}

internal actual fun deleteOnDeviceFile(path: String): Boolean {
    val fm = NSFileManager.defaultManager
    if (!fm.fileExistsAtPath(path)) return true
    return fm.removeItemAtPath(path, error = null)
}

internal actual suspend fun downloadOnDeviceModelAtomically(
    url: String,
    destinationPath: String,
    expectedSizeBytes: Long?,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit
) = withContext(Dispatchers.Default) {
    val fm = NSFileManager.defaultManager
    val tmpPath = "$destinationPath.part"
    if (fm.fileExistsAtPath(tmpPath)) {
        fm.removeItemAtPath(tmpPath, error = null)
    }
    fm.createFileAtPath(tmpPath, contents = null, attributes = null)
    val handle = NSFileHandle.fileHandleForWritingAtPath(tmpPath)
        ?: throw IllegalStateException("Failed to open temp model file for writing")
    try {
        var lastReported = 0L
        downloadBinaryAsset(
            url = url,
            expectedSizeBytes = expectedSizeBytes
        ) { bytes, length, downloaded, total ->
            val data = bytes.usePinned { pinned ->
                NSData.create(bytes = pinned.addressOf(0), length = length.toULong())
            }
            handle.writeData(data)
            if (downloaded - lastReported >= 256 * 1024L || (total != null && downloaded >= total)) {
                lastReported = downloaded
                onProgress(downloaded, total)
            }
        }
        handle.closeFile()
        if (fm.fileExistsAtPath(destinationPath)) {
            fm.removeItemAtPath(destinationPath, error = null)
        }
        if (!fm.moveItemAtPath(tmpPath, toPath = destinationPath, error = null)) {
            throw IllegalStateException("Failed to move downloaded model into place")
        }
    } catch (t: Throwable) {
        runCatching { handle.closeFile() }
        fm.removeItemAtPath(tmpPath, error = null)
        throw t
    }
}
