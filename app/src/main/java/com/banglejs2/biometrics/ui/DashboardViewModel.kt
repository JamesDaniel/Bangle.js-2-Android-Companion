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
import com.banglejs2.biometrics.ble.ScannedWatch
import com.banglejs2.biometrics.ble.SyncManager
import com.banglejs2.biometrics.data.BiometricsParser
import com.banglejs2.biometrics.data.DayBiometricsSummary
import com.banglejs2.biometrics.storage.LocalCsvStore
import com.banglejs2.biometrics.storage.SyncProgress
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
    val syncProgress: SyncProgress = SyncProgress(),
    val availableDates: List<String> = emptyList(),
    val selectedDate: String? = null,
    val daySummary: DayBiometricsSummary? = null,
    val totalStoredBytes: Long = 0L,
)

class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("bangle_prefs", Context.MODE_PRIVATE)
    private val store = LocalCsvStore(application)
    private val scanner = BangleScanner(application)
    private val syncManager = SyncManager(application, store)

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

    fun syncNow() {
        val address = _uiState.value.watchAddress ?: return
        if (_uiState.value.syncProgress.isSyncing) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                syncManager.sync(address) { progress ->
                    _uiState.update { it.copy(syncProgress = progress) }
                }
                refreshLocalData()
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        syncProgress = SyncProgress(
                            isSyncing = false,
                            statusText = "Sync failed",
                            errorMessage = e.message ?: "Unknown BLE error",
                        ),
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
            val srcFiles = store.getCsvFiles("bio", namespace)
            if (srcFiles.isEmpty()) return@launch

            val exportDir = File(app.cacheDir, "exports").apply { mkdirs() }
            val exportFile = File(exportDir, store.getExportFilename("bio", namespace, dateYyyyMmDd))
            var exportedRows = 0
            exportFile.bufferedWriter().use { writer ->
                for (src in srcFiles) {
                    src.bufferedReader().useLines { lines ->
                        lines.forEach { raw ->
                            val commaIdx = raw.indexOf(',')
                            if (commaIdx <= 0) return@forEach
                            val tsMs = raw.substring(0, commaIdx).trim().toLongOrNull() ?: return@forEach
                            if (tsMs >= 0L && LocalCsvStore.utcDateOf(tsMs) == dateYyyyMmDd) {
                                writer.write(raw)
                                writer.newLine()
                                exportedRows++
                            }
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
