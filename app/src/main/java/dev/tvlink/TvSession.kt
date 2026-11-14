package dev.tvlink

import android.util.Log
import dadb.AdbStream
import dadb.Dadb
import dadb.InstallResult
import dadb.SyncResult
import okio.Buffer
import okio.ForwardingSource
import okio.source
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class TvInfo(val model: String, val sdk: Int)

/** How key presses reach the TV. Starting until the injector has either come up or failed. */
enum class KeyMode { Starting, Fast, Compat }

/**
 * One live adb connection to a TV.
 *
 * Key presses go through the injector process (see :injector) when it starts, otherwise through
 * `input keyevent`. All writes are serialized on [writer] so key order is preserved.
 */
class TvSession(
    val device: TvDevice,
    private val dadb: Dadb,
    val info: TvInfo,
    private val onLost: (TvSession, String) -> Unit,
) {
    private val writer = Executors.newSingleThreadScheduledExecutor { Thread(it, "tv-writer") }
    private val closed = AtomicBoolean(false)

    @Volatile private var injector: AdbStream? = null
    @Volatile private var lastPong = 0L

    private val _remoteInput = MutableStateFlow<RemoteInput?>(null)

    /** "TVLink 远程输入" on the TV, once it is installed and active. */
    val remoteInput: StateFlow<RemoteInput?> = _remoteInput

    private val _keyMode = MutableStateFlow(KeyMode.Starting)

    /** Fast once key presses go through the low-latency injector; `input keyevent` is used otherwise. */
    val keyMode: StateFlow<KeyMode> = _keyMode

    private val _keyboardError = MutableStateFlow<String?>(null)

    /** Why "TVLink 远程输入" could not be installed or activated on the TV, or null. */
    val keyboardError: StateFlow<String?> = _keyboardError

    /**
     * The injector starts in the background: a slow TV can take many seconds to boot a VM with
     * app_process, and the remote should be usable (via `input`) in the meantime.
     */
    fun start(injectorDex: File) {
        thread(name = "tv-injector-start", isDaemon = true) {
            try {
                startInjector(injectorDex)
            } catch (e: Exception) {
                Log.w(TAG, "injector unavailable, staying on `input`", e)
                _keyMode.value = KeyMode.Compat
            }
        }
        writer.scheduleWithFixedDelay(::heartbeat, HEARTBEAT_S, HEARTBEAT_S, TimeUnit.SECONDS)
    }

    private fun startInjector(dex: File) {
        push(dex, REMOTE_DEX)

        val stream = dadb.open("shell:CLASSPATH=$REMOTE_DEX app_process / dev.tvlink.injector.Injector")
        val ready = AtomicBoolean(false)
        val settled = CountDownLatch(1)
        thread(name = "tv-injector-reader", isDaemon = true) {
            try {
                while (true) {
                    val line = stream.source.readUtf8Line()?.trim() ?: break
                    when {
                        line == "pong" -> lastPong = System.currentTimeMillis()
                        line == "READY" -> { ready.set(true); settled.countDown() }
                        line.startsWith("FAIL") -> { Log.w(TAG, "injector: $line"); settled.countDown() }
                        else -> Log.d(TAG, "injector: $line")
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "injector stream ended", e)
            }
            settled.countDown()
            if (injector === stream) {
                injector = null
                _keyMode.value = KeyMode.Compat
                if (!closed.get()) Log.w(TAG, "injector exited; using `input` from now on")
            }
        }
        if (!settled.await(INJECTOR_START_S, TimeUnit.SECONDS) || !ready.get()) {
            runCatching { stream.close() }
            error("injector did not start")
        }
        if (closed.get()) {
            runCatching { stream.close() }
            return
        }
        lastPong = System.currentTimeMillis()
        injector = stream
        _keyMode.value = KeyMode.Fast
    }

    fun key(code: Int, long: Boolean = false) = submit {
        val stream = injector
        if (stream != null) {
            writeLine(stream, if (long) "l $code" else "k $code")
        } else {
            exec(if (long) "input keyevent --longpress $code" else "input keyevent $code")
        }
    }

    /** Installs [apk] on the TV. Returns null on success, or the TV's error text. */
    fun install(apk: File, onProgress: (sent: Long, total: Long) -> Unit): String? {
        val total = apk.length()
        val source = object : ForwardingSource(apk.source()) {
            var sent = 0L
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = super.read(sink, byteCount)
                if (n > 0) {
                    sent += n
                    onProgress(sent, total)
                }
                return n
            }
        }
        // -r: replace an existing install; -t: allow test-only APKs (Android Studio debug builds).
        if (dadb.supportsFeature("cmd")) {
            // Android 7+: stream straight into the package manager.
            return when (val result = dadb.install(source, total, "-r", "-t")) {
                InstallResult.Success -> null
                is InstallResult.Failure -> result.reason.trim()
            }
        }
        // Older TVs: push, then `pm install`. Old pm prints a "pkg: ..." line before "Success".
        val pushed = dadb.push(source, REMOTE_APK, REGULAR_FILE_0644, System.currentTimeMillis())
        if (pushed is SyncResult.Failure) return "传输失败：${pushed.reason}"
        val output = try {
            exec("pm install -r -t $REMOTE_APK")
        } finally {
            runCatching { exec("rm -f $REMOTE_APK") }
        }
        return if (output.lines().any { it.trim() == "Success" }) null else output.trim().ifEmpty { "安装失败" }
    }

    /** Opens the app's TV launcher activity, falling back to the phone launcher activity. */
    fun launch(packageName: String): Boolean {
        val tv = exec("monkey -p $packageName -c android.intent.category.LEANBACK_LAUNCHER 1")
        if (!tv.contains("No activities found")) return true
        val phone = exec("monkey -p $packageName -c android.intent.category.LAUNCHER 1")
        return !phone.contains("No activities found")
    }

    fun exec(command: String): String = dadb.open("shell:$command").use { it.source.readUtf8() }

    /** Opens a raw adb service stream, e.g. "shell:cmd" or "localabstract:name". */
    fun open(destination: String): AdbStream = dadb.open(destination)

    fun push(file: File, remotePath: String) {
        val result = dadb.push(file.source(), remotePath, REGULAR_FILE_0644, System.currentTimeMillis())
        if (result is SyncResult.Failure) error("push $remotePath: ${result.reason}")
    }

    /** Blocking: installs and activates the TV-side IME. */
    fun startRemoteInput(imeApk: File, rememberedPrevious: String?, onPrevious: (String) -> Unit) {
        _keyboardError.value = null
        _remoteInput.value?.let { old ->
            _remoteInput.value = null
            old.close()
        }
        val input = RemoteInput(this, rememberedPrevious, onPrevious)
        try {
            input.start(imeApk)
        } catch (e: Exception) {
            _keyboardError.value = e.message ?: e.javaClass.simpleName
            throw e
        }
        if (closed.get()) input.close(restoreKeyboard = false) else _remoteInput.value = input
    }

    /**
     * Blocking; call off the main thread. [restoreKeyboard] gives the TV its own keyboard back first,
     * which needs a working connection (on a dropped connection the TV restores it by itself).
     */
    fun close(restoreKeyboard: Boolean = true) {
        if (!closed.compareAndSet(false, true)) return
        // Always stop the IME connector: left running it keeps opening adb connections to the TV,
        // and an old single-threaded adbd (Android 6 TVs) then stops answering new handshakes.
        runCatching { _remoteInput.value?.close(restoreKeyboard) }
        _remoteInput.value = null
        writer.shutdownNow()
        runCatching { injector?.close() }
        injector = null
        runCatching { dadb.close() }
    }

    private fun heartbeat() {
        if (closed.get()) return
        val stream = injector
        try {
            if (stream != null) {
                if (System.currentTimeMillis() - lastPong > HEARTBEAT_S * 3 * 1000) {
                    lost(LOST_MESSAGE)
                    return
                }
                // Also keeps data flowing so idle reads never hit the socket timeout.
                writeLine(stream, "p")
            } else {
                exec("echo")
            }
        } catch (e: Exception) {
            lost(LOST_MESSAGE)
        }
    }

    private fun submit(block: () -> Unit) {
        if (closed.get()) return
        writer.execute {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "command failed", e)
                lost(LOST_MESSAGE)
            }
        }
    }

    private fun writeLine(stream: AdbStream, line: String) {
        stream.sink.writeUtf8(line).writeUtf8("\n").flush()
    }

    private fun lost(reason: String) {
        if (closed.get()) return
        close(restoreKeyboard = false)
        onLost(this, reason)
    }

    private companion object {
        const val TAG = "TvSession"
        const val LOST_MESSAGE = "连接已断开"
        const val REMOTE_DEX = "/data/local/tmp/tvlink-injector.dex"
        const val REMOTE_APK = "/data/local/tmp/tvlink-install.apk"
        const val REGULAR_FILE_0644 = 0x81A4 // S_IFREG | 0644
        const val INJECTOR_START_S = 30L
        const val HEARTBEAT_S = 15L
    }
}
