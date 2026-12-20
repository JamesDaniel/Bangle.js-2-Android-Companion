package com.banglejs2.biometrics.data

import com.banglejs2.biometrics.storage.LocalCsvStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
    private const val HRM_ROW_BYTES = 8 + 2 * 2
    private const val ACCEL_ROW_BYTES = 8 + 6 * 2

    fun loadDay(store: LocalCsvStore, dateYyyyMmDd: String): DayBiometricsSummary {
        val hrmFiles = store.getBinFiles("bio", "hrm")
        val accelFiles = store.getBinFiles("bio", "accel")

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
        val raw = BinaryFileVerifier.unescape(file.readBytes())
        val rowCount = raw.size / HRM_ROW_BYTES
        if (rowCount == 0) return

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rowCount) {
            val tsMs = buf.long
            val bpm = buf.short.toInt()
            buf.short // confidence
            val minute = parseMinuteOfDayForDate(tsMs, dateYyyyMmDd) ?: return@repeat
            if (bpm > 0) onRow(minute, bpm.toFloat())
        }
    }

    private fun parseAccelFile(
        file: File,
        dateYyyyMmDd: String,
        onRow: (minute: Int, totalDiff: Float) -> Unit,
    ) {
        val raw = BinaryFileVerifier.unescape(file.readBytes())
        val rowCount = raw.size / ACCEL_ROW_BYTES
        if (rowCount == 0) return

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        repeat(rowCount) {
            val tsMs = buf.long
            buf.short // meanX
            buf.short // meanY
            buf.short // meanZ
            val dx = buf.short / 1000f
            val dy = buf.short / 1000f
            val dz = buf.short / 1000f
            val minute = parseMinuteOfDayForDate(tsMs, dateYyyyMmDd) ?: return@repeat
            onRow(minute, dx + dy + dz)
        }
    }

    private fun parseMinuteOfDayForDate(tsMs: Long, dateYyyyMmDd: String): Int? {
        if (tsMs < 0L) return null
        if (LocalCsvStore.utcDateOf(tsMs) != dateYyyyMmDd) return null
        return ((tsMs / 60_000L) % 1440L).toInt()
    }
}
