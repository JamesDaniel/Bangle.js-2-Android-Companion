package com.banglejs2.biometrics.data

import com.banglejs2.biometrics.storage.LocalCsvStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Decodes 0db `.bin` files to CSV and verifies them value-for-value against their paired `.csv`
 * files (ignoring the UTC ms timestamp column, which can differ slightly between CSV and BIN).
 */
object BinaryFileVerifier {

    enum class ColType {
        INT,
        DECIMAL3,
    }

    data class ParsedFile(
        val file: File,
        val seqMs: Long,
        val appId: String,
        val namespace: String,
        val format: String,
    )

    private const val ESCAPE_BYTE = 0xFE
    private const val FORBIDDEN_BYTE = 0xFF
    private const val ESCAPED_ESCAPE = 0x00
    private const val ESCAPED_FORBIDDEN = 0x01
    private const val TIMESTAMP_BYTES = 8
    private const val INT16_BYTES = 2
    private const val INT16_MIN = -32768
    private const val INT16_MAX = 32767
    private const val DECIMAL3_TOLERANCE = 0.00051

    private val FILE_REGEX = Regex("""^0db\.([0-9a-z]{8})\.([^.]+)\.([^.]+)\.(csv|bin)$""")

    private val NAMESPACE_SCHEMAS: Map<String, List<ColType>> = mapOf(
        "hrm" to listOf(ColType.INT, ColType.INT),
        "accel" to List(6) { ColType.DECIMAL3 },
    )

    fun schemaForNamespace(namespace: String): List<ColType>? = NAMESPACE_SCHEMAS[namespace]

    fun parseFilename(file: File): ParsedFile? {
        val match = FILE_REGEX.matchEntire(file.name) ?: return null
        val seqMs = match.groupValues[1].toLongOrNull(36) ?: return null
        return ParsedFile(
            file = file,
            seqMs = seqMs,
            appId = match.groupValues[2],
            namespace = match.groupValues[3],
            format = match.groupValues[4],
        )
    }

