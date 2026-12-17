package com.banglejs2.biometrics.ble

import android.content.Context
import com.banglejs2.biometrics.storage.LocalCsvStore
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedWriter
import java.io.FileWriter

class BleCommandRunner(private val context: Context) {

    companion object {
        private const val DELETE_BATCH_SIZE = 10
    }

    private suspend fun <T> withConnection(
        watchAddress: String,
        block: suspend (NusBleClient) -> T,
    ): T {
        val client = NusBleClient(context)
        try {
            client.connect(watchAddress)
            return block(client)
        } finally {
            client.close()
        }
    }

    private fun jsStringArray(filenames: List<String>): String {
        val escaped = filenames.joinToString(",") { name ->
            val safe = name.replace("\\", "\\\\").replace("\"", "\\\"")
            "\"$safe\""
        }
        return "[$escaped]"
    }

    suspend fun loadListOfAllFiles(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.loadListOfAllFiles()")
        waitForSingleLine(client, timeoutMs = 30_000L) { line ->
            line == "BLE:LOADED"
        }
    }

    suspend fun listSyncableFiles(watchAddress: String): List<String> = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.listSyncableFiles()")
        val files = mutableListOf<String>()
        var started = false
        val completed = withTimeoutOrNull(30_000L) {
            for (raw in client.incomingLines) {
                val line = raw.trimStart('>', ' ').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("BLE:ERR:")) {
                    throw IllegalStateException(line)
                }
                if (line.startsWith("BLE:FILES:BEGIN:")) {
                    started = true
                    continue
                }
                if (line == "BLE:FILES:END") {
                    return@withTimeoutOrNull true
                }
                if (started && !isConsoleNoise(line)) {
                    files.add(line)
                }
            }
            false
        } ?: throw IllegalStateException("Timed out waiting for BLE:FILES:END")
        if (!completed) throw IllegalStateException("Watch disconnected before BLE:FILES:END")
        files.distinct().sorted()
    }

    suspend fun downloadFiles(
        watchAddress: String,
        filenames: List<String>,
        store: LocalCsvStore,
        onStatus: (String) -> Unit = {},
    ): String = withConnection(watchAddress) { client ->
        if (filenames.isEmpty()) throw IllegalArgumentException("No syncable files to download")
        var totalBytes = 0L
        for ((idx, filename) in filenames.withIndex()) {
            onStatus("Downloading (${idx + 1}/${filenames.size}) $filename...")
            val tmpFile = store.getTempFile(filename)
            if (tmpFile.exists()) tmpFile.delete()

            client.sendCommand("BLE.sendFiles(${jsStringArray(listOf(filename))})")
            waitForSingleLine(client, timeoutMs = 20_000L) { line ->
                line == "BLE:STREAM:BEGIN"
            }

            var fileBytes = 0L
            BufferedWriter(FileWriter(tmpFile, false)).use { writer ->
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
                        throw IllegalStateException(line)
                    }
                    if (isConsoleNoise(line)) continue

                    writer.write(line)
                    writer.write("\n")
                    fileBytes += line.length + 1
                }
            }

            if (fileBytes == 0L) {
                tmpFile.delete()
            } else {
                store.commitTempFile(filename)
                totalBytes += fileBytes
            }
        }
        "Downloaded ${filenames.size} file(s) (${formatBytes(totalBytes)})"
    }

    suspend fun deleteFiles(
        watchAddress: String,
        filenames: List<String>,
        onBatchDeleted: (List<String>) -> Unit = {},
        onStatus: (String) -> Unit = {},
    ): String = withConnection(watchAddress) { client ->
        if (filenames.isEmpty()) throw IllegalArgumentException("No syncable files to delete")
        var totalDeleted = 0
        val batches = filenames.chunked(DELETE_BATCH_SIZE)
        for ((idx, batch) in batches.withIndex()) {
            onStatus("Deleting batch ${idx + 1}/${batches.size}...")
            client.sendCommand("BLE.delete(${jsStringArray(batch)})")
            val response = waitForSingleLine(client, timeoutMs = 30_000L) { line ->
                line.startsWith("BLE:DEL:")
            }
            totalDeleted += response.removePrefix("BLE:DEL:").toIntOrNull() ?: 0
            onBatchDeleted(batch)
        }
        "Deleted $totalDeleted file(s)"
    }

    suspend fun getStorageMeta(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.getStorageMeta()")
        waitForSingleLine(client, timeoutMs = 15_000L) { line ->
            line.startsWith("BLE:META:")
        }
    }

    suspend fun compactStorage(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.compactStorage()")
        waitForSingleLine(client, timeoutMs = 60_000L) { line ->
            line == "BLE:COMPACTED"
        }
    }

    suspend fun startBio(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.startBio()")
        waitForSingleLine(client, timeoutMs = 15_000L) { line ->
            line == "BLE:BIO:STARTED"
        }
    }

    suspend fun stopBio(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.stopBio()")
        waitForSingleLine(client, timeoutMs = 15_000L) { line ->
            line == "BLE:BIO:STOPPED"
        }
    }

    private suspend fun waitForSingleLine(
        client: NusBleClient,
        timeoutMs: Long,
        predicate: (String) -> Boolean,
    ): String {
        var lastLine: String? = null
        val result = withTimeoutOrNull(timeoutMs) {
            for (raw in client.incomingLines) {
                val line = raw.trimStart('>', ' ').trim()
                if (line.isEmpty()) continue
                lastLine = line
                if (line.startsWith("BLE:ERR:")) {
                    throw IllegalStateException(line)
                }
                if (predicate(line)) {
                    return@withTimeoutOrNull line
                }
            }
            throw IllegalStateException("Watch disconnected before responding")
        }
        return result ?: throw IllegalStateException(
            "Timed out waiting for BLE response (last: ${lastLine ?: "none"})",
        )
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
