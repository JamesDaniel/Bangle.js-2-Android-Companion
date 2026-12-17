package com.banglejs2.biometrics.ble

import android.content.Context
import com.banglejs2.biometrics.storage.LocalCsvStore
import com.banglejs2.biometrics.storage.SyncProgress
import kotlinx.coroutines.withTimeoutOrNull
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
        private const val DELETE_BATCH_SIZE = 10
        private const val COMPACT_GARBAGE_THRESHOLD_MB = 1.0
        private const val COMPACT_LOW_FREE_THRESHOLD_MB = 1.0
    }

    suspend fun sync(
        deviceAddress: String,
        onProgress: (SyncProgress) -> Unit,
    ): SyncProgress {
        val client = NusBleClient(context)
        try {
            onProgress(SyncProgress(isSyncing = true, statusText = "Connecting to watch..."))
            client.connect(deviceAddress)

            onProgress(SyncProgress(isSyncing = true, statusText = "Scanning watch storage..."))
            loadAllFiles(client)

            onProgress(SyncProgress(isSyncing = true, statusText = "Listing syncable files..."))
            val filesToSync = listSyncableFiles(client)
                .filter { BIO_FILE_REGEX.matches(it) }
                .distinct()
                .sorted()

            if (filesToSync.isEmpty()) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "No 'bio' CSV files found on watch",
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            var transferred = 0L
            val syncedFiles = mutableListOf<String>()

            for ((idx, filename) in filesToSync.withIndex()) {
                val tmpFile = store.getTempFile(filename)
                if (tmpFile.exists()) tmpFile.delete()

                val bytes = streamFileToDisk(
                    client = client,
                    filename = filename,
                    fileIndex = idx + 1,
                    fileTotal = filesToSync.size,
                    destFile = tmpFile,
                    baseTransferred = transferred,
                    onProgress = onProgress,
                )

                if (bytes == 0L) {
                    tmpFile.delete()
                    syncedFiles.add(filename)
                    continue
                }

                store.commitTempFile(filename)
                transferred += bytes
                syncedFiles.add(filename)
            }

            if (syncedFiles.isNotEmpty()) {
                onProgress(
                    SyncProgress(
                        isSyncing = true,
                        statusText = "Deleting ${syncedFiles.size} synced file(s) from watch...",
                        bytesTransferred = transferred,
                    ),
                )
                for (batch in syncedFiles.chunked(DELETE_BATCH_SIZE)) {
                    deleteRemoteFiles(client, batch)
                }
            }

            val meta = fetchStorageMeta(client)
            if (meta != null && shouldCompact(meta)) {
                onProgress(
                    SyncProgress(
                        isSyncing = true,
                        statusText = "Compacting watch storage...",
                        bytesTransferred = transferred,
                    ),
                )
                compactRemoteStorage(client)
            }

            val done = SyncProgress(
                isSyncing = false,
                statusText = "Synced ${formatBytes(transferred)} (${syncedFiles.size} files)",
                bytesTransferred = transferred,
                lastSyncedAtMs = System.currentTimeMillis(),
            )
            onProgress(done)
            return done
        } finally {
            client.close()
        }
    }

    private suspend fun loadAllFiles(client: NusBleClient) {
        client.sendCommand("BLE.loadListOfAllFiles()")
        waitForLine(client, timeoutMs = 30_000L, label = "BLE:LOADED") { it == "BLE:LOADED" }
    }

    private suspend fun listSyncableFiles(client: NusBleClient): List<String> {
        client.sendCommand("BLE.listSyncableFiles()")
        val files = mutableListOf<String>()
        var started = false
        val completed = withTimeoutOrNull(30_000L) {
            for (raw in client.incomingLines) {
                val clean = raw.trimStart('>', ' ').trim()
                if (clean.isEmpty()) continue
                if (clean.startsWith("BLE:ERR:")) {
                    throw IllegalStateException(clean.removePrefix("BLE:ERR:"))
                }
                if (clean.startsWith("BLE:FILES:BEGIN:")) {
                    started = true
                    continue
                }
                if (clean == "BLE:FILES:END") {
                    return@withTimeoutOrNull true
                }
                if (started && !isConsoleNoise(clean)) {
                    files.add(clean)
                }
            }
            false
        } ?: throw IllegalStateException("Timed out waiting for BLE:FILES:END (rx=${client.rxBytesTotal})")
        if (!completed) throw IllegalStateException("Watch disconnected before BLE:FILES:END")
        return files
    }

    private suspend fun streamFileToDisk(
        client: NusBleClient,
        filename: String,
        fileIndex: Int,
        fileTotal: Int,
        destFile: File,
        baseTransferred: Long,
        onProgress: (SyncProgress) -> Unit,
    ): Long {
        onProgress(
            SyncProgress(
                isSyncing = true,
                statusText = "Downloading ($fileIndex/$fileTotal) $filename...",
                currentFile = filename,
                bytesTransferred = baseTransferred,
            ),
        )
        client.sendCommand("BLE.sendFiles([\"${escapeJs(filename)}\"])")

        waitForLine(client, timeoutMs = 20_000L, label = "BLE:STREAM:BEGIN") {
            it == "BLE:STREAM:BEGIN"
        }

        var fileBytes = 0L
        var lastUiUpdateBytes = 0L
        BufferedWriter(FileWriter(destFile, false)).use { writer ->
            while (true) {
                val lineResult = withTimeoutOrNull(15_000L) {
                    client.incomingLines.receiveCatching()
                } ?: throw IllegalStateException("Timed out mid-transfer for $filename")

                val rawLine = lineResult.getOrNull()
                    ?: throw IllegalStateException("Watch disconnected mid-transfer")
                val line = rawLine.trimStart('>', ' ')

                if (line == "BLE:STREAM:END") break
                if (line.endsWith("BLE:STREAM:END")) {
                    val before = line.removeSuffix("BLE:STREAM:END")
                    if (before.isNotEmpty() && !isConsoleNoise(before)) {
                        writer.write(before)
                        writer.write("\n")
                        fileBytes += before.length + 1
                    }
                    break
                }
                if (line.startsWith("BLE:ERR:")) {
                    throw IllegalStateException(line.removePrefix("BLE:ERR:"))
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
                        ),
                    )
                }
            }
        }
        return fileBytes
    }

    private suspend fun deleteRemoteFiles(client: NusBleClient, filenames: List<String>): Int {
        val arrayArg = filenames.joinToString(",") { "\"${escapeJs(it)}\"" }
        client.sendCommand("BLE.delete([$arrayArg])")
        val line = waitForLine(client, timeoutMs = 30_000L, label = "BLE:DEL") {
            it.startsWith("BLE:DEL:")
        }
        return line.removePrefix("BLE:DEL:").toIntOrNull() ?: 0
    }

    private suspend fun fetchStorageMeta(client: NusBleClient): JSONObject? {
        client.sendCommand("BLE.getStorageMeta()")
        val line = waitForLine(client, timeoutMs = 15_000L, label = "BLE:META") {
            it.startsWith("BLE:META:")
        }
        return runCatching { JSONObject(line.removePrefix("BLE:META:")) }.getOrNull()
    }

    private fun shouldCompact(meta: JSONObject): Boolean {
        val garbageMb = meta.optDouble("garbageMb", 0.0)
        val freeWritableMb = meta.optDouble("freeWritableMb", Double.MAX_VALUE)
        return garbageMb >= COMPACT_GARBAGE_THRESHOLD_MB ||
            (freeWritableMb < COMPACT_LOW_FREE_THRESHOLD_MB && garbageMb > 0.0)
    }

    private suspend fun compactRemoteStorage(client: NusBleClient) {
        client.sendCommand("BLE.compactStorage()")
        waitForLine(client, timeoutMs = 60_000L, label = "BLE:COMPACTED") { it == "BLE:COMPACTED" }
    }

    private suspend fun waitForLine(
        client: NusBleClient,
        timeoutMs: Long,
        label: String,
        predicate: (String) -> Boolean,
    ): String {
        var lastLine: String? = null
        val result = withTimeoutOrNull(timeoutMs) {
            for (raw in client.incomingLines) {
                val clean = raw.trimStart('>', ' ').trim()
                if (clean.isEmpty()) continue
                lastLine = clean
                if (clean.startsWith("BLE:ERR:")) {
                    throw IllegalStateException(clean.removePrefix("BLE:ERR:"))
                }
                if (predicate(clean)) {
                    return@withTimeoutOrNull clean
                }
            }
            throw IllegalStateException("Watch disconnected before $label")
        }
        return result ?: throw IllegalStateException(
            "Timed out waiting for $label (rx=${client.rxBytesTotal}, last: ${lastLine ?: "none"})",
        )
    }

    private fun escapeJs(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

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
