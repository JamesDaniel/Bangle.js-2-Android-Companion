package com.banglejs2.biometrics.ble

import android.content.Context
import com.banglejs2.biometrics.data.BinaryFileDecoder
import com.banglejs2.biometrics.storage.LocalCsvStore
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

data class DownloadFilesResult(
    val totalFiles: Int,
    val downloadedCount: Int,
    val totalBytes: Long,
    val failedFiles: List<String>,
) {
    fun formatStatus(): String {
        val bytesText = when {
            totalBytes < 1024 -> "$totalBytes B"
            totalBytes < 1024 * 1024 -> String.format("%.1f KB", totalBytes / 1024.0)
            else -> String.format("%.2f MB", totalBytes / (1024.0 * 1024.0))
        }
        return if (failedFiles.isEmpty()) {
            "Downloaded $downloadedCount file(s) ($bytesText)"
        } else {
            "Downloaded $downloadedCount/$totalFiles file(s) ($bytesText) · ${failedFiles.size} failed"
        }
    }
}

class BleCommandRunner(private val context: Context) {

    private class TransferMismatchException(message: String) : Exception(message)

    companion object {
        private const val DELETE_BATCH_SIZE = 10
        private const val MAX_TRANSFER_RETRIES = 3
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
        var expectedCount: Int? = null
        val completed = withTimeoutOrNull(30_000L) {
            for (raw in client.incomingLines) {
                val line = raw.trimStart('>', ' ').trim()
                if (line.isEmpty()) continue
                if (line.startsWith("BLE:ERR:")) {
                    throw IllegalStateException(line)
                }
                if (line.startsWith("BLE:FILES:BEGIN:")) {
                    expectedCount = line.removePrefix("BLE:FILES:BEGIN:").toIntOrNull()
                        ?: throw IllegalStateException("Invalid BLE:FILES:BEGIN count: $line")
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
        val result = files.distinct().sorted()
        val expected = expectedCount
            ?: throw IllegalStateException("Missing BLE:FILES:BEGIN header")
        if (result.size != expected) {
            throw IllegalStateException(
                "File list count mismatch: expected $expected, received ${result.size}",
            )
        }
        result
    }

    suspend fun downloadFiles(
        watchAddress: String,
        filenames: List<String>,
        store: LocalCsvStore,
        onStatus: (String) -> Unit = {},
    ): DownloadFilesResult = withConnection(watchAddress) { client ->
        if (filenames.isEmpty()) throw IllegalArgumentException("No syncable files to download")
        var totalBytes = 0L
        var downloadedCount = 0
        val failedFiles = mutableListOf<String>()

        for ((idx, filename) in filenames.withIndex()) {
            val tmpFile = store.getTempFile(filename)
            var succeeded = false
            var lastTransferError: String? = null

            for (attempt in 0..MAX_TRANSFER_RETRIES) {
                if (tmpFile.exists()) tmpFile.delete()
                if (attempt == 0) {
                    onStatus("Downloading (${idx + 1}/${filenames.size}) $filename...")
                } else {
                    onStatus("Retry $attempt/$MAX_TRANSFER_RETRIES (${idx + 1}/${filenames.size}) $filename...")
                }

                try {
                    val fileBytes = downloadFileVerified(client, filename, tmpFile)
                    if (fileBytes == 0L) {
                        tmpFile.delete()
                    } else {
                        store.commitTempFile(filename)
                        totalBytes += fileBytes
                    }
                    downloadedCount++
                    succeeded = true
                    break
                } catch (e: TransferMismatchException) {
                    if (tmpFile.exists()) tmpFile.delete()
                    lastTransferError = e.message ?: "Transfer verification failed"
                }
            }

            if (!succeeded) {
                failedFiles.add("$filename ($lastTransferError)")
            }
        }

        DownloadFilesResult(
            totalFiles = filenames.size,
            downloadedCount = downloadedCount,
            totalBytes = totalBytes,
            failedFiles = failedFiles,
        )
    }

    private suspend fun downloadFileVerified(
        client: NusBleClient,
        filename: String,
        tmpFile: File,
    ): Long {
        val beginMarker = "BLE:STREAM:BEGIN".toByteArray(StandardCharsets.US_ASCII)
        val endMarker = "BLE:STREAM:END".toByteArray(StandardCharsets.US_ASCII)
        val errMarker = "BLE:ERR:".toByteArray(StandardCharsets.US_ASCII)

        client.setBinaryMode(true)
        try {
            client.sendCommand("BLE.sendFiles(${jsStringArray(listOf(filename))})")
            val rawOut = ByteArrayOutputStream()
            var endIdx = -1
            var trailerNewlineIdx = -1

            while (trailerNewlineIdx < 0) {
                val chunkResult = withTimeoutOrNull(15_000L) {
                    client.incomingBytes.receiveCatching()
                } ?: throw IllegalStateException("Timed out mid-transfer for $filename")

                val chunk = chunkResult.getOrNull()
                    ?: throw IllegalStateException("Watch disconnected mid-transfer")
                rawOut.write(chunk)

                val buf = rawOut.toByteArray()
                val errIdx = indexOfBytes(buf, errMarker)
                if (errIdx >= 0) {
                    val msg = String(buf, errIdx, buf.size - errIdx, StandardCharsets.US_ASCII)
                        .lineSequence().firstOrNull() ?: "BLE:ERR"
                    throw IllegalStateException(msg)
                }

                if (endIdx < 0) {
                    endIdx = indexOfBytes(buf, endMarker)
                }
                if (endIdx >= 0) {
                    val trailerStart = endIdx + endMarker.size
                    for (i in trailerStart until buf.size) {
                        if (buf[i] == '\n'.code.toByte()) {
                            trailerNewlineIdx = i
                            break
                        }
                    }
                }
            }

            val allBytes = rawOut.toByteArray()
            val beginIdx = indexOfBytes(allBytes, beginMarker)
            if (beginIdx < 0) {
                throw TransferMismatchException("Missing BLE:STREAM:BEGIN")
            }
            var payloadStart = beginIdx + beginMarker.size
            if (payloadStart < allBytes.size && allBytes[payloadStart] == '\r'.code.toByte()) {
                payloadStart++
            }
            if (payloadStart < allBytes.size && allBytes[payloadStart] == '\n'.code.toByte()) {
                payloadStart++
            }

            val payload = if (endIdx > payloadStart) {
                allBytes.copyOfRange(payloadStart, endIdx)
            } else {
                ByteArray(0)
            }

            if (payload.isEmpty()) return 0L
            if (filename.endsWith(".bin") && !BinaryFileDecoder.verifyFramedFile(payload)) {
                throw TransferMismatchException("CRC32 mismatch")
            }
            tmpFile.writeBytes(payload)
            return payload.size.toLong()
        } finally {
            client.setBinaryMode(false)
        }
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        val limit = haystack.size - needle.size
        outer@ for (i in 0..limit) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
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

    suspend fun getSystemInfo(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.getSystemInfo()")
        val response = waitForSingleLine(client, timeoutMs = 15_000L) { line ->
            line.startsWith("BLE:SYSINFO:")
        }
        formatSystemInfo(response.removePrefix("BLE:SYSINFO:"))
    }

    private fun formatSystemInfo(jsonStr: String): String {
        return try {
            val json = JSONObject(jsonStr)
            val battery = json.optInt("battery", -1)
            val charging = json.optBoolean("charging", false)
            val sensors = json.optJSONObject("sensors")
            val sensorEntries = listOf(
                "HRM" to (sensors?.optBoolean("hrm", false) ?: false),
                "GPS" to (sensors?.optBoolean("gps", false) ?: false),
                "Compass" to (sensors?.optBoolean("compass", false) ?: false),
                "Barometer" to (sensors?.optBoolean("barometer", false) ?: false),
                "LCD" to (sensors?.optBoolean("lcd", false) ?: false),
                "Backlight" to (sensors?.optBoolean("backlight", false) ?: false),
            )
            val onList = sensorEntries.filter { it.second }.map { it.first }
            val offList = sensorEntries.filter { !it.second }.map { it.first }
            val batteryText = if (battery >= 0) "$battery%" else "unknown"
            val chargeText = if (charging) "Charging" else "Not charging"
            val bio = json.optJSONObject("bio")
            buildString {
                append("Battery: $batteryText ($chargeText)\n")
                append("Sensors ON: ${if (onList.isEmpty()) "None" else onList.joinToString(", ")}\n")
                append("Sensors OFF: ${if (offList.isEmpty()) "None" else offList.joinToString(", ")}")
                if (bio != null) {
                    val hrmActive = bio.optBoolean("hrm", false)
                    val accelActive = bio.optBoolean("accel", false)
                    val worn = bio.optBoolean("worn", false)
                    val accelRecording = bio.optBoolean("accelRecording", false)
                    val hrmState = if (hrmActive) "Running" else "Stopped"
                    val accelState = when {
                        accelRecording -> "Recording"
                        accelActive && !worn -> "Paused (not worn)"
                        else -> "Stopped"
                    }
                    append("\nBio: HRM $hrmState · Accel $accelState")
                }
            }
        } catch (_: Exception) {
            "BLE:SYSINFO:$jsonStr"
        }
    }

    suspend fun flushAll(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.flushAll()")
        val response = waitForSingleLine(client, timeoutMs = 30_000L) { line ->
            line.startsWith("BLE:FLUSHED:")
        }
        val count = response.removePrefix("BLE:FLUSHED:").toIntOrNull() ?: 0
        "Flushed $count file(s)"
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

    suspend fun lightOn(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.lightOn()")
        waitForSingleLine(client, timeoutMs = 15_000L) { line ->
            line == "BLE:LIGHT:ON"
        }
    }

    suspend fun lightOff(watchAddress: String): String = withConnection(watchAddress) { client ->
        client.sendCommand("BLE.lightOff()")
        waitForSingleLine(client, timeoutMs = 15_000L) { line ->
            line == "BLE:LIGHT:OFF"
        }
    }

    suspend fun setTime(watchAddress: String): String = withConnection(watchAddress) { client ->
        val epochSeconds = System.currentTimeMillis() / 1000.0
        client.sendCommand("BLE.setTime($epochSeconds)")
        waitForSingleLine(client, timeoutMs = 15_000L) { line ->
            line == "BLE:TIME:SET"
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
}
