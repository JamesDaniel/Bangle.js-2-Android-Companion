package com.banglejs2.biometrics.storage

data class AppMeta(
    val id: String,
    val namespaces: Map<String, String>,
)

data class DbMeta(
    val nextAppNum: Int,
    val apps: Map<String, AppMeta>,
    val completed: Map<String, Boolean> = emptyMap(),
)

data class RemoteFileInfo(
    val name: String,
    val size: Long,
    val complete: Boolean = false,
)

data class SyncManifest(
    val meta: DbMeta,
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
