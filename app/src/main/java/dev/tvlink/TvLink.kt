package dev.tvlink

import android.content.Context
import android.net.Uri
import dadb.AdbAuthException
import dadb.AdbKeyPair
import dadb.Dadb
import dev.tvlink.mirror.MirrorQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.net.ConnectException
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

sealed interface LinkState {
    data object Idle : LinkState
    /**
     * [reconnecting]: automatically restoring a connection that dropped; [previous] is that dropped
     * session, so the remote can stay on screen (dimmed) instead of flashing to the device list.
     */
    data class Connecting(
        val device: TvDevice,
        val waitingForApproval: Boolean = false,
        val reconnecting: Boolean = false,
        val previous: TvSession? = null,
    ) : LinkState
    data class Connected(val session: TvSession) : LinkState
    /** [dropped]: an established connection ([previous]) was lost, vs. a connect attempt that failed. */
    data class Failed(
        val device: TvDevice,
        val message: String,
        val dropped: Boolean = false,
        val previous: TvSession? = null,
    ) : LinkState
}

data class InstallState(
    val apk: ApkFile,
    val phase: Phase,
    val progress: Float = 0f,
    val message: String? = null,
) {
    enum class Phase { WaitingForTv, Uploading, Installing, Done, Failed }
}

/** App-wide connection state; the UI only observes these flows and calls the functions below. */
object TvLink {
    private lateinit var app: Context
    private lateinit var store: DeviceStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var keyPair: AdbKeyPair? = null
    private var connectJob: Job? = null

    private val _state = MutableStateFlow<LinkState>(LinkState.Idle)
    val state: StateFlow<LinkState> = _state

    private val _devices = MutableStateFlow<List<TvDevice>>(emptyList())
    val devices: StateFlow<List<TvDevice>> = _devices

    private val _install = MutableStateFlow<InstallState?>(null)
    val install: StateFlow<InstallState?> = _install

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages

    val session: TvSession? get() = (_state.value as? LinkState.Connected)?.session

    fun init(context: Context) {
        app = context.applicationContext
        store = DeviceStore(app)
        _devices.value = store.all()
        // RSA key generation takes a moment; do it before the first connect.
        scope.launch { keyPair() }
    }

    fun connect(device: TvDevice) = connect(device, reconnecting = false, previous = null)

    /*
     * At most one connection to the TV at a time. An old TV (Mi TV 4A, Android 6) silently ignores
     * a new handshake while another connection from this phone is still open or closing (seen in
     * user logs). So: every connect gets a generation number and results of superseded attempts are
     * dropped (a late success is closed, a late failure is ignored); cancelling closes the socket
     * of the attempt in flight; and a new connect first waits for the previous session to close.
     */
    private val generation = AtomicLong(0)
    private val inFlight = AtomicReference<Dadb?>(null)
    @Volatile private var closing: Job? = null

