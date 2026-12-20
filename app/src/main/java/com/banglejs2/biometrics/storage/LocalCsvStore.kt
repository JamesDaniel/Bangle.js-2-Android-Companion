package com.banglejs2.biometrics.storage

import android.content.Context
import com.banglejs2.biometrics.data.BinaryFileVerifier
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class LocalCsvStore(context: Context) {

    private val rootDir: File = File(context.filesDir, "0db").apply { mkdirs() }

    fun getFile(filename: String): File = File(rootDir, filename)

    fun getTempFile(filename: String): File = File(rootDir, "$filename.tmp")

    fun commitTempFile(filename: String) {
        val tmp = getTempFile(filename)
        val dest = File(rootDir, filename)
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    fun getSyncedBytes(filename: String): Long {
        val file = File(rootDir, filename)
        return if (file.exists()) file.length() else 0L
    }

    fun resetFile(filename: String) {
        val file = File(rootDir, filename)
        if (file.exists()) file.delete()
    }

    fun appendBytes(filename: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val file = File(rootDir, filename)
        FileOutputStream(file, true).use { out ->
            out.write(bytes)
        }
    }

    fun listAllFiles(): List<File> {
        return (rootDir.listFiles() ?: emptyArray())
            .filter { it.isFile }
            .sortedBy { it.name }
    }

    /**
     * Lists all synced 0db `.bin` files on disk for `(appId, namespace)`, sorted oldest-first.
     */
    fun getBinFiles(appId: String, namespace: String): List<File> {
        return (rootDir.listFiles() ?: emptyArray())
            .asSequence()
            .filter { file ->
                if (!file.isFile) return@filter false
                val match = BIN_FILE_REGEX.matchEntire(file.name) ?: return@filter false
                match.groupValues[2] == appId && match.groupValues[3] == namespace
            }
            .sortedBy { it.name }
            .toList()
    }

    fun getExportFilename(appId: String, namespace: String, dateYyyyMmDd: String): String {
        return "${appId}_${namespace}_$dateYyyyMmDd.csv"
    }

    /**
     * Lists all distinct UTC YYYYMMDD dates available on disk from `.bin` files for the given
     * appId (e.g. "bio"), sorted newest first.
     */
    fun getAvailableDates(appId: String = "bio"): List<String> {
        val dates = HashSet<String>()
        val files = (rootDir.listFiles() ?: emptyArray()).filter { file ->
            if (!file.isFile) return@filter false
            val match = BIN_FILE_REGEX.matchEntire(file.name) ?: return@filter false
            match.groupValues[2] == appId
        }

        for (file in files) {
            val match = BIN_FILE_REGEX.matchEntire(file.name) ?: continue
            val namespace = match.groupValues[3]
            val cols = BinaryFileVerifier.schemaForNamespace(namespace) ?: continue
            val raw = BinaryFileVerifier.unescape(file.readBytes())
            val rowBytes = TIMESTAMP_BYTES + cols.size * INT16_BYTES
            val rowCount = raw.size / rowBytes
            if (rowCount == 0) continue

            val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            repeat(rowCount) { rowIdx ->
                val tsMs = buf.getLong(rowIdx * rowBytes)
                if (tsMs >= 0L) {
                    dates.add(utcDateOf(tsMs))
                }
            }
        }

        return dates.sortedDescending()
    }

    fun getTotalStoredBytes(): Long {
        return (rootDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".bin") }
            .sumOf { it.length() }
    }

    companion object {
        private val BIN_FILE_REGEX = Regex("""^0db\.([0-9a-z]{8})\.([^.]+)\.([^.]+)\.bin$""")
        private const val TIMESTAMP_BYTES = 8
        private const val INT16_BYTES = 2
        private val UTC_TZ = TimeZone.getTimeZone("UTC")

        fun utcDateOf(timestampMs: Long): String {
            val cal = Calendar.getInstance(UTC_TZ)
            cal.timeInMillis = timestampMs
            return String.format(
                Locale.US,
                "%04d%02d%02d",
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
            )
        }
    }
}
