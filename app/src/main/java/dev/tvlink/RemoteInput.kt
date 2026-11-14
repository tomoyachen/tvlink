package dev.tvlink

import android.util.Base64
import dadb.AdbStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** A text field focused on the TV. */
data class TvTextField(val id: Long, val inputType: Int, val imeOptions: Int, val text: String)

/**
 * Phone side of "TVLink 远程输入" (the :ime module). While connected, the TV's keyboard is switched
 * to it; it reports focused text fields and writes what the phone types. See RemoteInputService.java
 * for the line protocol.
 */
class RemoteInput(
    private val session: TvSession,
    /** The TV's own keyboard from an earlier session, in case TVLink's is still active (crash, reboot). */
    private val rememberedPrevious: String?,
    private val onPrevious: (String) -> Unit,
) {
    private val _field = MutableStateFlow<TvTextField?>(null)

    /** The focused text field on the TV, or null. */
    val field: StateFlow<TvTextField?> = _field

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    private val writer = Executors.newSingleThreadExecutor { Thread(it, "tv-ime-writer") }

    /** The "APPS" request waiting for its answer (see [listApps]). */
    private class AppsRequest(val id: String) {
        val apps = Collections.synchronizedList(mutableListOf<TvApp>())
        val done = CountDownLatch(1)
        @Volatile var home: String? = null
        @Volatile var receiving = false
    }
    @Volatile private var appsRequest: AppsRequest? = null
    private var appsRequestCount = 0L
    private val pendingText = AtomicReference<String?>(null)
    private val closed = AtomicBoolean(false)
    @Volatile private var stream: AdbStream? = null
    @Volatile private var previousIme: String? = null
    private var focusCount = 0L

    /**
     * Installs/updates the IME on the TV and makes it the TV's keyboard (blocking), then keeps a
     * connection to it in the background. The system may only start the IME once something on the
     * TV takes focus, and may restart it later, so connecting is retried for the whole session.
     */
    fun start(imeApk: File) {
        // One shell round trip with native dumpsys only: `settings` and `ime` each boot a Java VM,
        // which costs an old TV a second or two apiece on every reconnect.
        val probe = session.exec("dumpsys package $PACKAGE | grep versionCode; dumpsys input_method | grep -e mCurMethodId -e mSelectedMethodId")
        val installed = Regex("versionCode=(\\d+)").find(probe)?.groupValues?.get(1)?.toIntOrNull()
        if (installed == null || installed < VERSION) {
            session.install(imeApk) { _, _ -> }?.let { error("安装失败：$it") }
        }
        // Android < 10 prints mCurMethodId, newer versions mSelectedMethodId.
        val current = Regex("(?:mCurMethodId|mSelectedMethodId)=(\\S+)").find(probe)?.groupValues?.get(1)?.takeIf { it != "null" }
            ?: session.exec("settings get secure default_input_method").trim() // dumpsys format not recognized
        previousIme = if (current.isNotEmpty() && current != "null" && current != IME_ID) current else rememberedPrevious
        previousIme?.let(onPrevious)
        if (current == IME_ID) {
            // Already the TV's keyboard. Selecting it again makes the TV rebind the IME, which on old
            // TVs briefly leaves the new instance unable to listen (and the phone unable to connect).
            Diag.i(TAG, "TVLink keyboard already active on the TV")
        } else {
            val result = session.exec("ime enable $IME_ID; ime set $IME_ID")
            Diag.i(TAG, "switched TV keyboard from $current: ${result.trim().replace('\n', ' ')}")
        }
        thread(name = "tv-ime-connector", isDaemon = true) { connectLoop() }
    }

    private fun connectLoop() {
        while (!closed.get()) {
            val s = try {
                session.open("localabstract:$SOCKET")
            } catch (e: Exception) {
                Thread.sleep(RETRY_MS)
                continue
            }
            if (closed.get()) {
                runCatching { s.close() }
                return
            }
            stream = s
            previousIme?.let { send("PREV $it") }
            _ready.value = true
            readLoop(s)
            if (!closed.get()) Thread.sleep(RETRY_MS)
        }
    }

    private fun readLoop(s: AdbStream) {
        try {
            while (true) {
                val line = s.source.readUtf8Line() ?: break
                val parts = line.split(' ')
                when (parts[0]) {
                    "FOCUS" -> _field.value = TvTextField(
                        id = ++focusCount,
                        inputType = parts.getOrNull(1)?.toIntOrNull() ?: 0,
                        imeOptions = parts.getOrNull(2)?.toIntOrNull() ?: 0,
                        text = parts.getOrNull(3)?.let { decode(it) }.orEmpty(),
                    )
                    "BLUR" -> _field.value = null
                    // Only lines between this request's APPS_BEGIN and APPS_END count: a late reply
                    // to a request that timed out is skipped.
                    "APPS_BEGIN" -> appsRequest?.let { it.receiving = it.id == parts.getOrNull(1) }
                    "APP" -> appsRequest?.takeIf { it.receiving }?.let { request ->
                        val pkg = parts.getOrNull(1) ?: return@let
                        request.apps += TvApp(
                            packageName = pkg,
                            label = parts.getOrNull(4)?.let { decode(it) }?.takeIf { it.isNotBlank() } ?: pkg,
                            system = parts.getOrNull(2) == "1",
                            enabled = parts.getOrNull(3) != "0",
                        )
                    }
                    "HOME" -> appsRequest?.takeIf { it.receiving }?.home = parts.getOrNull(1)
                    "APPS_END" -> appsRequest?.takeIf { it.receiving && it.id == parts.getOrNull(1) }?.done?.countDown()
                }
            }
        } catch (e: Exception) {
            Diag.d(TAG, "ime stream ended", e)
        }
        if (stream === s) {
            stream = null
            _ready.value = false
            _field.value = null
        }
    }

    /** Replaces the focused field's text. Rapid calls are coalesced; only the latest text is sent. */
    fun setText(text: String) {
        if (pendingText.getAndSet(text) != null) return // a send is already queued; it will pick this up
        queue {
            val latest = pendingText.getAndSet(null) ?: return@queue
            send("SET " + Base64.encodeToString(latest.toByteArray(), Base64.NO_WRAP))
        }
    }

    /**
     * Installed apps with their real labels and the default launcher, as the TV's own package
     * manager sees them (read by the TV-side IME); null if it is not connected.
     */
    fun listApps(timeoutMs: Long = 10_000): TvAppList? {
        if (!_ready.value) return null
        val request = synchronized(this) { AppsRequest((++appsRequestCount).toString()) }
        appsRequest = request
        try {
            queue { send("APPS ${request.id}") }
            if (!request.done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return null
            return TvAppList(request.apps.toList(), defaultHome = request.home, homeKnown = true)
        } catch (e: Exception) {
            return null
        } finally {
            if (appsRequest === request) appsRequest = null
        }
    }

    /** Runs the field's action (search / go / done), or presses Enter. */
    fun enter() = queue { send("ENTER") }

    /** Runs [block] on the writer; dropped once closed (the sheet may still send a last edit). */
    private fun queue(block: () -> Unit) {
        try {
            writer.execute(block)
        } catch (_: RejectedExecutionException) {
        }
    }

    @Synchronized
    private fun send(line: String) {
        val s = stream ?: return
        try {
            s.sink.writeUtf8(line).writeUtf8("\n").flush()
        } catch (e: Exception) {
            Diag.w(TAG, "ime send failed", e)
        }
    }

    /**
     * Stops reconnecting and, if [restoreKeyboard], gives the TV its own keyboard back (needs a live
     * connection; after a dropped connection the TV restores it by itself within 15 s).
     */
    fun close(restoreKeyboard: Boolean = true) {
        if (!closed.compareAndSet(false, true)) return
        writer.shutdown()
        runCatching { writer.awaitTermination(500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        if (restoreKeyboard) {
            send("BYE")
            previousIme?.let { runCatching { session.exec("ime set $it") } }
        }
        runCatching { stream?.close() }
        stream = null
        _ready.value = false
        _field.value = null
    }

    private fun decode(b64: String) = String(Base64.decode(b64, Base64.NO_WRAP))

    companion object {
        private const val TAG = "RemoteInput"
        const val PACKAGE = "dev.tvlink.ime"
        const val IME_ID = "dev.tvlink.ime/.RemoteInputService"
        /** Must match versionCode in ime/build.gradle.kts; a higher one makes TVLink update the TV. */
        const val VERSION = 6
        private const val SOCKET = "tvlink_ime"
        private const val RETRY_MS = 1_000L
    }
}
