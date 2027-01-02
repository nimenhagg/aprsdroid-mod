package org.aprsdroid.app

import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.data.repository.LogRepository
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Environment
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import org.aprsdroid.app.location.LocationSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object UIHelper {
    const val TAG = "APRSdroid.UIHelper"

    @JvmStatic
    fun getExportDirectory(ctx: Context): File {
        val base = ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
            ?: ctx.filesDir
        return File(base, "APRSdroid")
    }

    @JvmStatic
    fun shareFile(ctx: Context, file: File, filename: String) {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, filename)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, file.toString()))
    }

    @JvmStatic
    fun openCallsignDetails(context: Context, callsign: String) {
        val uri = callsign.toUri()
        val intent = Intent(context, StationActivity::class.java).apply {
            data = uri
        }
        context.startActivity(intent)
    }

    @JvmStatic
    fun openMessageChat(context: Context, callsign: String) {
        val uri = callsign.toUri()
        val intent = Intent(context, MessageActivity::class.java).apply {
            data = uri
        }
        context.startActivity(intent)
    }

    @JvmStatic
    fun getRequiredPermissions(prefs: PrefsWrapper): Array<String> {
        val perms = mutableSetOf<String>()
        perms.addAll(AprsBackend.defaultBackendPermissions(prefs))
        perms.addAll(LocationSource.getPermissions(prefs))
        return perms.toTypedArray()
    }
}

object UrlOpener {
    @JvmStatic
    fun open(ctx: Context, url: String) {
        val uri = url.toUri()
        val isWebUrl = uri.scheme.equals("http", ignoreCase = true) ||
            uri.scheme.equals("https", ignoreCase = true)

        try {
            if (isWebUrl) {
                val customTab = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setShareState(CustomTabsIntent.SHARE_STATE_ON)
                    .build()
                if (ctx !is Activity) {
                    customTab.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                customTab.launchUrl(ctx, uri)
            } else {
                ctx.startActivity(viewIntent(ctx, uri.toString()))
            }
        } catch (primary: Exception) {
            try {
                ctx.startActivity(viewIntent(ctx, uri.toString()))
            } catch (fallback: Exception) {
                Toast.makeText(
                    ctx,
                    fallback.localizedMessage ?: primary.localizedMessage ?: url,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun viewIntent(ctx: Context, url: String): Intent =
        Intent(Intent.ACTION_VIEW, url.toUri()).apply {
            if (ctx !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}

class StorageCleaner(
    private val activity: ComponentActivity,
    private val storage: DatabaseStore,
    private val onPost: () -> Unit,
) {
    fun execute() {
        activity.lifecycleScope.launch {
            LogRepository(storage).trim(Long.MAX_VALUE)
            onPost()
        }
    }
}

class LogExporter(
    private val activity: ComponentActivity,
    private val storage: DatabaseStore,
    private val call: String?,
    private val onDone: () -> Unit,
) {
    fun execute() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val filename = "aprsdroid-$stamp.log"
        val directory = UIHelper.getExportDirectory(activity)
        activity.lifecycleScope.launch {
            val file = File(directory, filename)
            val error = try {
                withContext(Dispatchers.IO) {
                    directory.mkdirs()
                    val temp = File.createTempFile("export-", ".tmp", directory)
                    try {
                        val written = temp.bufferedWriter().use { LogRepository(storage).export(call, it) }
                        if (written) {
                            check(temp.renameTo(file))
                            null
                        } else activity.getString(R.string.export_empty)
                    } finally {
                        temp.delete()
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            onDone()
            if (error != null) {
                Toast.makeText(activity, error, Toast.LENGTH_SHORT).show()
            } else {
                UIHelper.shareFile(activity, file, filename)
            }
        }
    }
}
