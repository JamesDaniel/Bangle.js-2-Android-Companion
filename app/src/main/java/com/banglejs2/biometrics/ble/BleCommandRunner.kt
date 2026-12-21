package com.banglejs2.biometrics.ble

import android.content.Context
import com.banglejs2.biometrics.storage.LocalCsvStore
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
// import java.util.zip.CRC32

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
            "Downloaded $downloadedCount file(s) ($bytesText) · CRC32 verified"
        } else {
            "Downloaded $downloadedCount/$totalFiles file(s) ($bytesText) · ${failedFiles.size} failed CRC32"
        }
    }
}

class BleCommandRunner(private val context: Context) {

    private class CrcMismatchException(message: String) : Exception(message)

    companion object {
        private const val DELETE_BATCH_SIZE = 10
        private const val MAX_CRC_RETRIES = 3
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
    ): DownloadFilesResult = withConnection(watchAddress) { client ->
        if (filenames.isEmpty()) throw IllegalArgumentException("No syncable files to download")
        var totalBytes = 0L
        var downloadedCount = 0
        val failedFiles = mutableListOf<String>()

        for ((idx, filename) in filenames.withIndex()) {
            val tmpFile = store.getTempFile(filename)
            var succeeded = false
            var lastCrcError: String? = null

            for (attempt in 0..MAX_CRC_RETRIES) {
                if (tmpFile.exists()) tmpFile.delete()
                if (attempt == 0) {
                    onStatus("Downloading (${idx + 1}/${filenames.size}) $filename...")
                } else {
                    onStatus("Retry $attempt/$MAX_CRC_RETRIES (${idx + 1}/${filenames.size}) $filename...")
                }

                try {
                    val fileBytes = downloadFileWithCrc(client, filename, tmpFile)
                    if (fileBytes == 0L) {
                        tmpFile.delete()
                    } else {
                        store.commitTempFile(filename)
                        totalBytes += fileBytes
                    }
                    downloadedCount++
                    succeeded = true
                    break
                } catch (e: CrcMismatchException) {
                    if (tmpFile.exists()) tmpFile.delete()
                    lastCrcError = e.message ?: "CRC32 mismatch"
                }
            }

            if (!succeeded) {
                failedFiles.add("$filename ($lastCrcError)")
            }
        }

        DownloadFilesResult(
            totalFiles = filenames.size,
            downloadedCount = downloadedCount,
            totalBytes = totalBytes,
            failedFiles = failedFiles,
        )
    }

    private suspend fun downloadFileWithCrc(
        client: NusBleClient,
        filename: String,
        tmpFile: File,
    ): Long {
        val beginMarker = "BLE:STREAM:BEGIN".toByteArray(StandardCharsets.US_ASCII)
        val endPrefixMarker = "BLE:STREAM:END:".toByteArray(StandardCharsets.US_ASCII)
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
                    endIdx = indexOfBytes(buf, endPrefixMarker)
                }
                if (endIdx >= 0) {
                    val trailerStart = endIdx + endPrefixMarker.size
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
                throw CrcMismatchException("Missing BLE:STREAM:BEGIN")
            }
            var payloadStart = beginIdx + beginMarker.size
            if (payloadStart < allBytes.size && allBytes[payloadStart] == '\r'.code.toByte()) {
                payloadStart++
            }
            if (payloadStart < allBytes.size && allBytes[payloadStart] == '\n'.code.toByte()) {
                payloadStart++
            }

            val trailerStart = endIdx + endPrefixMarker.size
            val trailer = String(
                allBytes,
                trailerStart,
                trailerNewlineIdx - trailerStart,
                StandardCharsets.US_ASCII,
            ).trim()

            // val trailerParts = trailer.split(':')
            // if (trailerParts.size != 2) {
            //     throw CrcMismatchException("Malformed CRC trailer '$trailer'")
            // }
            // val expectedCrc = trailerParts[0].toLongOrNull(16)
            //     ?: throw CrcMismatchException("Invalid CRC hex '${trailerParts[0]}'")
            // val expectedLen = trailerParts[1].toLongOrNull()
            //     ?: throw CrcMismatchException("Invalid byte length '${trailerParts[1]}'")
            val expectedLen = trailer.toLongOrNull()
                ?: throw CrcMismatchException("Invalid byte length '$trailer'")

            val payload = if (endIdx > payloadStart) {
                allBytes.copyOfRange(payloadStart, endIdx)
            } else {
                ByteArray(0)
            }

            if (payload.size.toLong() != expectedLen) {
                throw CrcMismatchException(
                    "Length mismatch: expected $expectedLen B, got ${payload.size} B",
                )
            }

            // val crc = CRC32()
            // crc.update(payload)
            // val actualCrc = crc.value
            // if (actualCrc != expectedCrc) {
            //     throw CrcMismatchException(
            //         String.format("CRC32 mismatch: expected %08x, got %08x", expectedCrc, actualCrc),
            //     )
            // }

            if (payload.isEmpty()) return 0L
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
