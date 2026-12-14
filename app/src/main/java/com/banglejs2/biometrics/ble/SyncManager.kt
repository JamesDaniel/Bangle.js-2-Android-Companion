package com.banglejs2.biometrics.ble

import android.content.Context
import com.banglejs2.biometrics.storage.LocalCsvStore
import com.banglejs2.biometrics.storage.RemoteFileInfo
import com.banglejs2.biometrics.storage.SyncManifest
import com.banglejs2.biometrics.storage.SyncProgress
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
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

            onProgress(SyncProgress(isSyncing = true, statusText = "Fetching 0db manifest..."))
            client.sendCommand("DB.syncManifest()")
            val manifest = awaitManifest(client)

            if (manifest.files.isEmpty()) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "No 0db CSV files found on watch",
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            val filesToSync = manifest.files.filter { remote ->
                BIO_FILE_REGEX.matches(remote.name)
            }
            if (filesToSync.isEmpty()) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "No 'bio' CSV files (${manifest.files.size} other 0db files)",
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            // Track the latest confirmed file per namespace so we can blanket-delete <= that sequence
            val lastConfirmedByNs = mutableMapOf<String, String>()
            for (remote in filesToSync) {
                if (remote.complete && store.isFileVerifiedComplete(remote.name)) {
                    val ns = namespaceOf(remote.name) ?: continue
                    val prev = lastConfirmedByNs[ns]
                    if (prev == null || remote.name > prev) {
                        lastConfirmedByNs[ns] = remote.name
                    }
                }
            }

            // Download whole files not yet verified & stored locally
            val plan = filesToSync.filter { remote ->
                remote.size > 0 && !(remote.complete && store.isFileVerifiedComplete(remote.name))
            }

            val totalBytes = plan.sumOf { it.size }
            if (totalBytes == 0L) {
                var deletedCount = 0
                for ((_, upToFile) in lastConfirmedByNs) {
                    deletedCount += deleteRemoteUpTo(client, upToFile)
                }
                val status = if (deletedCount > 0) {
                    "Cleaned up $deletedCount already-synced files"
                } else {
                    "Already up to date (${filesToSync.size} files)"
                }
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = status,
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            var transferred = 0L
            for (remote in plan) {
                val tmpFile = store.getTempFile(remote.name)
                if (tmpFile.exists()) tmpFile.delete()

                val expectedSize = streamFileToDisk(
                    client = client,
                    filename = remote.name,
                    destFile = tmpFile,
                    baseTransferred = transferred,
                    totalBytes = totalBytes,
                    onProgress = onProgress,
                )
                transferred += tmpFile.length()

                val verifyErr = store.verifyDownloadedFile(
                    file = tmpFile,
                    expectedSize = expectedSize,
                    isComplete = remote.complete,
                )
                if (verifyErr != null) {
                    tmpFile.delete()
                    throw IllegalStateException("Verification failed for ${remote.name}: $verifyErr")
                }

                store.commitTempFile(remote.name)
                if (remote.complete) {
                    store.markFileVerifiedComplete(remote.name)
                }
                val ns = namespaceOf(remote.name)
                if (ns != null) {
                    val prev = lastConfirmedByNs[ns]
                    if (prev == null || remote.name > prev) {
                        lastConfirmedByNs[ns] = remote.name
                    }
                }
            }

            for ((_, upToFile) in lastConfirmedByNs) {
                deleteRemoteUpTo(client, upToFile)
            }

            val done = SyncProgress(
                isSyncing = false,
                statusText = "Synced ${formatBytes(transferred)}",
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

    private suspend fun awaitManifest(client: NusBleClient): SyncManifest =
        withTimeout(10_000L) {
            for (line in client.incomingLines) {
                if (line.startsWith("0DB:MANIFEST:")) {
                    val jsonStr = line.removePrefix("0DB:MANIFEST:")
                    val obj = JSONObject(jsonStr)
                    val filesArr = obj.getJSONArray("files")
                    val files = buildList {
                        for (i in 0 until filesArr.length()) {
                            val item = filesArr.getJSONObject(i)
                            add(
                                RemoteFileInfo(
                                    name = item.getString("name"),
                                    size = item.getLong("size"),
                                    complete = item.optBoolean("complete", false),
                                ),
                            )
                        }
                    }
                    return@withTimeout SyncManifest(files = files)
                } else if (line.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(line.removePrefix("0DB:ERR:"))
                }
            }
            throw IllegalStateException("Watch disconnected before sending manifest")
        }

    private fun namespaceOf(filename: String): String? {
        return BIO_FILE_REGEX.matchEntire(filename)?.groupValues?.get(1)
    }

    private suspend fun deleteRemoteUpTo(client: NusBleClient, upToFilename: String): Int {
        client.sendCommand("DB.deleteUpTo(\"$upToFilename\")")
        return withTimeout(10_000L) {
            for (line in client.incomingLines) {
                if (line.startsWith("0DB:DEL:")) {
                    return@withTimeout line.removePrefix("0DB:DEL:").toIntOrNull() ?: 0
                } else if (line.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(line.removePrefix("0DB:ERR:"))
                }
            }
            throw IllegalStateException("Watch disconnected before confirming delete up to $upToFilename")
        }
    }

    private suspend fun streamFileToDisk(
        client: NusBleClient,
        filename: String,
        destFile: File,
        baseTransferred: Long,
        totalBytes: Long,
        onProgress: (SyncProgress) -> Unit,
    ): Long {
        onProgress(
            SyncProgress(
                isSyncing = true,
                statusText = "Downloading $filename...",
                currentFile = filename,
                bytesTransferred = baseTransferred,
                totalBytesToSync = totalBytes,
            ),
        )
        client.sendCommand("DB.syncFile(\"$filename\")")

        // 1. Wait for 0DB:BEGIN:<size>
        val expectedSize = withTimeout(10_000L) {
            for (line in client.incomingLines) {
                if (line.startsWith("0DB:BEGIN:")) {
                    return@withTimeout line.removePrefix("0DB:BEGIN:").toLongOrNull() ?: 0L
                } else if (line.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(line.removePrefix("0DB:ERR:"))
                }
            }
            throw IllegalStateException("Watch disconnected before file start")
        }

        // 2. Stream raw CSV lines until 0DB:EOF (with per-line idle timeout)
        var fileBytes = 0L
        var lastUiUpdateBytes = 0L
        BufferedWriter(FileWriter(destFile, false)).use { writer ->
            while (true) {
                val line = withTimeout(15_000L) {
                    client.incomingLines.receiveCatching().getOrNull()
                } ?: throw IllegalStateException("Watch disconnected mid-transfer")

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
                            statusText = "Downloading $filename...",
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
