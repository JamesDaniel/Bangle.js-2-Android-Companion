package com.banglejs2.biometrics.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import java.io.File
import androidx.lifecycle.viewModelScope
import com.banglejs2.biometrics.ble.BangleScanner
import com.banglejs2.biometrics.ble.BleCommandRunner
import com.banglejs2.biometrics.ble.ScannedWatch
import com.banglejs2.biometrics.data.BinaryFileVerifier
import com.banglejs2.biometrics.data.BiometricsParser
import com.banglejs2.biometrics.data.CsvToBinConverter
import com.banglejs2.biometrics.data.DayBiometricsSummary
import com.banglejs2.biometrics.storage.LocalCsvStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DashboardUiState(
    val watchName: String? = null,
    val watchAddress: String? = null,
    val isScanning: Boolean = false,
    val scannedWatches: List<ScannedWatch> = emptyList(),
    val scanError: String? = null,
    val availableDates: List<String> = emptyList(),
    val selectedDate: String? = null,
    val daySummary: DayBiometricsSummary? = null,
    val totalStoredBytes: Long = 0L,
    val isBleCommandRunning: Boolean = false,
    val bleCommandStatus: String? = null,
    val bleCommandError: String? = null,
    val syncableFiles: List<String> = emptyList(),
    val isConvertingCsvs: Boolean = false,
    val conversionProgress: Float = 0f,
    val conversionStatus: String? = null,
    val conversionError: String? = null,
)

