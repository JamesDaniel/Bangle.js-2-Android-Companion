package com.banglejs2.biometrics.storage

import android.content.Context
import com.banglejs2.biometrics.data.BinaryFileDecoder
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class LocalCsvStore(context: Context) {

    private val rootDir: File = File(context.filesDir, "0db").apply { mkdirs() }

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

    /**
     * Lists all synced 0db `.bin` files on disk for `appId` along with their namespace,
     * sorted oldest-first.
     */
    fun getAllBinFiles(appId: String = "bio"): List<Pair<File, String>> {
        return (rootDir.listFiles() ?: emptyArray())
            .asSequence()
            .mapNotNull { file ->
                if (!file.isFile) return@mapNotNull null
                val match = BIN_FILE_REGEX.matchEntire(file.name) ?: return@mapNotNull null
                if (match.groupValues[2] != appId) return@mapNotNull null
                file to match.groupValues[3]
            }
            .sortedBy { it.first.name }
            .toList()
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
        for ((file, namespace) in getAllBinFiles(appId)) {
            BinaryFileDecoder.forEachRow(file.readBytes(), namespace) { tsMs, _ ->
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
