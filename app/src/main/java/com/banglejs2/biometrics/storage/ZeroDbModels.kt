package com.banglejs2.biometrics.storage

data class RemoteFileInfo(
    val name: String,
    val size: Long,
    val complete: Boolean = false,
)

data class SyncManifest(
    val files: List<RemoteFileInfo>,
)

data class SyncProgress(
    val isSyncing: Boolean = false,
    val statusText: String = "Idle",
    val bytesTransferred: Long = 0L,
    val totalBytesToSync: Long = 0L,
    val currentFile: String = "",
    val lastSyncedAtMs: Long? = null,
    val errorMessage: String? = null,
)
