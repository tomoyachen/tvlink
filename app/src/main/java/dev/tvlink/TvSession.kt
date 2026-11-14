package dev.tvlink

import dadb.AdbConnectionClosedException
import dadb.AdbStream
import dadb.AdbStreamOpenException
import dadb.Dadb
import dadb.InstallResult
import dadb.SyncResult
import okio.Buffer
import okio.ForwardingSource
import okio.source
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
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

    private val _aerial = MutableStateFlow<AerialState>(AerialState.Unknown)

    /**
     * The Aerial launcher and its "开机自动打开 ADB" option on this TV. Looked up right after
     * connecting (`am broadcast` takes a second or two on an old TV) and again when the menu opens.
     */
    val aerial: StateFlow<AerialState> = _aerial

    /** A reconnect to the same TV starts from what the previous connection knew. */
    fun inheritAerial(from: TvSession) {
        if (_aerial.value == AerialState.Unknown) _aerial.compareAndSet(AerialState.Unknown, from.aerial.value)
    }

    /** Reads Aerial's state again; a failed read keeps what is known. */
    fun refreshAerial() {
        runCatching { AerialAdb.read(this) }
            .onSuccess { keep -> _aerial.value = if (keep == null) AerialState.Absent else AerialState.Present(keep) }
            .onFailure { Diag.w(TAG, "reading Aerial failed", it) }
    }

    /** On failure, reads the state again: Aerial may have been uninstalled since it was last seen. */
    fun setKeepAdb(keep: Boolean): Result<Boolean> =
        runCatching { AerialAdb.set(this, keep) }.getOrElse { Result.failure(it) }
            .onSuccess { _aerial.value = AerialState.Present(it) }
            .onFailure { refreshAerial() }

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
                Diag.w(TAG, "injector unavailable, staying on `input`", e)
                _keyMode.value = KeyMode.Compat
            }
        }
        writer.scheduleWithFixedDelay(::heartbeat, HEARTBEAT_S, HEARTBEAT_S, TimeUnit.SECONDS)
        thread(name = "tv-aerial", isDaemon = true) { refreshAerial() }
    }

    private fun startInjector(dex: File) {
        push(dex, REMOTE_DEX)

        val stream = openWithoutTerminal("CLASSPATH=$REMOTE_DEX app_process / dev.tvlink.injector.Injector")
        val ready = AtomicBoolean(false)
        val settled = CountDownLatch(1)
        thread(name = "tv-injector-reader", isDaemon = true) {
            try {
                while (true) {
                    val line = stream.source.readUtf8Line()?.trim() ?: break
                    when {
                        // "tick" is the TV-side heartbeat (see Injector.startTicking); it also proves the TV is alive.
                        line == "pong" || line == "tick" -> lastPong = System.currentTimeMillis()
                        line == "READY" -> { ready.set(true); settled.countDown() }
                        line.startsWith("FAIL") -> { Diag.w(TAG, "injector: $line"); settled.countDown() }
                        else -> Diag.d(TAG, "injector: $line")
                    }
                }
            } catch (e: Exception) {
                Diag.d(TAG, "injector stream ended", e)
                // The whole connection died (not just the injector): reconnect now instead of waiting
                // for the next heartbeat to find out.
                if (e is AdbConnectionClosedException && injector === stream && !closed.get()) {
                    settled.countDown()
                    lost(LOST_MESSAGE)
                    return@thread
                }
            }
            settled.countDown()
            if (injector === stream) {
                injector = null
                _keyMode.value = KeyMode.Compat
                if (!closed.get()) Diag.w(TAG, "injector exited; using `input` from now on")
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

    /**
     * Runs [command] over adb's raw "exec:" service. Old adbd (e.g. Android 6) runs "shell:" commands
     * on a terminal that echoes everything written to stdin back on stdout; "exec:" has no terminal.
     * Falls back to "shell:" where adbd refuses "exec:" (before Android 5).
     */
    private fun openWithoutTerminal(command: String): AdbStream = try {
        dadb.open("exec:$command")
    } catch (e: AdbStreamOpenException) {
        Diag.i(TAG, "exec: not supported, using shell:")
        dadb.open("shell:$command")
    }

    /** Opens a raw adb service stream, e.g. "shell:cmd" or "localabstract:name". */
    fun open(destination: String): AdbStream = dadb.open(destination)

    fun push(file: File, remotePath: String) {
        val result = dadb.push(file.source(), remotePath, REGULAR_FILE_0644, System.currentTimeMillis())
        if (result is SyncResult.Failure) error("push $remotePath: ${result.reason}")
    }

    /** Blocking: installs and activates the TV-side IME. */
    private val keyboardStarting = AtomicBoolean(false)

    /**
     * Blocking: installs and activates the TV-side IME. Only one setup runs at a time; extra calls
     * (e.g. tapping "重试" repeatedly) are ignored rather than racing each other and leaving several
     * IME connections behind.
     */
    fun startRemoteInput(imeApk: File, rememberedPrevious: String?, onPrevious: (String) -> Unit) {
        if (!keyboardStarting.compareAndSet(false, true)) {
            Diag.i(TAG, "keyboard setup already running")
            return
        }
        try {
            _keyboardError.value = null
            _remoteInput.value?.let { old ->
                _remoteInput.value = null
                // Not restoring the TV's own keyboard here: we switch straight back to ours, and
                // every switch makes the TV rebind its IME.
                old.close(restoreKeyboard = false)
            }
            val input = RemoteInput(this, rememberedPrevious, onPrevious)
            try {
                input.start(imeApk)
            } catch (e: Exception) {
                _keyboardError.value = e.message ?: e.javaClass.simpleName
                throw e
            }
            if (closed.get()) input.close(restoreKeyboard = false) else _remoteInput.value = input
        } finally {
            keyboardStarting.set(false)
        }
    }

    /**
     * Blocking; call off the main thread. [restoreKeyboard] gives the TV its own keyboard back first,
     * which needs a working connection (on a dropped connection the TV restores it by itself).
     */
    /** Puts the TV's keyboard back, asks adbd to reboot, then closes. */
    fun reboot() {
        runCatching { _remoteInput.value?.close(restoreKeyboard = true) }
        _remoteInput.value = null
        // adbd answers "reboot:" by restarting; the stream ends when the TV goes. Give it a few
        // seconds, then close regardless (closing unblocks the read).
        val request = thread(name = "tv-reboot", isDaemon = true) {
            runCatching { dadb.open("reboot:").use { it.source.readUtf8() } }
                .onFailure { Diag.i("TvSession", "reboot stream ended: $it") }
        }
        request.join(REBOOT_WAIT_MS)
        close(restoreKeyboard = false)
    }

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

    /**
     * Called when the app comes back to the foreground: the system may have frozen it long enough
     * for the connection to die. Ping the TV and treat silence as a drop, so reconnecting starts
     * now rather than at the next heartbeat.
     */
    fun checkAlive() {
        if (closed.get()) return
        thread(name = "tv-alive-check", isDaemon = true) {
            val started = System.currentTimeMillis()
            val alive = try {
                ping(ALIVE_TIMEOUT_MS)
            } catch (e: Exception) {
                if (!closed.get()) Diag.w(TAG, "alive check error", e)
                false
            }
            if (closed.get()) return@thread // a reconnect already replaced this session; its answer is moot
            Diag.i(TAG, "alive check: ${if (alive) "ok" else "no answer"} after ${System.currentTimeMillis() - started}ms")
            if (!alive) lost(LOST_MESSAGE)
        }
    }

    /** True if the TV answers within [timeoutMs]. */
    private fun ping(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        val stream = injector
        if (stream != null) {
            val sentAt = System.currentTimeMillis()
            writer.submit { writeLine(stream, "p") }.get(timeoutMs, TimeUnit.MILLISECONDS)
            while (System.currentTimeMillis() < deadline) {
                if (lastPong >= sentAt) return true
                Thread.sleep(50)
            }
            return false
        }
        // Compatibility mode (no injector): a shell round trip, bounded by the timeout.
        val echo = FutureTask { exec("echo ok") }
        thread(name = "tv-alive-echo", isDaemon = true) { echo.run() }
        return echo.get(timeoutMs, TimeUnit.MILLISECONDS).contains("ok")
    }

    private fun heartbeat() {
        if (closed.get()) return
        val stream = injector
        try {
            if (stream != null) {
                val silentMs = System.currentTimeMillis() - lastPong
                if (silentMs > HEARTBEAT_S * 3 * 1000) {
                    Diag.w(TAG, "heartbeat: no pong for ${silentMs / 1000}s")
                    lost(LOST_MESSAGE)
                    return
                }
                // Also keeps data flowing so idle reads never hit the socket timeout.
                writeLine(stream, "p")
            } else {
                exec("echo")
            }
        } catch (e: Exception) {
            Diag.w(TAG, "heartbeat failed", e)
            lost(LOST_MESSAGE)
        }
    }

    private fun submit(block: () -> Unit) {
        if (closed.get()) return
        writer.execute {
            try {
                block()
            } catch (e: Exception) {
                Diag.w(TAG, "command failed", e)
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
        const val ALIVE_TIMEOUT_MS = 2_000L
        const val REMOTE_DEX = "/data/local/tmp/tvlink-injector.dex"
        const val REMOTE_APK = "/data/local/tmp/tvlink-install.apk"
        const val REGULAR_FILE_0644 = 0x81A4 // S_IFREG | 0644
        const val INJECTOR_START_S = 30L
        const val HEARTBEAT_S = 15L
        const val REBOOT_WAIT_MS = 5_000L
    }
}
