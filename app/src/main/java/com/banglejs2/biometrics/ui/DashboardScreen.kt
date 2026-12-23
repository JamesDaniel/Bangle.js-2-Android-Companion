package com.banglejs2.biometrics.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.banglejs2.biometrics.data.DayBiometricsSummary
import com.banglejs2.biometrics.data.MinuteBucket

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(viewModel: DashboardViewModel) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    var showPicker by remember { mutableStateOf(false) }
    var showPhoneFiles by remember { mutableStateOf(false) }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (grants.values.all { it }) {
            pendingAction?.invoke()
        }
        pendingAction = null
    }

    fun runWithBlePermission(action: () -> Unit) {
        val allGranted = requiredPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(requiredPermissions)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Bangle Biometrics") })
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Device Card
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = state.watchName ?: "No watch selected",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = state.watchAddress ?: "Tap Select Watch to scan",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            runWithBlePermission {
                                showPicker = true
                                viewModel.startScan()
                            }
                        },
                    ) {
                        Icon(Icons.Default.Bluetooth, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text(if (state.watchAddress == null) "Select" else "Change")
                    }
                }
            }

            // 1b. BLE Controls Card
            val bleButtonsEnabled =
                state.watchAddress != null && !state.isBleCommandRunning
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "BLE Commands",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleLoadListOfAllFiles() } },
                        ) {
                            Text("Load Files")
                        }
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleListSyncableFiles() } },
                        ) {
                            Text("List Syncable")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleGetStorageMeta() } },
                        ) {
                            Text("Storage Meta")
                        }
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleCompactStorage() } },
                        ) {
                            Text("Compact")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleStartBio() } },
                        ) {
                            Text("Start Bio")
                        }
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleStopBio() } },
                        ) {
                            Text("Stop Bio")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleLightOn() } },
                        ) {
                            Text("Light On")
                        }
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleLightOff() } },
                        ) {
                            Text("Light Off")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleSetTime() } },
                        ) {
                            Text("Set Time")
                        }
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleFlushAll() } },
                        ) {
                            Text("Flush All")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            enabled = bleButtonsEnabled,
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleGetSystemInfo() } },
                        ) {
                            Text("System Info")
                        }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                showPhoneFiles = true
                                viewModel.loadPhoneStorageSummary()
                            },
                        ) {
                            Text("Phone Files")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            enabled = bleButtonsEnabled && state.syncableFiles.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleDownloadFiles() } },
                        ) {
                            Text("Download Files")
                        }
                        OutlinedButton(
                            enabled = bleButtonsEnabled && state.syncableFiles.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            onClick = { runWithBlePermission { viewModel.bleDeleteFiles() } },
                        ) {
                            Text("Delete Files")
                        }
                    }

                    if (state.isBleCommandRunning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    state.bleCommandStatus?.let { status ->
                        Text(
                            text = status,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    state.bleCommandError?.let { err ->
                        Text(
                            text = err,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    if (state.syncableFiles.isNotEmpty()) {
                        Text(
                            text = "Syncable files (${state.syncableFiles.size}):",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        state.syncableFiles.take(10).forEach { filename ->
                            Text(
                                text = filename,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                            )
                        }
                        if (state.syncableFiles.size > 10) {
                            Text(
                                text = "...and ${state.syncableFiles.size - 10} more",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 2. Date Selector
            val dates = state.availableDates
            val currentDate = state.selectedDate
            val currentIdx = dates.indexOf(currentDate)
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        enabled = currentIdx in 0 until dates.lastIndex,
                        onClick = { viewModel.selectDate(dates[currentIdx + 1]) },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous day")
                    }
                    Text(
                        text = currentDate?.let { formatDateLabel(it) } ?: "No synced dates yet",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(
                        enabled = currentIdx > 0,
                        onClick = { viewModel.selectDate(dates[currentIdx - 1]) },
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next day")
                    }
                }
            }

            // 3. Summary & Charts
            val summary = state.daySummary
            if (summary != null) {
                SummaryRow(summary, state.totalStoredBytes)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        enabled = summary.hrmSamples > 0,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.shareCsv("hrm", summary.dateYyyyMmDd) },
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Share HR")
                    }
                    OutlinedButton(
                        enabled = summary.accelSamples > 0,
                        modifier = Modifier.weight(1f),
                        onClick = { viewModel.shareCsv("accel", summary.dateYyyyMmDd) },
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Share Accel")
                    }
                }
                BiometricsChartCard(
                    title = "Heart Rate (BPM) & REM Candidates",
                    subtitle = "Shaded purple bands = stillness + elevated HR",
                    buckets = summary.buckets,
                    isHeartRate = true,
                )
                BiometricsChartCard(
                    title = "Movement Intensity (diffX + diffY + diffZ)",
                    subtitle = "Lower values = stillness / sleep",
                    buckets = summary.buckets,
                    isHeartRate = false,
                )
            } else {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Download files from your Bangle.js 2 to view heart rate, movement, and REM sleep trends.",
                        modifier = Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }

    if (showPicker) {
        AlertDialog(
            onDismissRequest = {
                viewModel.stopScan()
                showPicker = false
            },
            title = { Text("Select Bangle.js 2") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (state.isScanning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                    }
                    state.scanError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error)
                    }
                    if (state.scannedWatches.isEmpty()) {
                        Text("Scanning for nearby Bangle.js devices...")
                    } else {
                        LazyColumn(modifier = Modifier.height(220.dp)) {
                            items(state.scannedWatches, key = { it.address }) { watch ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            viewModel.selectWatch(watch)
                                            showPicker = false
                                        }
                                        .padding(vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column {
                                        Text(watch.name, fontWeight = FontWeight.Medium)
                                        Text(
                                            watch.address,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Text("${watch.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.stopScan()
                        showPicker = false
                    },
                ) { Text("Close") }
            },
        )
    }

    if (showPhoneFiles) {
        val summary = state.phoneStorageSummary
        AlertDialog(
            onDismissRequest = { showPhoneFiles = false },
            title = { Text("Phone Storage Files") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (state.isLoadingPhoneFiles) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Scanning phone storage...", style = MaterialTheme.typography.bodySmall)
                    } else if (summary == null || summary.files.isEmpty()) {
                        Text("No synced files stored on this phone.")
                    } else {
                        val datesText = when {
                            summary.datesCovered.isEmpty() -> "None"
                            summary.datesCovered.size == 1 -> formatDateLabel(summary.datesCovered.first())
                            else -> "${formatDateLabel(summary.datesCovered.first())} to ${formatDateLabel(summary.datesCovered.last())} (${summary.datesCovered.size} days)"
                        }
                        Text(
                            text = "Files: ${summary.files.size} · Space used: ${formatBytes(summary.totalBytes)}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Dates covered: $datesText",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        LazyColumn(modifier = Modifier.height(260.dp)) {
                            items(summary.files, key = { it.name }) { file ->
                                val fileDates = when {
                                    file.minDate == null -> "No date data"
                                    file.minDate == file.maxDate -> formatDateLabel(file.minDate)
                                    else -> "${formatDateLabel(file.minDate)} → ${formatDateLabel(file.maxDate!!)}"
                                }
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                ) {
                                    Text(
                                        text = file.name,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = "${formatBytes(file.sizeBytes)} · $fileDates",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPhoneFiles = false }) { Text("Close") }
            },
        )
    }
}

@Composable
private fun SummaryRow(summary: DayBiometricsSummary, totalBytes: Long) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MetricCard(
            label = "Latest HR",
            value = summary.latestBpm?.let { "$it bpm" } ?: "--",
            detail = "Avg ${summary.avgBpm ?: "--"} (${summary.minBpm ?: "--"}–${summary.maxBpm ?: "--"})",
            modifier = Modifier.weight(1f),
        )
        MetricCard(
            label = "Still / REM Est.",
            value = "${summary.remCandidateMinutes} min",
            detail = "${summary.stillMinutes} still min · ${(totalBytes / 1024)} KB",
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MetricCard(
    label: String,
    value: String,
    detail: String,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BiometricsChartCard(
    title: String,
    subtitle: String,
    buckets: List<MinuteBucket>,
    isHeartRate: Boolean,
) {
    val lineColor = if (isHeartRate) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
    val remBandColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.22f)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))

            val values = buckets.mapNotNull { if (isHeartRate) it.avgBpm else it.avgMovement }
            if (values.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("No data for this day", style = MaterialTheme.typography.bodySmall)
                }
            } else {
                val minVal = if (isHeartRate) (values.min() - 5f).coerceAtLeast(35f) else 0f
                val maxVal = if (isHeartRate) (values.max() + 5f).coerceAtLeast(minVal + 10f)
                else (values.max() * 1.1f).coerceAtLeast(1f)

                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp),
                ) {
                    val w = size.width
                    val h = size.height
                    val path = Path()
                    var started = false

                    for (bucket in buckets) {
                        val x = (bucket.minuteOfDay / 1439f) * w
                        if (isHeartRate && bucket.isRemCandidate) {
                            drawRect(
                                color = remBandColor,
                                topLeft = Offset(x, 0f),
                                size = Size((w / 1440f).coerceAtLeast(2f), h),
                            )
                        }
                        val v = if (isHeartRate) bucket.avgBpm else bucket.avgMovement
                        if (v != null) {
                            val norm = ((v - minVal) / (maxVal - minVal)).coerceIn(0f, 1f)
                            val y = h - norm * h
                            if (!started) {
                                path.moveTo(x, y)
                                started = true
                            } else {
                                path.lineTo(x, y)
                            }
                        } else {
                            started = false
                        }
                    }

                    drawPath(path = path, color = lineColor, style = Stroke(width = 3f))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("00:00", style = MaterialTheme.typography.labelSmall)
                    Text("06:00", style = MaterialTheme.typography.labelSmall)
                    Text("12:00", style = MaterialTheme.typography.labelSmall)
                    Text("18:00", style = MaterialTheme.typography.labelSmall)
                    Text("24:00", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

private fun formatDateLabel(yyyymmdd: String): String {
    if (yyyymmdd.length != 8) return yyyymmdd
    return "${yyyymmdd.substring(0, 4)}-${yyyymmdd.substring(4, 6)}-${yyyymmdd.substring(6, 8)}"
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
    else -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
}