class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("bangle_prefs", Context.MODE_PRIVATE)
    private val store = LocalCsvStore(application)
    private val scanner = BangleScanner(application)
    private val bleCommands = BleCommandRunner(application)

    private val _uiState = MutableStateFlow(
        DashboardUiState(
            watchName = prefs.getString("watch_name", null),
            watchAddress = prefs.getString("watch_address", null),
        ),
    )
    val uiState: StateFlow<DashboardUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null

    init {
        refreshLocalData()
    }

    fun startScan() {
        scanJob?.cancel()
        _uiState.update { it.copy(isScanning = true, scannedWatches = emptyList(), scanError = null) }
        scanJob = viewModelScope.launch {
            scanner.scanWatches()
                .catch { err ->
                    _uiState.update { it.copy(isScanning = false, scanError = err.message) }
                }
                .collect { devices ->
                    _uiState.update { it.copy(scannedWatches = devices) }
                }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        _uiState.update { it.copy(isScanning = false) }
    }

    fun selectWatch(watch: ScannedWatch) {
        prefs.edit()
            .putString("watch_name", watch.name)
            .putString("watch_address", watch.address)
            .apply()
        _uiState.update { it.copy(watchName = watch.name, watchAddress = watch.address) }
        stopScan()
    }

    private fun runBleCommand(
        label: String,
        block: suspend (String) -> String,
    ) {
        val address = _uiState.value.watchAddress ?: return
        if (_uiState.value.isBleCommandRunning || _uiState.value.isConvertingCsvs) return

        _uiState.update {
            it.copy(
                isBleCommandRunning = true,
                bleCommandStatus = "Running $label...",
                bleCommandError = null,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = block(address)
                _uiState.update {
                    it.copy(
                        isBleCommandRunning = false,
                        bleCommandStatus = result,
                        bleCommandError = null,
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isBleCommandRunning = false,
                        bleCommandStatus = "$label failed",
                        bleCommandError = e.message ?: "Unknown BLE error",
                    )
                }
            }
        }
    }

    fun bleLoadListOfAllFiles() = runBleCommand("BLE.loadListOfAllFiles()") { address ->
        bleCommands.loadListOfAllFiles(address)
    }

    fun bleListSyncableFiles() = runBleCommand("BLE.listSyncableFiles()") { address ->
        val files = bleCommands.listSyncableFiles(address)
        _uiState.update { it.copy(syncableFiles = files) }
        if (files.isEmpty()) "0 syncable files" else "${files.size} syncable file(s)"
    }

    fun bleDownloadFiles() {
        val filenames = _uiState.value.syncableFiles
        if (filenames.isEmpty()) return
        runBleCommand("Download Files") { address ->
            val result = bleCommands.downloadFiles(
                watchAddress = address,
                filenames = filenames,
                store = store,
                onStatus = { status ->
                    _uiState.update { it.copy(bleCommandStatus = status) }
                },
            )
            refreshLocalData()
            result
        }
    }

    fun bleDeleteFiles() {
        val filenames = _uiState.value.syncableFiles
        if (filenames.isEmpty()) return
        runBleCommand("Delete Files") { address ->
            bleCommands.deleteFiles(
                watchAddress = address,
                filenames = filenames,
                onBatchDeleted = { batch ->
                    _uiState.update { state ->
                        state.copy(syncableFiles = state.syncableFiles.filterNot { it in batch })
                    }
                },
                onStatus = { status ->
                    _uiState.update { it.copy(bleCommandStatus = status) }
                },
            )
        }
    }

    fun bleGetStorageMeta() = runBleCommand("BLE.getStorageMeta()") { address ->
        bleCommands.getStorageMeta(address)
    }

    fun bleCompactStorage() = runBleCommand("BLE.compactStorage()") { address ->
        bleCommands.compactStorage(address)
    }

    fun bleStartBio() = runBleCommand("BLE.startBio()") { address ->
        bleCommands.startBio(address)
    }

    fun bleStopBio() = runBleCommand("BLE.stopBio()") { address ->
        bleCommands.stopBio(address)
    }

    fun verifyFiles() {
        if (_uiState.value.isBleCommandRunning || _uiState.value.isConvertingCsvs) return
        viewModelScope.launch {
            val matched = withContext(Dispatchers.IO) {
                BinaryFileVerifier.verifyAll(store)
            }
            _uiState.update {
                it.copy(
                    bleCommandStatus = "Verify Files: $matched",
                    bleCommandError = null,
                )
            }
        }
    }

    fun convertCsvsToBinAndVerify() {
        if (_uiState.value.isBleCommandRunning || _uiState.value.isConvertingCsvs) return

        _uiState.update {
            it.copy(
                isConvertingCsvs = true,
                conversionProgress = 0f,
                conversionStatus = "Scanning local CSV files...",
                conversionError = null,
            )
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = CsvToBinConverter.convertAndVerifyAll(
                    store = store,
                    onProgress = { progress ->
                        _uiState.update {
                            it.copy(
                                conversionProgress = progress.fraction,
                                conversionStatus = progress.formatStatus(),
                            )
                        }
                    },
                )
                val errorText = if (result.failedFiles.isEmpty()) {
                    null
                } else {
                    val preview = result.failedFiles.take(5).joinToString("\n")
                    val extra = if (result.failedFiles.size > 5) {
                        "\n...and ${result.failedFiles.size - 5} more"
                    } else {
                        ""
                    }
                    "Failed (${result.failedCount}):\n$preview$extra"
                }
                _uiState.update {
                    it.copy(
                        isConvertingCsvs = false,
                        conversionProgress = 1f,
                        conversionStatus = result.formatSummary(),
                        conversionError = errorText,
                    )
                }
                refreshLocalData()
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isConvertingCsvs = false,
                        conversionStatus = "CSV to BIN conversion failed",
                        conversionError = e.message ?: "Unknown conversion error",
                    )
                }
            }
        }
    }

    fun selectDate(dateYyyyMmDd: String) {
        viewModelScope.launch {
            val summary = withContext(Dispatchers.IO) {
                BiometricsParser.loadDay(store, dateYyyyMmDd)
            }
            _uiState.update { it.copy(selectedDate = dateYyyyMmDd, daySummary = summary) }
        }
    }

    fun shareCsv(namespace: String, dateYyyyMmDd: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val cols = BinaryFileVerifier.schemaForNamespace(namespace) ?: return@launch
            val srcFiles = store.getBinFiles("bio", namespace)
            if (srcFiles.isEmpty()) return@launch

            val exportDir = File(app.cacheDir, "exports").apply { mkdirs() }
            val exportFile = File(exportDir, store.getExportFilename("bio", namespace, dateYyyyMmDd))
            var exportedRows = 0
            exportFile.bufferedWriter().use { writer ->
                for (src in srcFiles) {
                    val lines = BinaryFileVerifier.decodeBinToCsvLines(src.readBytes(), cols)
                        ?: continue
                    for (raw in lines) {
                        val commaIdx = raw.indexOf(',')
                        if (commaIdx <= 0) continue
                        val tsMs = raw.substring(0, commaIdx).trim().toLongOrNull() ?: continue
                        if (tsMs >= 0L && LocalCsvStore.utcDateOf(tsMs) == dateYyyyMmDd) {
                            writer.write(raw)
                            writer.newLine()
                            exportedRows++
                        }
                    }
                }
            }
            if (exportedRows == 0) {
                exportFile.delete()
                return@launch
            }

            val uri: Uri = FileProvider.getUriForFile(
                app,
                "${app.packageName}.fileprovider",
                exportFile,
            )
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, exportFile.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, "Share ${exportFile.name}").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            withContext(Dispatchers.Main) {
                app.startActivity(chooser)
            }
        }
    }

    fun refreshLocalData() {
        viewModelScope.launch {
            val (dates, totalBytes) = withContext(Dispatchers.IO) {
                store.getAvailableDates("bio") to store.getTotalStoredBytes()
            }
            val targetDate = _uiState.value.selectedDate?.takeIf { it in dates } ?: dates.firstOrNull()
            val summary = if (targetDate != null) {
                withContext(Dispatchers.IO) { BiometricsParser.loadDay(store, targetDate) }
            } else {
                null
            }
            _uiState.update {
                it.copy(
                    availableDates = dates,
                    selectedDate = targetDate,
                    daySummary = summary,
                    totalStoredBytes = totalBytes,
                )
            }
        }
    }
}