    private fun connect(device: TvDevice, reconnecting: Boolean, previous: TvSession?) {
        val gen = invalidate()
        session?.let(::closeInBackground)
        _state.value = LinkState.Connecting(device, reconnecting = reconnecting, previous = previous)
        val previousClose = closing
        connectJob = scope.launch {
            previousClose?.join()
            var askedApproval = false
            val onAwaitingApproval = {
                // The TV is now showing its "allow USB debugging" dialog.
                askedApproval = true
                val now = _state.value
                if (gen == generation.get() && now is LinkState.Connecting && now.device == device) {
                    _state.value = now.copy(waitingForApproval = true)
                }
            }
            // A trusted phone gets its handshake answer in well under a second, so silence is cut
            // short and retried rather than waited out (waiting for "allow" switches to a long timeout).
            val attempts = if (reconnecting) RECONNECT_ATTEMPTS else CONNECT_ATTEMPTS
            val handshakeTimeout = if (reconnecting) RECONNECT_HANDSHAKE_MS else HANDSHAKE_MS
            Diag.i(TAG, "${if (reconnecting) "reconnect" else "connect"} #$gen ${device.address}, up to $attempts attempt(s), handshake ${handshakeTimeout}ms")
            var error: Exception? = null
            for (attempt in 1..attempts) {
                if (attempt > 1) delay(RECONNECT_BACKOFF_MS * (attempt - 1))
                if (gen != generation.get()) return@launch
                val started = System.currentTimeMillis()
                try {
                    val session = open(device, handshakeTimeout, onAwaitingApproval)
                    if (gen != generation.get()) {
                        Diag.i(TAG, "connect #$gen superseded after connecting; closing it")
                        session.close(restoreKeyboard = false)
                        return@launch
                    }
                    Diag.i(TAG, "attempt $attempt connected in ${System.currentTimeMillis() - started}ms: ${session.info.model}, sdk ${session.info.sdk}")
                    onConnected(session)
                    return@launch
                } catch (e: CancellationException) {
                    Diag.i(TAG, "attempt $attempt cancelled")
                    throw e
                } catch (e: Exception) {
                    if (gen != generation.get()) {
                        Diag.i(TAG, "connect #$gen superseded (${e.javaClass.simpleName})")
                        return@launch
                    }
                    Diag.w(TAG, "attempt $attempt failed after ${System.currentTimeMillis() - started}ms", e)
                    error = e
                    // Waiting on the person at the TV, or refused outright: retrying will not help.
                    if (askedApproval || generateSequence<Throwable>(e) { it.cause }.any { it is AdbAuthException }) break
                }
            }
            if (gen != generation.get()) return@launch
            val message = describe(error!!, askedApproval)
            Diag.w(TAG, "giving up on ${device.address}: $message")
            _state.value = LinkState.Failed(device, message)
        }
    }

    /** Supersedes any connect in progress (closing its socket) and returns the new generation. */
    private fun invalidate(): Long {
        val gen = generation.incrementAndGet()
        connectJob?.cancel()
        inFlight.getAndSet(null)?.let { pending ->
            Diag.i(TAG, "aborting connect in flight")
            runCatching { pending.close() }
        }
        return gen
    }

    private fun closeInBackground(old: TvSession, restoreKeyboard: Boolean = true) {
        val before = closing
        closing = scope.launch {
            before?.join()
            old.close(restoreKeyboard)
        }
    }

    private fun onConnected(session: TvSession) {
        (_state.value as? LinkState.Connecting)?.previous
            ?.takeIf { it.device.address == session.device.address }
            ?.let(session::inheritAerial)
        store.save(session.device.copy(name = session.info.model))
        _devices.value = store.all()
        _state.value = LinkState.Connected(session)
        (_install.value)?.takeIf { it.phase == InstallState.Phase.WaitingForTv }?.let { installOn(session, it.apk) }
        scope.launch { startRemoteInput(session) }
    }

    private fun open(device: TvDevice, handshakeTimeout: Int, onAwaitingApproval: () -> Unit): TvSession {
        val dadb = Dadb.create(
            device.host, device.port, keyPair(),
            connectTimeout = 4_000,
            // Long enough to tap "allow" on the TV and for slow installs; the heartbeat keeps idle reads alive.
            socketTimeout = 120_000,
            keepAlive = true,
            handshakeTimeout = handshakeTimeout,
            onAwaitingApproval = onAwaitingApproval,
        )
        inFlight.set(dadb)
        try {
            val props = dadb.open("shell:getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.sdk")
                .use { it.source.readUtf8() }.lines().map { it.trim() }
            val model = listOf(props.getOrNull(0), props.getOrNull(1)).filterNot { it.isNullOrBlank() }
                .joinToString(" ").ifBlank { device.address }
            val info = TvInfo(model, props.getOrNull(2)?.toIntOrNull() ?: 0)
            val session = TvSession(device, dadb, info, onLost = ::onLost)
            session.start(injectorDex())
            return session
        } catch (e: Exception) {
            runCatching { dadb.close() }
            throw e
        } finally {
            inFlight.compareAndSet(dadb, null)
        }
    }

    fun disconnect() {
        Diag.i(TAG, "disconnect by user")
        disconnectNow()
    }

    private fun disconnectNow() {
        invalidate()
        val old = session
        _state.value = LinkState.Idle
        if (old != null) closeInBackground(old)
    }

