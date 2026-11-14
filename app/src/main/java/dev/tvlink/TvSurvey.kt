package dev.tvlink

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "读取电视信息": a read-only survey of the connected TV (packages, memory, CPU, storage, settings),
 * exported as one text file. Used to decide what can safely be disabled or tuned. Changes nothing.
 * Commands are grouped to start as few Java VMs (pm, settings, ime) as possible on an old TV.
 */
object TvSurvey {
    private const val COMMAND_TIMEOUT_S = 40L

    private val sections = listOf(
        "设备属性" to "getprop",
        "CPU / 内存 / 开机时长" to "cat /proc/cpuinfo; echo; cat /proc/meminfo; echo; uptime",
        "存储" to "df; echo; dumpsys diskstats",
        // -f gives the APK path: /system/... = preinstalled, /data/app/... = installed by the user.
        "全部应用（含安装路径）" to "pm list packages -f",
        "已禁用的应用" to "pm list packages -d",
        // Android 6 toolbox ps lists every process; newer toybox ps needs -A.
        "进程列表" to "ps; echo '--- ps -A'; ps -A 2>/dev/null",
        "CPU 占用（前 30）" to "top -n 1 -m 30",
        "内存占用（按进程）" to "dumpsys meminfo",
        "常驻服务" to "dumpsys activity services | grep -E 'ServiceRecord|app=ProcessRecord'",
        "当前前台" to "dumpsys activity activities | grep -E 'mFocusedActivity|mResumedActivity'",
        "系统设置 global / system / secure" to
            "echo '--- global'; settings list global; echo '--- system'; settings list system; echo '--- secure'; settings list secure",
        "输入法" to "ime list -s",
    )

    suspend fun shareIntent(context: Context): Intent = withContext(Dispatchers.IO) {
        val session = TvLink.session ?: error("没有连接电视")
        val now = Date()
        val report = buildString {
            appendLine("TVLink TV survey  ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(now)}")
            appendLine("TV ${session.info.model}, sdk ${session.info.sdk}, ${session.device.address}")
            for ((title, command) in sections) {
                val started = System.currentTimeMillis()
                val output = Diagnostics.execWithTimeout(session, command, COMMAND_TIMEOUT_S)
                appendLine()
                appendLine("===== $title  ($command)  ${System.currentTimeMillis() - started}ms =====")
                appendLine(output.trimEnd())
            }
        }
        Diag.i("TvSurvey", "survey of ${session.info.model}: ${report.length} chars")
        Diagnostics.shareText(context, "tvlink-tv-survey", now, "导出电视信息", report)
    }
}
