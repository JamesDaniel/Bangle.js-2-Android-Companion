package com.banglejs2.biometrics.data

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodes `0db` `.bin` files (`StorageFile`-safe escaped little-endian binary records).
 */
object BinaryFileDecoder {

    enum class ColType {
        INT,
        DECIMAL3,
    }

    private const val ESCAPE_BYTE = 0xFE
    private const val ESCAPED_FORBIDDEN = 0x01
    private const val TIMESTAMP_BYTES = 8
    private const val INT16_BYTES = 2

    private val NAMESPACE_SCHEMAS: Map<String, List<ColType>> = mapOf(
        "hrm" to listOf(ColType.INT, ColType.INT),
        "accel" to List(6) { ColType.DECIMAL3 },
    )

    fun schemaForNamespace(namespace: String): List<ColType>? = NAMESPACE_SCHEMAS[namespace]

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
}
