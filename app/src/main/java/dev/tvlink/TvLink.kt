package dev.tvlink

import android.content.Context
import android.net.Uri
import android.util.Log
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
import kotlinx.coroutines.launch
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

sealed interface LinkState {
    data object Idle : LinkState
    data class Connecting(val device: TvDevice, val waitingForApproval: Boolean = false) : LinkState
    data class Connected(val session: TvSession) : LinkState
    /** [dropped]: an established connection was lost (vs. a connect attempt that failed). */
    data class Failed(val device: TvDevice, val message: String, val dropped: Boolean = false) : LinkState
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

    fun connect(device: TvDevice) {
        session?.let { old -> scope.launch { old.close() } }
        connectJob?.cancel()
        _state.value = LinkState.Connecting(device)
        connectJob = scope.launch {
            var askedApproval = false
            try {
                val session = open(device) {
                    // The TV is now showing its "allow USB debugging" dialog.
                    askedApproval = true
                    val now = _state.value
                    if (now is LinkState.Connecting && now.device == device) _state.value = now.copy(waitingForApproval = true)
                }
                val saved = device.copy(name = session.info.model)
                store.save(saved)
                _devices.value = store.all()
                _state.value = LinkState.Connected(session)
                (_install.value)?.takeIf { it.phase == InstallState.Phase.WaitingForTv }?.let { installOn(session, it.apk) }
                scope.launch { startRemoteInput(session) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = LinkState.Failed(device, describe(e, askedApproval))
            }
        }
    }

    private fun open(device: TvDevice, onAwaitingApproval: () -> Unit): TvSession {
        val dadb = Dadb.create(
            device.host, device.port, keyPair(),
            connectTimeout = 4_000,
            // Long enough to tap "allow" on the TV and for slow installs; the heartbeat keeps idle reads alive.
            socketTimeout = 120_000,
            keepAlive = true,
            // A trusted phone gets an answer within a second or two; silence means adbd is stuck.
            handshakeTimeout = 15_000,
            onAwaitingApproval = onAwaitingApproval,
        )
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
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        val old = session
        _state.value = LinkState.Idle
        if (old != null) scope.launch { old.close() }
    }

    private fun startRemoteInput(session: TvSession) {
        val key = "previous_ime:" + session.device.address
        val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        try {
            session.startRemoteInput(copyAsset("tvlink-ime.apk"), prefs.getString(key, null)) { previous ->
                prefs.edit().putString(key, previous).apply()
            }
        } catch (e: Exception) {
            Log.w("TvLink", "remote input unavailable", e)
        }
    }

    /** Sets up "TVLink 远程输入" on the TV again (after it failed or never connected). */
    fun retryKeyboard() {
        val s = session ?: return
        scope.launch { startRemoteInput(s) }
    }

    fun cancelConnect() {
        connectJob?.cancel()
        _state.value = LinkState.Idle
    }

    fun forget(device: TvDevice) {
        store.remove(device)
        _devices.value = store.all()
    }

    fun key(code: Int, long: Boolean = false) = session?.key(code, long)

    /** Receives an APK (share sheet, "open with", or picker). Installs now if connected, else after connecting. */
    fun installFromUri(uri: Uri) {
        scope.launch {
            val apk = try {
                ApkFile.fromUri(app, uri)
            } catch (e: SecurityException) {
                _messages.tryEmit("无法读取该文件，请先保存再用 + 选择")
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
            if (!ok) _messages.tryEmit("该应用没有可打开的界面")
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
    }

    @Volatile private var foreground = false

    /**
     * A dropped connection (often the system freezing the app in the background) is reconnected
     * once: right away if TVLink is on screen, otherwise when it comes back to the foreground.
     */
    private fun onLost(session: TvSession, reason: String) {
        if (this.session !== session) return
        _state.value = LinkState.Failed(session.device, reason, dropped = true)
        if (foreground) reconnectDropped()
    }

    fun onForeground() {
        foreground = true
        reconnectDropped()
    }

    fun onBackground() {
        foreground = false
    }

    private fun reconnectDropped() {
        val failed = _state.value as? LinkState.Failed ?: return
        if (failed.dropped) connect(failed.device)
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
                if (askedApproval) "未在电视上点「允许」" else "电视无响应，可重启电视后再试"
            // On Android, "no route to host" also surfaces as ConnectException, so this must come after the refused check.
            chain.any { it is ConnectException || it is NoRouteToHostException || it is UnknownHostException || it is SocketTimeoutException } ->
                OFFLINE_MESSAGE
            else -> e.message ?: e.javaClass.simpleName
        }
    }

    const val REFUSED_MESSAGE = "电视待机、ADB 未开启，或 IP 已变更"
    const val OFFLINE_MESSAGE = "找不到电视：已关机、断网，或 IP 已变更"

    private fun explainInstallError(raw: String): String {
        val hint = when {
            "UPDATE_INCOMPATIBLE" in raw -> "签名不一致，请先卸载电视上的旧版本"
            "VERSION_DOWNGRADE" in raw -> "电视上的版本更高，请先卸载"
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
