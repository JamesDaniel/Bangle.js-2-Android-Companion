package com.banglejs2.biometrics.storage

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class LocalCsvStore(context: Context) {

    private val rootDir: File = File(context.filesDir, "0db").apply { mkdirs() }
    private val metaFile: File = File(rootDir, "0db.meta.json")
    private val verifiedFile: File = File(rootDir, "verified_complete.json")

    fun saveMetaJson(rawMetaJson: String) {
        metaFile.writeText(rawMetaJson)
    }

    fun loadMeta(): DbMeta? {
        if (!metaFile.exists()) return null
        return runCatching { parseMeta(JSONObject(metaFile.readText())) }.getOrNull()
    }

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

                val tParts = parts[0].split(':')
                if (tParts.size != 3) return "Corrupted timestamp: ${parts[0]}"
                val hh = tParts[0].toIntOrNull() ?: return "Corrupted hour: ${parts[0]}"
                val mm = tParts[1].toIntOrNull() ?: return "Corrupted minute: ${parts[0]}"
                val ss = tParts[2].toIntOrNull() ?: return "Corrupted second: ${parts[0]}"
                if (hh !in 0..23 || mm !in 0..59 || ss !in 0..59) {
                    return "Out-of-range timestamp: ${parts[0]}"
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
     * Resolves the 0db file prefix (e.g. "0db.a1.f1.") for a given (appId, namespace)
     * using the synced 0db.meta.json mapping.
     */
    fun resolvePrefix(appId: String, namespace: String): String? {
        val meta = loadMeta() ?: return null
        val app = meta.apps[appId] ?: return null
        val nsShort = app.namespaces[namespace] ?: return null
        return "0db.${app.id}.$nsShort."
    }

    fun getCsvFile(appId: String, namespace: String, dateYyyyMmDd: String): File? {
        val prefix = resolvePrefix(appId, namespace) ?: return null
        val file = File(rootDir, "$prefix$dateYyyyMmDd.csv")
        return if (file.exists()) file else null
    }

    /**
     * Builds a human-readable export filename using the unmapped appId and namespace
     * from 0db.meta.json (e.g. "bio_hrm_20261212.csv" instead of "0db.a1.f1.20261212.csv").
     */
    fun getExportFilename(appId: String, namespace: String, dateYyyyMmDd: String): String {
        val meta = loadMeta()
        val resolvedApp = if (meta?.apps?.containsKey(appId) == true) appId else "0db"
        val resolvedNs = if (meta?.apps?.get(appId)?.namespaces?.containsKey(namespace) == true) {
            namespace
        } else {
            namespace
        }
        return "${resolvedApp}_${resolvedNs}_$dateYyyyMmDd.csv"
    }

    /**
     * Lists all distinct YYYYMMDD dates available on disk for the given appId (e.g. "bio"),
     * sorted newest first.
     */
    fun getAvailableDates(appId: String = "bio"): List<String> {
        val meta = loadMeta() ?: return emptyList()
        val app = meta.apps[appId] ?: return emptyList()
        val appPrefix = "0db.${app.id}."
        val dateRegex = Regex("""^0db\.[^.]+\.[^.]+\.(\d{8})\.csv$""")

        return (rootDir.listFiles() ?: emptyArray())
            .asSequence()
            .filter { it.isFile && it.name.startsWith(appPrefix) }
            .mapNotNull { file -> dateRegex.matchEntire(file.name)?.groupValues?.get(1) }
            .distinct()
            .sortedDescending()
            .toList()
    }

    fun getTotalStoredBytes(): Long {
        return (rootDir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".csv") }
            .sumOf { it.length() }
    }

    companion object {
        fun parseMeta(obj: JSONObject): DbMeta {
            val nextAppNum = obj.optInt("nextAppNum", 1)
            val appsObj = obj.optJSONObject("apps") ?: JSONObject()
            val apps = mutableMapOf<String, AppMeta>()
            val appKeys = appsObj.keys()
            while (appKeys.hasNext()) {
                val appId = appKeys.next()
                val appJson = appsObj.optJSONObject(appId) ?: continue
                val shortId = appJson.optString("id", "")
                val nsObj = appJson.optJSONObject("namespaces") ?: JSONObject()
                val namespaces = mutableMapOf<String, String>()
                val nsKeys = nsObj.keys()
                while (nsKeys.hasNext()) {
                    val nsName = nsKeys.next()
                    namespaces[nsName] = nsObj.optString(nsName, "")
                }
                if (shortId.isNotEmpty()) {
                    apps[appId] = AppMeta(id = shortId, namespaces = namespaces)
                }
            }
            val completedObj = obj.optJSONObject("completed")
            val completed = mutableMapOf<String, Boolean>()
            if (completedObj != null) {
                val cKeys = completedObj.keys()
                while (cKeys.hasNext()) {
                    val fn = cKeys.next()
                    val value = completedObj.opt(fn)
                    completed[fn] = when (value) {
                        is Boolean -> value
                        is JSONObject -> value.optBoolean("complete", false)
                        else -> false
                    }
                }
            }
            return DbMeta(nextAppNum = nextAppNum, apps = apps, completed = completed)
        }
    }
}
