package com.banglejs2.biometrics.storage

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class LocalCsvStore(context: Context) {

    private val rootDir: File = File(context.filesDir, "0db").apply { mkdirs() }
    private val verifiedFile: File = File(rootDir, "verified_complete.json")

    fun isFileVerifiedComplete(filename: String): Boolean {
        val file = File(rootDir, filename)
        if (!file.exists()) return false
        val map = loadVerifiedMap()
        return map[filename] == true
    }

    fun markFileVerifiedComplete(filename: String) {
        val map = loadVerifiedMap().toMutableMap()
        map[filename] = true
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        verifiedFile.writeText(obj.toString())
    }

    private fun loadVerifiedMap(): Map<String, Boolean> {
        if (!verifiedFile.exists()) return emptyMap()
        return runCatching {
            val obj = JSONObject(verifiedFile.readText())
            val map = mutableMapOf<String, Boolean>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optBoolean(k, false)
            }
            map
        }.getOrDefault(emptyMap())
    }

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

    fun verifyDownloadedFile(
        file: File,
        expectedSize: Long,
        isComplete: Boolean,
    ): String? {
        if (!file.exists()) return "Missing temp file"
        if (isComplete) {
            if (file.length() != expectedSize) {
                return "Size mismatch: got ${file.length()} B, expected $expectedSize B"
            }
        } else if (file.length() < expectedSize) {
            return "Truncated download: got ${file.length()} B, expected at least $expectedSize B"
        }

        file.bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue

                val parts = line.split(',')
                if (parts.size < 2) return "Malformed CSV row: $line"

                val tsMs = parts[0].toLongOrNull()
                if (tsMs == null || tsMs < 0L) {
                    return "Corrupted timestamp: ${parts[0]}"
                }

                for (i in 1 until parts.size) {
                    if (parts[i].toDoubleOrNull() == null) {
                        return "Corrupted number in row: $line"
                    }
                }
            }
        }

        return null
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

    /**
     * Lists all synced 0db CSV files on disk for `(appId, namespace)`, sorted oldest-first.
     */
    fun getCsvFiles(appId: String, namespace: String): List<File> {
        return (rootDir.listFiles() ?: emptyArray())
            .asSequence()
            .filter { file ->
                if (!file.isFile) return@filter false
                val match = FILE_REGEX.matchEntire(file.name) ?: return@filter false
                match.groupValues[2] == appId && match.groupValues[3] == namespace
            }
            .sortedBy { it.name }
            .toList()
    }

    fun getExportFilename(appId: String, namespace: String, dateYyyyMmDd: String): String {
        return "${appId}_${namespace}_$dateYyyyMmDd.csv"
    }

    /**
     * Lists all distinct UTC YYYYMMDD dates available on disk for the given appId (e.g. "bio"),
     * sorted newest first.
     */
    fun getAvailableDates(appId: String = "bio"): List<String> {
        val dates = HashSet<String>()
        val files = (rootDir.listFiles() ?: emptyArray()).filter { file ->
            if (!file.isFile) return@filter false
            val match = FILE_REGEX.matchEntire(file.name) ?: return@filter false
            match.groupValues[2] == appId
        }

        for (file in files) {
            file.bufferedReader().useLines { lines ->
                lines.forEach { raw ->
                    val commaIdx = raw.indexOf(',')
                    if (commaIdx > 0) {
                        val tsMs = raw.substring(0, commaIdx).trim().toLongOrNull()
                        if (tsMs != null && tsMs >= 0L) {
                            dates.add(utcDateOf(tsMs))
                        }
                    }
                }
            }
        }

        return dates.sortedDescending()
    }

    fun getTotalStoredBytes(): Long {
        return (rootDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".csv") }
            .sumOf { it.length() }
    }

    companion object {
        private val FILE_REGEX = Regex("""^0db\.([0-9a-z]{8})\.([^.]+)\.([^.]+)\.csv$""")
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
