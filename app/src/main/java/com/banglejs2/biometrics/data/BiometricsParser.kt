package com.banglejs2.biometrics.data

import com.banglejs2.biometrics.storage.LocalCsvStore
import java.io.File
import kotlin.math.roundToInt

data class MinuteBucket(
    val minuteOfDay: Int, // 0..1439
    val avgBpm: Float? = null,
    val avgMovement: Float? = null,
    val isRemCandidate: Boolean = false,
)

data class DayBiometricsSummary(
    val dateYyyyMmDd: String,
    val buckets: List<MinuteBucket>,
    val latestBpm: Int?,
    val minBpm: Int?,
    val avgBpm: Int?,
    val maxBpm: Int?,
    val hrmSamples: Int,
    val accelSamples: Int,
    val stillMinutes: Int,
    val remCandidateMinutes: Int,
)

object BiometricsParser {

    private const val STILL_DIFF_THRESHOLD = 0.25f

    fun loadDay(store: LocalCsvStore, dateYyyyMmDd: String): DayBiometricsSummary {
        val hrmFiles = store.getCsvFiles("bio", "hrm")
        val accelFiles = store.getCsvFiles("bio", "accel")

        val bpmSums = FloatArray(1440)
        val bpmCounts = IntArray(1440)
        var latestBpm: Int? = null
        var minBpm = Int.MAX_VALUE
        var maxBpm = Int.MIN_VALUE
        var totalBpmSum = 0L
        var hrmSamples = 0

        for (hrmFile in hrmFiles) {
            parseHrmFile(hrmFile, dateYyyyMmDd) { minute, bpm ->
                bpmSums[minute] += bpm
                bpmCounts[minute]++
                latestBpm = bpm.roundToInt()
                val intBpm = bpm.roundToInt()
                if (intBpm < minBpm) minBpm = intBpm
                if (intBpm > maxBpm) maxBpm = intBpm
                totalBpmSum += intBpm
                hrmSamples++
            }
        }

        val moveSums = FloatArray(1440)
        val moveCounts = IntArray(1440)
        var accelSamples = 0

        for (accelFile in accelFiles) {
            parseAccelFile(accelFile, dateYyyyMmDd) { minute, totalDiff ->
                moveSums[minute] += totalDiff
                moveCounts[minute]++
                accelSamples++
            }
        }

        val avgBpmInt = if (hrmSamples > 0) (totalBpmSum.toFloat() / hrmSamples).roundToInt() else null

        // Estimate resting HR baseline from the 25th percentile of minute averages
        val sortedHrMinutes = (0 until 1440)
            .filter { bpmCounts[it] > 0 }
            .map { bpmSums[it] / bpmCounts[it] }
            .sorted()
        val restingBaseline = if (sortedHrMinutes.isNotEmpty()) {
            sortedHrMinutes[(sortedHrMinutes.size * 0.25f).toInt().coerceAtMost(sortedHrMinutes.lastIndex)]
        } else {
            65f
        }

        var stillMinutes = 0
        var remMinutes = 0
        val buckets = ArrayList<MinuteBucket>(1440)

        for (m in 0 until 1440) {
            val hr = if (bpmCounts[m] > 0) bpmSums[m] / bpmCounts[m] else null
            val move = if (moveCounts[m] > 0) moveSums[m] / moveCounts[m] else null
            val isStill = move != null && move < STILL_DIFF_THRESHOLD
            if (isStill) stillMinutes++

            val isRem = isStill && hr != null && hr > restingBaseline + 5f
            if (isRem) remMinutes++

            if (hr != null || move != null) {
                buckets.add(
                    MinuteBucket(
                        minuteOfDay = m,
                        avgBpm = hr,
                        avgMovement = move,
                        isRemCandidate = isRem,
                    ),
                )
            }
        }

        return DayBiometricsSummary(
            dateYyyyMmDd = dateYyyyMmDd,
            buckets = buckets,
            latestBpm = latestBpm,
            minBpm = if (hrmSamples > 0) minBpm else null,
            avgBpm = avgBpmInt,
            maxBpm = if (hrmSamples > 0) maxBpm else null,
            hrmSamples = hrmSamples,
            accelSamples = accelSamples,
            stillMinutes = stillMinutes,
            remCandidateMinutes = remMinutes,
        )
    }

    private fun parseHrmFile(
        file: File,
        dateYyyyMmDd: String,
        onRow: (minute: Int, bpm: Float) -> Unit,
    ) {
        file.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (line.startsWith("#")) return@forEach
                val parts = line.split(',')
                if (parts.size < 2) return@forEach
                val minute = parseMinuteOfDayForDate(parts[0], dateYyyyMmDd) ?: return@forEach
                val bpm = parts[1].toFloatOrNull() ?: return@forEach
                if (bpm > 0f) onRow(minute, bpm)
            }
        }
    }

    private fun parseAccelFile(
        file: File,
        dateYyyyMmDd: String,
        onRow: (minute: Int, totalDiff: Float) -> Unit,
    ) {
        file.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (line.startsWith("#")) return@forEach
                val parts = line.split(',')
                if (parts.size < 7) return@forEach
                val minute = parseMinuteOfDayForDate(parts[0], dateYyyyMmDd) ?: return@forEach
                val dx = parts[4].toFloatOrNull() ?: return@forEach
                val dy = parts[5].toFloatOrNull() ?: return@forEach
                val dz = parts[6].toFloatOrNull() ?: return@forEach
                onRow(minute, dx + dy + dz)
            }
        }
    }

    private fun parseMinuteOfDayForDate(epochMsStr: String, dateYyyyMmDd: String): Int? {
        val tsMs = epochMsStr.trim().toLongOrNull() ?: return null
        if (tsMs < 0L) return null
        if (LocalCsvStore.utcDateOf(tsMs) != dateYyyyMmDd) return null
        return ((tsMs / 60_000L) % 1440L).toInt()
    }
}
