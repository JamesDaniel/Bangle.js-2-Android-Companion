package com.banglejs2.biometrics.data

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * Decodes framed `0db` `.bin` `StorageFile`s (`0xFE`/`0xFF`-escaped).
 *
 * Each unescaped frame has the layout:
 * - `byteLen` (2B `uint16` LE): byte length of `records`
 * - `baseTimestampMs` (8B `int64` LE): UTC ms timestamp of the first record in this frame
 * - `records` (`byteLen` bytes): consecutive little-endian records (4B `uint32` LE ms delta + `cols`)
 * - `crc32` (4B `uint32` LE): IEEE 802.3 CRC32 over the 10-byte header + `records`
 */
object BinaryFileDecoder {

    enum class ColType(val byteSize: Int) {
        UINT8(1),
        INT16_3(2),
    }

    private const val ESCAPE_BYTE = 0xFE
    private const val ESCAPED_FORBIDDEN = 0x01
    private const val HEADER_BYTES = 10 // 2B byteLen + 8B baseTimestampMs
    private const val TRAILER_BYTES = 4 // 4B crc32
    private const val DELTA_TIMESTAMP_BYTES = 4
    private const val FULL_TIMESTAMP_BYTES = 8

    private val NAMESPACE_SCHEMAS: Map<String, List<ColType>> = mapOf(
        "hrm" to listOf(ColType.UINT8, ColType.UINT8),
        "accel" to List(6) { ColType.INT16_3 },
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

    private fun crc32Matches(bytes: ByteArray, bodyStart: Int, bodyLen: Int, crcOffset: Int): Boolean {
        val crc = CRC32()
        crc.update(bytes, bodyStart, bodyLen)
        val stored = ByteBuffer.wrap(bytes, crcOffset, TRAILER_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .int
            .toLong() and 0xFFFFFFFFL
        return crc.value == stored
    }

    /**
     * Verifies that an escaped framed `.bin` file contains one or more complete frames
     * and that every frame's trailing CRC32 matches its 10-byte header + records.
     */
    fun verifyFramedFile(escapedBytes: ByteArray): Boolean {
        val raw = unescape(escapedBytes)
        if (raw.isEmpty()) return false

        var offset = 0
        var frameCount = 0
        while (offset < raw.size) {
            if (offset + HEADER_BYTES + TRAILER_BYTES > raw.size) return false
            val byteLen = (raw[offset].toInt() and 0xFF) or ((raw[offset + 1].toInt() and 0xFF) shl 8)
            val bodyLen = HEADER_BYTES + byteLen
            val crcOffset = offset + bodyLen
            if (byteLen == 0 || crcOffset + TRAILER_BYTES > raw.size) return false
            if (!crc32Matches(raw, offset, bodyLen, crcOffset)) return false
            offset = crcOffset + TRAILER_BYTES
            frameCount++
        }
        return frameCount > 0
    }

    /**
     * Iterates every row across all verified frames in `fileBytes` for `namespace`.
     * Also supports previously-converted single-header `.bin` files already on disk.
     */
    fun forEachRow(
        fileBytes: ByteArray,
        namespace: String,
        onRow: (timestampMs: Long, values: DoubleArray) -> Unit,
    ): Boolean {
        val cols = schemaForNamespace(namespace) ?: return false
        if (forEachFramedRow(fileBytes, cols, onRow)) return true
        return forEachSingleHeaderRow(fileBytes, onRow)
    }

    /**
     * Decodes a `.bin` file into CSV lines (`timestampMs,v0,v1,...`).
     */
    fun decodeToCsvLines(fileBytes: ByteArray, namespace: String): List<String>? {
        val cols = schemaForNamespace(namespace) ?: return null
        val lines = ArrayList<String>()
        val ok = forEachRow(fileBytes, namespace) { tsMs, values ->
            val sb = StringBuilder().append(tsMs)
            for (i in cols.indices) {
                sb.append(',')
                when (cols[i]) {
                    ColType.UINT8 -> sb.append(values[i].toInt())
                    ColType.INT16_3 -> sb.append(values[i])
                }
            }
            lines.add(sb.toString())
        }
        return if (ok) lines else null
    }

    private fun forEachFramedRow(
        escapedBytes: ByteArray,
        cols: List<ColType>,
        onRow: (timestampMs: Long, values: DoubleArray) -> Unit,
    ): Boolean {
        val raw = unescape(escapedBytes)
        if (raw.isEmpty()) return false

        val rowBytes = DELTA_TIMESTAMP_BYTES + cols.sumOf { it.byteSize }
        val values = DoubleArray(cols.size)
        var offset = 0
        var validFrames = 0

        while (offset < raw.size) {
            if (offset + HEADER_BYTES + TRAILER_BYTES > raw.size) break
            val byteLen = (raw[offset].toInt() and 0xFF) or ((raw[offset + 1].toInt() and 0xFF) shl 8)
            val bodyLen = HEADER_BYTES + byteLen
            val crcOffset = offset + bodyLen
            if (byteLen == 0 || byteLen % rowBytes != 0 || crcOffset + TRAILER_BYTES > raw.size) {
                break
            }
            if (!crc32Matches(raw, offset, bodyLen, crcOffset)) {
                offset = crcOffset + TRAILER_BYTES
                continue
            }

            var tsMs = ByteBuffer.wrap(raw, offset + 2, FULL_TIMESTAMP_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .long
            val rowCount = byteLen / rowBytes
            val buf = ByteBuffer.wrap(raw, offset + HEADER_BYTES, byteLen)
                .order(ByteOrder.LITTLE_ENDIAN)
            repeat(rowCount) {
                val deltaMs = buf.int.toLong() and 0xFFFFFFFFL
                tsMs += deltaMs
                for (i in cols.indices) {
                    values[i] = when (cols[i]) {
                        ColType.UINT8 -> (buf.get().toInt() and 0xFF).toDouble()
                        ColType.INT16_3 -> buf.short.toInt() / 1000.0
                    }
                }
                onRow(tsMs, values)
            }

            offset = crcOffset + TRAILER_BYTES
            validFrames++
        }
        return validFrames > 0
    }

    /**
     * Backward-compatible reader for previously-converted single-header `.bin` files already on disk.
     */
    private fun forEachSingleHeaderRow(
        bytes: ByteArray,
        onRow: (timestampMs: Long, values: DoubleArray) -> Unit,
    ): Boolean {
        if (bytes.size < 2 + TRAILER_BYTES) return false
        val dataEnd = bytes.size - TRAILER_BYTES
        if (!crc32Matches(bytes, 0, dataEnd, dataEnd)) return false

        var offset = 0
        val version = bytes[offset++].toInt() and 0xFF
        if (version != 1) return false
        val colCount = bytes[offset++].toInt() and 0xFF
        val cols = ArrayList<ColType>(colCount)
        var rowBytes = FULL_TIMESTAMP_BYTES

        repeat(colCount) {
            if (offset + 2 > dataEnd) return false
            val type = when (bytes[offset++].toInt() and 0xFF) {
                1 -> ColType.UINT8
                2 -> ColType.INT16_3
                else -> return false
            }
            val nameLen = bytes[offset++].toInt() and 0xFF
            if (offset + nameLen > dataEnd) return false
            offset += nameLen
            cols.add(type)
            rowBytes += type.byteSize
        }

        val dataLen = dataEnd - offset
        if (dataLen < 0 || dataLen % rowBytes != 0) return false
        val rowCount = dataLen / rowBytes
        val buf = ByteBuffer.wrap(bytes, offset, dataLen).order(ByteOrder.LITTLE_ENDIAN)
        val values = DoubleArray(cols.size)

        repeat(rowCount) {
            val tsMs = buf.long
            for (i in cols.indices) {
                values[i] = when (cols[i]) {
                    ColType.UINT8 -> (buf.get().toInt() and 0xFF).toDouble()
                    ColType.INT16_3 -> buf.short.toInt() / 1000.0
                }
            }
            onRow(tsMs, values)
        }
        return true
    }
}
