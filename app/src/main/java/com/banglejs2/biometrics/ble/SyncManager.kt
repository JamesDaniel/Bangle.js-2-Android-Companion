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
            store.saveMetaJson(manifest.rawMetaJson)

            if (manifest.parsed.files.isEmpty()) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "No 0db CSV files found on watch",
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            // Resolve which remote files belong to bio (hrm and accel) via 0db metadata
            val targetPrefixes = listOfNotNull(
                store.resolvePrefix("bio", "hrm"),
                store.resolvePrefix("bio", "accel"),
            )
            if (targetPrefixes.isEmpty()) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "No 'bio' metadata in 0db (${manifest.parsed.files.size} files on watch)",
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            val filesToSync = manifest.parsed.files.filter { remote ->
                targetPrefixes.any { prefix -> remote.name.startsWith(prefix) }
            }
            if (filesToSync.isEmpty()) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "No 'bio' CSV files (${manifest.parsed.files.size} other 0db files)",
                    lastSyncedAtMs = System.currentTimeMillis(),
                )
                onProgress(done)
                return done
            }

            // Download whole files for:
            // - current/incomplete files (always refresh)
            // - completed past-day files not yet verified & stored locally
            val plan = filesToSync.filter { remote ->
                remote.size > 0 && !(remote.complete && store.isFileVerifiedComplete(remote.name))
            }

            val totalBytes = plan.sumOf { it.size }
            if (totalBytes == 0L) {
                val done = SyncProgress(
                    isSyncing = false,
                    statusText = "Already up to date (${filesToSync.size} files)",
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

    private data class ManifestResult(
        val parsed: SyncManifest,
        val rawMetaJson: String,
    )

    private suspend fun awaitManifest(client: NusBleClient): ManifestResult =
        withTimeout(10_000L) {
            for (line in client.incomingLines) {
                if (line.startsWith("0DB:MANIFEST:")) {
                    val jsonStr = line.removePrefix("0DB:MANIFEST:")
                    val obj = JSONObject(jsonStr)
                    val metaObj = obj.getJSONObject("meta")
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
                    return@withTimeout ManifestResult(
                        parsed = SyncManifest(
                            meta = LocalCsvStore.parseMeta(metaObj),
                            files = files,
                        ),
                        rawMetaJson = metaObj.toString(),
                    )
                } else if (line.startsWith("0DB:ERR:")) {
                    throw IllegalStateException(line.removePrefix("0DB:ERR:"))
                }
            }
            throw IllegalStateException("Watch disconnected before sending manifest")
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
