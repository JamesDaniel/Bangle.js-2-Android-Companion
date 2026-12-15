package com.banglejs2.biometrics.ble

import android.content.Context
import com.banglejs2.biometrics.storage.LocalCsvStore
import com.banglejs2.biometrics.storage.RemoteFileInfo
import com.banglejs2.biometrics.storage.SyncProgress
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

class SyncManager(
    private val context: Context,
    private val store: LocalCsvStore,
) {

    companion object {
        private val BIO_FILE_REGEX = Regex("""^0db\.[0-9a-z]{8}\.bio\.(hrm|accel)\.csv$""")
    }

    suspend fun sync(
        deviceAddress: String,
        onProgress: (SyncProgress) -> Unit,
    ): SyncProgress {
        val client = NusBleClient(context)
        try {
            onProgress(SyncProgress(isSyncing = true, statusText = "Connecting to watch..."))
            client.connect(deviceAddress)

            onProgress(SyncProgress(isSyncing = true, statusText = "Fetching 0db index..."))
            client.sendCommand("DB.syncManifest(\"bio\")")
            val indexFiles = awaitIndex(client)

            val filesToSync = indexFiles
                .filter { BIO_FILE_REGEX.matches(it.name) && it.size > 0L }
                .distinctBy { it.name }

            if (filesToSync.isEmpty()) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "No 'bio' CSV files found on watch",
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            val totalBytes = filesToSync.sumOf { it.size }
            var transferred = 0L
            var syncedCount = 0
            // Last file received and verified per namespace (each namespace has its own index).
            val lastSyncedByNs = mutableMapOf<String, String>()

            for ((idx, remote) in filesToSync.withIndex()) {
                val tmpFile = store.getTempFile(remote.name)
                if (tmpFile.exists()) tmpFile.delete()

                val expectedSize = streamFileToDisk(
                    client = client,
                    filename = remote.name,
                    fileIndex = idx + 1,
                    fileTotal = filesToSync.size,
                    destFile = tmpFile,
                    baseTransferred = transferred,
                    totalBytes = totalBytes,
                    onProgress = onProgress,
                )

                if (expectedSize == null) {
                    tmpFile.delete()
                    continue
                }

                transferred += tmpFile.length()
                val verifyErr = store.verifyDownloadedFile(tmpFile, expectedSize)
                if (verifyErr != null) {
                    tmpFile.delete()
                    throw IllegalStateException("Verification failed for ${remote.name}: $verifyErr")
                }

                store.commitTempFile(remote.name)
                syncedCount++
                namespaceOf(remote.name)?.let { lastSyncedByNs[it] = remote.name }
            }

            // Every file above was downloaded and verified (any failure aborts the sync), so ack
            // by asking the watch to delete, per namespace index, up to the last file we received.
            // Files that closed after the index was sent are not in the index and are kept.
            for ((_, upToFile) in lastSyncedByNs) {
                deleteRemoteUpTo(client, upToFile)
            }

            val done = SyncProgress(
                isSyncing = false,
                statusText = if (syncedCount == 0) {
                    "No 'bio' CSV files remaining on watch"
                } else {
                    "Synced ${formatBytes(transferred)} ($syncedCount files)"
                },
                bytesTransferred = transferred,
                totalBytesToSync = totalBytes,
                lastSyncedAtMs = System.currentTimeMillis(),
            )
            onProgress(done)
            return done
        } finally {
            client.close()
        }
    }

    private suspend fun awaitIndex(client: NusBleClient): List<RemoteFileInfo> {
        var lastLine: String? = null
        val began = withTimeoutOrNull(20_000L) {
            for (line in client.incomingLines) {
                val clean = line.trimStart('>', ' ')
                lastLine = clean
                if (clean.startsWith("0DB:INDEX:BEGIN:")) {
                    return@withTimeoutOrNull true
                } else if (clean.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(clean.removePrefix("0DB:ERR:"))
                }
            }
            throw IllegalStateException("Watch disconnected before sending index")
        }
        if (began == null) {
            throw IllegalStateException(
                "Timed out waiting for 0DB:INDEX:BEGIN (rx=${client.rxBytesTotal}, last: ${lastLine ?: "none"})",
            )
        }

        val files = mutableListOf<RemoteFileInfo>()
        while (true) {
            val lineResult = withTimeoutOrNull(15_000L) {
                client.incomingLines.receiveCatching()
            } ?: throw IllegalStateException("Timed out receiving index (rx=${client.rxBytesTotal})")

            val line = lineResult.getOrNull()
                ?: throw IllegalStateException("Watch disconnected while sending index")

            val clean = line.trimStart('>', ' ')
            if (clean == "0DB:INDEX:END") break
            if (clean.endsWith("0DB:INDEX:END")) {
                val before = clean.removeSuffix("0DB:INDEX:END").trim()
                parseIndexLine(before)?.let { files.add(it) }
                break
            }
            if (clean.startsWith("0DB:ERR:")) {
                throw IllegalStateException(clean.removePrefix("0DB:ERR:"))
            }
            if (isConsoleNoise(clean)) continue

            parseIndexLine(clean)?.let { files.add(it) }
        }
        return files
    }

    private fun parseIndexLine(line: String): RemoteFileInfo? {
        val commaIdx = line.indexOf(',')
        if (commaIdx <= 0) return null
        val name = line.substring(0, commaIdx).trim()
        val size = line.substring(commaIdx + 1).trim().toLongOrNull() ?: return null
        return RemoteFileInfo(name = name, size = size)
    }

    private fun namespaceOf(filename: String): String? {
        return BIO_FILE_REGEX.matchEntire(filename)?.groupValues?.get(1)
    }

    private suspend fun deleteRemoteUpTo(client: NusBleClient, upToFilename: String): Int {
        client.sendCommand("DB.deleteUpTo(\"$upToFilename\")")
        var lastLine: String? = null
        val count = withTimeoutOrNull(60_000L) {
            // The watch erases the files, rebuilds its index, then replies.
            for (line in client.incomingLines) {
                val clean = line.trimStart('>', ' ')
                lastLine = clean
                if (clean.startsWith("0DB:DEL:")) {
                    return@withTimeoutOrNull clean.removePrefix("0DB:DEL:").toIntOrNull() ?: 0
                } else if (clean.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(clean.removePrefix("0DB:ERR:"))
                }
            }
            throw IllegalStateException("Watch disconnected before confirming delete up to $upToFilename")
        }
        return count ?: throw IllegalStateException(
            "Timed out waiting for 0DB:DEL for $upToFilename (rx=${client.rxBytesTotal}, last: ${lastLine ?: "none"})",
        )
    }

    private suspend fun streamFileToDisk(
        client: NusBleClient,
        filename: String,
        fileIndex: Int,
        fileTotal: Int,
        destFile: File,
        baseTransferred: Long,
        totalBytes: Long,
        onProgress: (SyncProgress) -> Unit,
    ): Long? {
        onProgress(
            SyncProgress(
                isSyncing = true,
                statusText = "Downloading ($fileIndex/$fileTotal) $filename...",
                currentFile = filename,
                bytesTransferred = baseTransferred,
                totalBytesToSync = totalBytes,
            ),
        )
        client.sendCommand("DB.syncFile(\"$filename\")")

        // 1. Wait for 0DB:BEGIN:<size> or 0DB:SKIP
        var lastLine: String? = null
        var skipped = false
        val expectedSize = withTimeoutOrNull(20_000L) {
            for (line in client.incomingLines) {
                val clean = line.trimStart('>', ' ')
                lastLine = clean
                if (clean == "0DB:SKIP") {
                    skipped = true
                    return@withTimeoutOrNull 0L
                } else if (clean.startsWith("0DB:BEGIN:")) {
                    return@withTimeoutOrNull clean.removePrefix("0DB:BEGIN:").toLongOrNull() ?: 0L
                } else if (clean.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(clean.removePrefix("0DB:ERR:"))
                }
            }
            throw IllegalStateException("Watch disconnected before file start")
        } ?: throw IllegalStateException(
            "Timed out waiting for 0DB:BEGIN for $filename (rx=${client.rxBytesTotal}, last: ${lastLine ?: "none"})",
        )

        if (skipped) return null

        // 2. Stream raw CSV lines until 0DB:EOF (with per-line idle timeout)
        var fileBytes = 0L
        var lastUiUpdateBytes = 0L
        BufferedWriter(FileWriter(destFile, false)).use { writer ->
            while (true) {
                val lineResult = withTimeoutOrNull(15_000L) {
                    client.incomingLines.receiveCatching()
                } ?: throw IllegalStateException("Timed out mid-transfer for $filename")

                val rawLine = lineResult.getOrNull()
                    ?: throw IllegalStateException("Watch disconnected mid-transfer")
                // Strip REPL prompts (">") that Espruino can prepend to any line.
                val line = rawLine.trimStart('>', ' ')

                if (line == "0DB:EOF") break
                if (line.endsWith("0DB:EOF")) {
                    val before = line.removeSuffix("0DB:EOF")
                    if (before.isNotEmpty() && !isConsoleNoise(before)) {
                        writer.write(before)
                        writer.write("\n")
                        fileBytes += before.length + 1
                    }
                    break
                }
                if (line.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(line.removePrefix("0DB:ERR:"))
                }
                if (isConsoleNoise(line)) continue

                writer.write(line)
                writer.write("\n")
                fileBytes += line.length + 1

                if (fileBytes - lastUiUpdateBytes >= 4096) {
                    lastUiUpdateBytes = fileBytes
                    onProgress(
                        SyncProgress(
                            isSyncing = true,
                            statusText = "Downloading ($fileIndex/$fileTotal) $filename...",
                            currentFile = filename,
                            bytesTransferred = baseTransferred + fileBytes,
                            totalBytesToSync = totalBytes,
                        ),
                    )
                }
            }
        }
        return expectedSize
    }

    private fun isConsoleNoise(line: String): Boolean {
        if (line.isEmpty()) return true
        if (line == ">") return true
        if (line.startsWith("=undefined")) return true
        if (line.startsWith("[bio]") || line.startsWith("[0db]")) return true
        return false
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    }
}
