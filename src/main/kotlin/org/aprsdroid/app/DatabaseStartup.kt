package org.aprsdroid.app

import android.app.AlertDialog
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.local.MigrationSpaceException

internal fun Throwable.storageMessage(): Int =
    if (generateSequence(this) { it.cause }.any { it is MigrationSpaceException || it is android.database.sqlite.SQLiteFullException }) {
        R.string.storage_upgrade_space
    } else R.string.storage_upgrade_failed

internal fun ComponentActivity.watchStorage(store: DatabaseStore, retry: Boolean = false) {
    lifecycleScope.launch {
        val result = store.open(retry)
        if (isFinishing || isDestroyed) return@launch
        val failure = result.exceptionOrNull()
        if (failure == null) {
            if (retry) recreate()
            return@launch
        }
        AlertDialog.Builder(this@watchStorage)
            .setMessage(failure.storageMessage())
            .setCancelable(false)
            .setPositiveButton(R.string.storage_retry) { _, _ -> watchStorage(store, true) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .show()
    }
}
