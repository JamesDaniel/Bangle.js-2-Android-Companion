package com.banglejs2.biometrics.data

import com.banglejs2.biometrics.storage.LocalCsvStore
import java.io.File

enum class ConversionPhase {
    CONVERTING,
    VERIFYING,
}

data class CsvConversionProgress(
    val phase: ConversionPhase,
    val batchIndex: Int,
    val totalBatches: Int,
    val itemInBatch: Int,
    val batchSize: Int,
    val completedSteps: Int,
    val totalSteps: Int,
    val convertedCount: Int,
    val verifiedCount: Int,
    val failedCount: Int,
    val currentFile: String,
) {
    val fraction: Float
        get() = if (totalSteps <= 0) 0f else (completedSteps.toFloat() / totalSteps.toFloat()).coerceIn(0f, 1f)

    fun formatStatus(): String {
        val phaseLabel = when (phase) {
            ConversionPhase.CONVERTING -> "Converting"
            ConversionPhase.VERIFYING -> "Verifying"
        }
        return "Batch $batchIndex/$totalBatches · $phaseLabel $itemInBatch/$batchSize ($currentFile)\n" +
            "Converted: $convertedCount · Verified: $verifiedCount · Failed: $failedCount"
    }
}

data class CsvConversionResult(
    val totalFiles: Int,
    val totalBatches: Int,
    val convertedCount: Int,
    val verifiedCount: Int,
    val failedFiles: List<String>,
) {
    val failedCount: Int get() = failedFiles.size

    fun formatSummary(): String {
        if (totalFiles == 0) return "No CSV files found to convert."
        return "Done ($totalBatches batch${if (totalBatches == 1) "" else "es"}): " +
            "$convertedCount/$totalFiles converted, $verifiedCount/$totalFiles verified, $failedCount failed"
    }
}

/**
 * Converts stored 0db `.csv` files into `.bin` files in batches, then verifies each newly created
 * `.bin` file against its original `.csv` file (including exact timestamp match).
 */
object CsvToBinConverter {

    const val DEFAULT_BATCH_SIZE = 10

    private data class ConvertedItem(
        val csv: BinaryFileVerifier.ParsedFile,
        val binFile: File,
        val cols: List<BinaryFileVerifier.ColType>,
    )

    fun convertAndVerifyAll(
        store: LocalCsvStore,
        batchSize: Int = DEFAULT_BATCH_SIZE,
        onProgress: (CsvConversionProgress) -> Unit = {},
    ): CsvConversionResult {
        require(batchSize > 0) { "batchSize must be positive" }

        val csvFiles = store.listAllFiles()
            .mapNotNull { BinaryFileVerifier.parseFilename(it) }
            .filter { it.format == "csv" }

        if (csvFiles.isEmpty()) {
            return CsvConversionResult(
                totalFiles = 0,
                totalBatches = 0,
                convertedCount = 0,
                verifiedCount = 0,
                failedFiles = emptyList(),
            )
        }

        val batches = csvFiles.chunked(batchSize)
        val totalBatches = batches.size
        val totalSteps = csvFiles.size * 2

        var completedSteps = 0
        var convertedCount = 0
        var verifiedCount = 0
        val failedFiles = mutableListOf<String>()

        for ((batchIdx, batch) in batches.withIndex()) {
            val batchNumber = batchIdx + 1
            val convertedInBatch = mutableListOf<ConvertedItem>()

            // Phase 1: Convert each CSV in the current batch to a .bin file.
            for ((itemIdx, csv) in batch.withIndex()) {
                val itemNumber = itemIdx + 1
                onProgress(
                    CsvConversionProgress(
                        phase = ConversionPhase.CONVERTING,
                        batchIndex = batchNumber,
                        totalBatches = totalBatches,
                        itemInBatch = itemNumber,
                        batchSize = batch.size,
                        completedSteps = completedSteps,
                        totalSteps = totalSteps,
                        convertedCount = convertedCount,
                        verifiedCount = verifiedCount,
                        failedCount = failedFiles.size,
                        currentFile = csv.file.name,
                    ),
                )

                val cols = BinaryFileVerifier.schemaForNamespace(csv.namespace)
                if (cols == null) {
                    failedFiles.add("${csv.file.name} (unsupported namespace '${csv.namespace}')")
                    completedSteps += 2 // Skip verify step for this file
                    continue
                }

                val csvLines = csv.file.readLines().filter { it.isNotBlank() }
                val binBytes = BinaryFileVerifier.encodeCsvLinesToBin(csvLines, cols)
                if (binBytes == null) {
                    failedFiles.add("${csv.file.name} (failed to encode CSV)")
                    completedSteps += 2 // Skip verify step for this file
                    continue
                }

                val binFilename = csv.file.name.removeSuffix(".csv") + ".bin"
                val tmpFile = store.getTempFile(binFilename)
                if (tmpFile.exists()) tmpFile.delete()
                tmpFile.writeBytes(binBytes)
                store.commitTempFile(binFilename)

                val binFile = store.getFile(binFilename)
                convertedCount++
                completedSteps++
                convertedInBatch.add(ConvertedItem(csv = csv, binFile = binFile, cols = cols))
            }

            // Phase 2: Verify each newly created .bin file in the batch against its old .csv file.
            for ((itemIdx, item) in convertedInBatch.withIndex()) {
                val itemNumber = itemIdx + 1
                onProgress(
                    CsvConversionProgress(
                        phase = ConversionPhase.VERIFYING,
                        batchIndex = batchNumber,
                        totalBatches = totalBatches,
                        itemInBatch = itemNumber,
                        batchSize = convertedInBatch.size,
                        completedSteps = completedSteps,
                        totalSteps = totalSteps,
                        convertedCount = convertedCount,
                        verifiedCount = verifiedCount,
                        failedCount = failedFiles.size,
                        currentFile = item.binFile.name,
                    ),
                )

                val matched = BinaryFileVerifier.verifyPair(
                    binFile = item.binFile,
                    csvFile = item.csv.file,
                    cols = item.cols,
                    maxTimestampDiffMs = 0L,
                )
                if (matched) {
                    verifiedCount++
                } else {
                    failedFiles.add("${item.csv.file.name} (verification mismatch with ${item.binFile.name})")
                }
                completedSteps++
            }
        }

        return CsvConversionResult(
            totalFiles = csvFiles.size,
            totalBatches = totalBatches,
            convertedCount = convertedCount,
            verifiedCount = verifiedCount,
            failedFiles = failedFiles,
        )
    }
}
