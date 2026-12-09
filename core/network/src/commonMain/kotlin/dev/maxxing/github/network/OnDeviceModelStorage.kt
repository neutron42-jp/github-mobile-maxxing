package dev.maxxing.github.network

internal expect fun defaultOnDeviceModelFilePath(fileName: String): String?

internal expect fun onDeviceFileSizeOrNull(path: String): Long?

internal expect fun deleteOnDeviceFile(path: String): Boolean

internal expect suspend fun downloadOnDeviceModelAtomically(
    url: String,
    destinationPath: String,
    expectedSizeBytes: Long?,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit
)
