package dev.tvlink

import android.content.Context
import android.util.Log
import dadb.AdbTrace
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostic log: every line goes to logcat; in diagnostic builds (-Pdiagnostics=true) also to a
 * file in the app's private storage, so a connection problem seen on the user's phone can be
 * exported later ("导出诊断日志"). The file is capped at [MAX_BYTES]; the previous one is kept as a
 * single backup. Regular builds write no file and record no handshake trace.
 */
object Diag {
    private const val MAX_BYTES = 512 * 1024
    private val lock = Any()
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var file: File? = null

    fun init(context: Context) {
        val dir = File(context.filesDir, "diag")
        if (!BuildConfig.DIAGNOSTICS) {
            dir.deleteRecursively() // left over from a diagnostic build
            return
        }
        file = File(dir, "tvlink.log").apply { parentFile?.mkdirs() }
        AdbTrace.sink = { message -> i("adb", message) }
    }

    fun d(tag: String, message: String, error: Throwable? = null) = write(Log.DEBUG, "D", tag, message, error)
    fun i(tag: String, message: String, error: Throwable? = null) = write(Log.INFO, "I", tag, message, error)
    fun w(tag: String, message: String, error: Throwable? = null) = write(Log.WARN, "W", tag, message, error)

    /** The log so far, oldest first (backup file, then the current one). */
    fun read(): String = synchronized(lock) {
        val current = file ?: return ""
        listOf(backup(current), current).filter { it.exists() }.joinToString("") { it.readText() }
    }

    private fun write(priority: Int, level: String, tag: String, message: String, error: Throwable?) {
        Log.println(priority, tag, if (error == null) message else "$message\n${Log.getStackTraceString(error)}")
        val target = file ?: return
        val causes = error?.let { e ->
            generateSequence(e) { it.cause }.joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
        }
        synchronized(lock) {
            val line = buildString {
                append(time.format(Date())).append(' ').append(level).append('/').append(tag)
                append(" [").append(Thread.currentThread().name).append("] ").append(message)
                if (causes != null) append("\n    ").append(causes)
                append('\n')
            }
            runCatching {
                if (target.length() > MAX_BYTES) {
                    backup(target).delete()
                    target.renameTo(backup(target))
                }
                target.appendText(line)
            }
        }
    }

    private fun backup(current: File) = File(current.parentFile, current.name + ".1")
}