    /**
     * Escapes a raw byte stream for `StorageFile`-safe `.bin` storage
     * (`0xFE` -> `0xFE 0x00`, `0xFF` -> `0xFE 0x01`).
     */
    fun escape(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size)
        for (rawByte in input) {
            val b = rawByte.toInt() and 0xFF
            when (b) {
                ESCAPE_BYTE -> {
                    out.write(ESCAPE_BYTE)
                    out.write(ESCAPED_ESCAPE)
                }
                FORBIDDEN_BYTE -> {
                    out.write(ESCAPE_BYTE)
                    out.write(ESCAPED_FORBIDDEN)
                }
                else -> out.write(b)
            }
        }
        return out.toByteArray()
    }

    /**
     * Encodes CSV lines (`timestampMs,v0,v1,...`) into a `StorageFile`-safe `.bin` byte array.
     * Returns `null` if there are no valid rows or any row cannot be parsed for `cols`.
     */
    fun encodeCsvLinesToBin(csvLines: List<String>, cols: List<ColType>): ByteArray? {
        if (csvLines.isEmpty()) return null
        val rowBytes = TIMESTAMP_BYTES + cols.size * INT16_BYTES
        val raw = ByteArray(csvLines.size * rowBytes)
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val expectedParts = cols.size + 1

        for (line in csvLines) {
            val parts = line.split(',')
            if (parts.size != expectedParts) return null
            val tsMs = parts[0].trim().toLongOrNull() ?: return null
            buf.putLong(tsMs)

            for (colIdx in cols.indices) {
                val value = parts[colIdx + 1].trim().toDoubleOrNull() ?: return null
                val encoded = when (cols[colIdx]) {
                    ColType.INT -> value.roundToInt().coerceIn(INT16_MIN, INT16_MAX)
                    ColType.DECIMAL3 -> (value * 1000.0).roundToInt().coerceIn(INT16_MIN, INT16_MAX)
                }
                buf.putShort(encoded.toShort())
            }
        }

        return escape(raw)
    }

    /**
     * Verifies all downloaded `.bin` files against their closest-in-time matching `.csv` files.
     * Returns `true` if at least one `.bin` file exists and every `.bin` file matches its paired
     * `.csv` file value-for-value; `false` otherwise.
     */
    fun verifyAll(store: LocalCsvStore): Boolean {
        val parsed = store.listAllFiles().mapNotNull { parseFilename(it) }
        val binFiles = parsed.filter { it.format == "bin" }
        val csvFiles = parsed.filter { it.format == "csv" }.toMutableList()

        if (binFiles.isEmpty()) return false

        for (bin in binFiles) {
            val cols = NAMESPACE_SCHEMAS[bin.namespace] ?: return false
            val csv = csvFiles
                .filter { it.appId == bin.appId && it.namespace == bin.namespace }
                .minByOrNull { abs(it.seqMs - bin.seqMs) }
                ?: return false

            csvFiles.remove(csv)

            if (!verifyPair(bin.file, csv.file, cols)) {
                return false
            }
        }
        return true
    }

    /**
     * Unescapes a `StorageFile`-safe `.bin` byte stream (`0xFE 0x00` -> `0xFE`, `0xFE 0x01` -> `0xFF`).
     */
    fun unescape(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(input.size)
        var i = 0
        while (i < input.size) {
            val b = input[i++].toInt() and 0xFF
            if (b == ESCAPE_BYTE) {
                if (i >= input.size) break
                val next = input[i++].toInt() and 0xFF
                out.write(if (next == ESCAPED_FORBIDDEN) 0xFF else ESCAPE_BYTE)
            } else {
                out.write(b)
            }
        }
        return out.toByteArray()
    }

    /**
     * Decodes a `.bin` file into CSV lines (`timestampMs,v0,v1,...`).
     * Returns `null` if the byte length is not a whole multiple of the row size.
     */
    fun decodeBinToCsvLines(binBytes: ByteArray, cols: List<ColType>): List<String>? {
        val raw = unescape(binBytes)
        val rowBytes = TIMESTAMP_BYTES + cols.size * INT16_BYTES
        if (raw.isEmpty() || raw.size % rowBytes != 0) return null

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val rowCount = raw.size / rowBytes
        val lines = ArrayList<String>(rowCount)

        repeat(rowCount) {
            val tsMs = buf.long
            val sb = StringBuilder().append(tsMs)
            for (col in cols) {
                val rawShort = buf.short.toInt()
                sb.append(',')
                when (col) {
                    ColType.INT -> sb.append(rawShort)
                    ColType.DECIMAL3 -> sb.append(rawShort / 1000.0)
                }
            }
            lines.add(sb.toString())
        }
        return lines
    }

    fun verifyPair(
        binFile: File,
        csvFile: File,
        cols: List<ColType>,
        maxTimestampDiffMs: Long? = null,
    ): Boolean {
        val binCsvLines = decodeBinToCsvLines(binFile.readBytes(), cols) ?: return false
        val csvLines = csvFile.readLines().filter { it.isNotBlank() }

        if (binCsvLines.size != csvLines.size) return false

        for (rowIdx in binCsvLines.indices) {
            val binParts = binCsvLines[rowIdx].split(',')
            val csvParts = csvLines[rowIdx].split(',')
            val expectedParts = cols.size + 1
            if (binParts.size != expectedParts || csvParts.size != expectedParts) return false

            if (maxTimestampDiffMs != null) {
                val binTs = binParts[0].trim().toLongOrNull() ?: return false
                val csvTs = csvParts[0].trim().toLongOrNull() ?: return false
                if (abs(binTs - csvTs) > maxTimestampDiffMs) return false
            }

            // Compare all value columns.
            for (colIdx in cols.indices) {
                val binVal = binParts[colIdx + 1].trim().toDoubleOrNull() ?: return false
                val csvVal = csvParts[colIdx + 1].trim().toDoubleOrNull() ?: return false

                when (cols[colIdx]) {
                    ColType.INT -> {
                        val expected = csvVal.roundToInt().coerceIn(INT16_MIN, INT16_MAX)
                        if (binVal.roundToInt() != expected) return false
                    }
                    ColType.DECIMAL3 -> {
                        val expected = csvVal.coerceIn(INT16_MIN / 1000.0, INT16_MAX / 1000.0)
                        if (abs(binVal - expected) > DECIMAL3_TOLERANCE) return false
                    }
                }
            }
        }
        return true
    }
}
