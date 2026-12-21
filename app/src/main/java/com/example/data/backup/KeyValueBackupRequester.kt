package com.example.data.backup

import android.app.backup.BackupManager
import android.content.Context

/**
 * Abstraction over `android.app.backup.BackupManager.dataChanged()` so backup request
 * coalescing, retry tracking, and safety guards can be unit tested deterministically without
 * mocking Android framework statics.
 */
fun interface KeyValueBackupRequester {
    fun requestDataChanged(): Result<Unit>
}

class AndroidKeyValueBackupRequester(context: Context) : KeyValueBackupRequester {
    private val appContext = context.applicationContext

    override fun requestDataChanged(): Result<Unit> = runCatching {
        BackupManager(appContext).dataChanged()
    }
}