    private fun startRemoteInput(session: TvSession) {
        val key = "previous_ime:" + session.device.address
        val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        try {
            session.startRemoteInput(copyAsset("tvlink-ime.apk"), prefs.getString(key, null)) { previous ->
                prefs.edit().putString(key, previous).apply()
            }
        } catch (e: Exception) {
            Diag.w("TvLink", "remote input unavailable", e)
        }
    }

    /** Sets up "TVLink 远程输入" on the TV again (after it failed or never connected). */
    fun retryKeyboard() {
        val s = session ?: return
        scope.launch { startRemoteInput(s) }
    }

    fun cancelConnect() {
        Diag.i(TAG, "connect cancelled by user")
        invalidate()
        _state.value = LinkState.Idle
    }

    fun forget(device: TvDevice) {
        store.remove(device)
        _devices.value = store.all()
    }

    fun key(code: Int, long: Boolean = false) = session?.key(code, long)

    /**
     * Restarts the TV and leaves the connection (the TV drops it anyway). The TV's own keyboard is
     * put back first: after the reboot nothing would switch it back from TVLink's until the phone
     * connects again.
     */
    fun reboot() {
        val old = session ?: return
        Diag.i(TAG, "reboot by user")
        invalidate()
        _state.value = LinkState.Idle
        _messages.tryEmit("电视正在重启")
        val before = closing
        closing = scope.launch {
            before?.join()
            old.reboot()
        }
    }

    /** Receives an APK (share sheet, "open with", or picker). Installs now if connected, else after connecting. */
    fun installFromUri(uri: Uri) {
        scope.launch {
            val apk = try {
                ApkFile.fromUri(app, uri)
            } catch (e: SecurityException) {
                _messages.tryEmit("读不到文件，先存到手机再用 + 选择")
                return@launch
            } catch (e: Exception) {
                _messages.tryEmit(e.message ?: "无法读取 APK")
                return@launch
            }
            val s = session
            if (s != null) installOn(s, apk) else _install.value = InstallState(apk, InstallState.Phase.WaitingForTv)
        }
    }

    fun launchInstalled() {
        val pkg = _install.value?.apk?.packageName ?: return
        val s = session ?: return
        scope.launch {
            val ok = runCatching { s.launch(pkg) }.getOrDefault(false)
            if (!ok) _messages.tryEmit("这个应用没有界面")
            _install.value = null
        }
    }

    fun dismissInstall() {
        _install.value = null
    }

    private fun installOn(session: TvSession, apk: ApkFile) = scope.launch {
        _install.value = InstallState(apk, InstallState.Phase.Uploading)
        val error = try {
            session.install(apk.file) { sent, total ->
                val phase = if (sent >= total) InstallState.Phase.Installing else InstallState.Phase.Uploading
                _install.value = InstallState(apk, phase, sent.toFloat() / total)
            }
        } catch (e: Exception) {
            describe(e)
        }
        _install.value = if (error == null) {
            InstallState(apk, InstallState.Phase.Done, 1f)
        } else {
            InstallState(apk, InstallState.Phase.Failed, message = explainInstallError(error))
        }
        if (pauseAfterInstall && !foreground) {
            pauseAfterInstall = false
            session?.let(::pause)
        }
    }

    @Volatile private var foreground = false
    @Volatile private var pauseAfterInstall = false

    /** A connection lost while TVLink is on screen is reconnected right away. */
    private fun onLost(session: TvSession, reason: String) {
        if (this.session !== session) return
        Diag.w(TAG, "connection to ${session.device.address} lost (${if (foreground) "foreground" else "background"})")
        _state.value = LinkState.Failed(session.device, reason, dropped = true, previous = session)
        if (foreground) reconnectDropped()
    }

    fun onForeground() {
        Diag.i(TAG, "app to foreground, state ${_state.value.javaClass.simpleName}")
        foreground = true
        pauseAfterInstall = false
        session?.checkAlive()
        reconnectDropped() // also resumes a connection paused in the background
    }

