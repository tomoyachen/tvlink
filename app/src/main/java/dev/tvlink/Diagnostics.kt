package dev.tvlink

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Builds the "导出诊断日志" file: phone info, TVLink's own log, and the TV's recent system log. */
object Diagnostics {
    private const val TV_LOG_LINES = 3000
    private const val TV_LOG_TIMEOUT_S = 15L

    suspend fun shareIntent(context: Context): Intent = withContext(Dispatchers.IO) {
        val now = Date()
        val dir = File(context.cacheDir, "diag").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "tvlink-diagnostics-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now) + ".txt")
        file.writeText(build(context, now))
        val uri = FileProvider.getUriForFile(context, "dev.tvlink.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, file.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Intent.createChooser(send, "导出诊断日志")
    }

    private fun build(context: Context, now: Date): String = buildString {
        val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        appendLine("TVLink diagnostics  ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now)}")
        appendLine("app $version, phone ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})")
        appendLine("state ${TvLink.state.value.describe()}")
        appendLine("saved TVs: " + TvLink.devices.value.joinToString { "${it.title} ${it.address}" })
        appendLine()
        appendLine("===== phone: TVLink log =====")
        append(Diag.read())
        appendLine()
        appendLine("===== TV: logcat (last $TV_LOG_LINES lines) =====")
        appendLine(tvLog())
    }

    /** The TV's recent system log, read over the live adb connection (if there is one). */
    private fun tvLog(): String {
        val session = TvLink.session ?: return "(not connected to a TV)"
        val task = FutureTask { session.exec("logcat -d -v threadtime -t $TV_LOG_LINES") }
        thread(name = "tv-logcat", isDaemon = true) { task.run() }
        return try {
            task.get(TV_LOG_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (e: Exception) {
            "(could not read the TV log: $e)"
        }
    }

    private fun LinkState.describe(): String = when (this) {
        LinkState.Idle -> "Idle"
        is LinkState.Connecting -> "Connecting ${device.address} reconnecting=$reconnecting approval=$waitingForApproval"
        is LinkState.Connected -> "Connected ${session.device.address} ${session.info.model} sdk ${session.info.sdk} keys ${session.keyMode.value}"
        is LinkState.Failed -> "Failed ${device.address} \"$message\" dropped=$dropped"
    }
}