    /**
     * Disconnect cleanly as soon as TVLink leaves the screen. In the background the system soon
     * freezes the app or cuts its network without the TV being told; an old TV (Mi TV 4A) then keeps
     * that half-open connection and ignores every new one until its ADB is restarted. Closing while
     * the network still works avoids that; returning reconnects in a fraction of a second.
     */
    fun onBackground() {
        Diag.i(TAG, "app to background")
        foreground = false
        val s = session ?: return
        val phase = _install.value?.phase
        if (phase == InstallState.Phase.Uploading || phase == InstallState.Phase.Installing) {
            Diag.i(TAG, "install running; pausing the connection once it finishes")
            pauseAfterInstall = true
            return
        }
        pause(s)
    }

    private fun pause(s: TvSession) {
        if (session !== s) return
        Diag.i(TAG, "pausing connection to ${s.device.address} while in background")
        invalidate()
        _state.value = LinkState.Failed(s.device, "已暂停", dropped = true, previous = s)
        // Keep the TV on TVLink's keyboard for a quick return; it switches itself back after 15 s.
        closeInBackground(s, restoreKeyboard = false)
    }

    private fun reconnectDropped() {
        val failed = _state.value as? LinkState.Failed ?: return
        if (failed.dropped) connect(failed.device, reconnecting = true, previous = failed.previous)
    }

    @Synchronized
    private fun keyPair(): AdbKeyPair = keyPair ?: AdbKeys.load(app).also { keyPair = it }

    /** Last mirroring quality the user picked. */
    var mirrorQuality: MirrorQuality
        get() {
            val label = app.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("mirror_quality", null)
            return MirrorQuality.ALL.firstOrNull { it.label == label } ?: MirrorQuality.DEFAULT
        }
        set(value) {
            app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("mirror_quality", value.label).apply()
        }

    /** The scrcpy server copied out of the APK, so it can be pushed to the TV. */
    fun scrcpyServer(): File = copyAsset("scrcpy-server.jar")

    private fun injectorDex(): File = copyAsset("injector.dex")

    private fun copyAsset(name: String): File {
        val file = File(app.cacheDir, name)
        app.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }

    private fun describe(e: Throwable, askedApproval: Boolean = false): String {
        val chain = generateSequence(e) { it.cause }.toList()
        return when {
            chain.any { it is AdbAuthException } -> "电视拒绝了连接"
            isConnectionRefused(e) -> REFUSED_MESSAGE
            chain.any { it is SocketTimeoutException } && chain.any { it.message?.contains("handshake") == true } ->
                if (askedApproval) "未在电视上点「允许」" else "电视无响应：在电视上关掉再打开「ADB 调试」，或重启电视"
            // On Android, "no route to host" also surfaces as ConnectException, so this must come after the refused check.
            chain.any { it is ConnectException || it is NoRouteToHostException || it is UnknownHostException || it is SocketTimeoutException } ->
                OFFLINE_MESSAGE
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    private const val TAG = "TvLink"
    private const val HANDSHAKE_MS = 5_000
    // Enough tries to outlast the ~5 s it takes an old TV to drop a dead connection (injector tick).
    private const val CONNECT_ATTEMPTS = 3
    private const val RECONNECT_HANDSHAKE_MS = 3_000
    private const val RECONNECT_ATTEMPTS = 4
    private const val RECONNECT_BACKOFF_MS = 500L

    const val REFUSED_MESSAGE = "电视待机、ADB 未开启，或 IP 已变更"
    const val OFFLINE_MESSAGE = "找不到电视：已关机、断网，或 IP 已变更"

    private fun explainInstallError(raw: String): String {
        val hint = when {
            "UPDATE_INCOMPATIBLE" in raw -> "签名不一致，先卸载电视上的旧版"
            "VERSION_DOWNGRADE" in raw -> "电视上版本更高，先卸载"
            "INSUFFICIENT_STORAGE" in raw -> "电视存储空间不足"
            "NO_MATCHING_ABIS" in raw -> "不支持电视的 CPU 架构"
            "OLDER_SDK" in raw -> "电视系统版本过低"
            "USER_RESTRICTED" in raw -> "电视禁止 ADB 安装应用"
            "INVALID_APK" in raw || "PARSE_FAILED" in raw -> "APK 文件已损坏"
            else -> null
        }
        return hint ?: raw
    }
}
