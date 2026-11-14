package dev.tvlink.mirror

import dev.tvlink.Diag

import android.view.Surface
import dadb.AdbStream
import dev.tvlink.TvSession
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random

data class MirrorQuality(val label: String, val maxSize: Int, val bitRate: Int, val maxFps: Int) {
    companion object {
        val ALL = listOf(
            MirrorQuality("流畅", 960, 2_000_000, 30),
            MirrorQuality("标准", 1280, 4_000_000, 60),
            MirrorQuality("高清", 1920, 8_000_000, 60),
        )
        val DEFAULT = ALL[1]
    }
}

/**
 * Client for the scrcpy server (assets/scrcpy-server.jar, v[SERVER_VERSION]).
 * Protocol (forward tunnel, no audio): the TV listens on localabstract:scrcpy_<scid>; we open the
 * video socket, then the control socket. See doc/develop.md "Protocol" in the scrcpy repo at that tag.
 */
class ScrcpyMirror(
    private val session: TvSession,
    private val serverJar: File,
    private val quality: MirrorQuality,
    private val listener: Listener,
) {
    interface Listener {
        /** The TV's capture size; touch coordinates must be in this space. Called again on rotation. */
        fun onVideoSize(width: Int, height: Int)
        fun onFailed(message: String)
    }

    private val stopped = AtomicBoolean(false)
    private val controlWriter = Executors.newSingleThreadExecutor { Thread(it, "mirror-control") }
    private val serverLog = ArrayDeque<String>()

    @Volatile private var server: AdbStream? = null
    @Volatile private var video: AdbStream? = null
    @Volatile private var control: AdbStream? = null
    @Volatile private var decoder: VideoDecoder? = null
    @Volatile private var videoWidth = 0
    @Volatile private var videoHeight = 0

    fun start(surface: Surface) {
        thread(name = "mirror-video", isDaemon = true) {
            try {
                run(surface)
            } catch (e: Exception) {
                if (!stopped.get()) {
                    Diag.w(TAG, "mirroring failed", e)
                    listener.onFailed(explain(e))
                }
            } finally {
                stop()
            }
        }
    }

    private fun run(surface: Surface) {
        session.push(serverJar, REMOTE_JAR)
        val scid = Random.nextInt(0, Int.MAX_VALUE)
        val socket = "localabstract:scrcpy_%08x".format(scid)
        val args = listOf(
            "scid=%08x".format(scid),
            "log_level=info",
            "tunnel_forward=true",
            "audio=false",
            "control=true",
            "video_codec=h264",
            "max_size=${quality.maxSize}",
            "video_bit_rate=${quality.bitRate}",
            "max_fps=${quality.maxFps}",
            "clipboard_autosync=false",
        ).joinToString(" ")
        val serverStream = session.open("shell:CLASSPATH=$REMOTE_JAR app_process / com.genymobile.scrcpy.Server $SERVER_VERSION $args")
        server = serverStream
        thread(name = "mirror-server-log", isDaemon = true) { readServerLog(serverStream) }

        val videoStream = connectWithRetry(socket)
        video = videoStream
        val source = videoStream.source
        check(source.readByte().toInt() == 0) { "unexpected dummy byte" }
        val controlStream = session.open(socket)
        control = controlStream
        // Device messages (clipboard etc.) are unused, but must be read so adb flow control never stalls.
        thread(name = "mirror-control-drain", isDaemon = true) {
            val sink = ByteArray(4096)
            runCatching { while (!stopped.get() && controlStream.source.read(sink) >= 0) Unit }
        }

        source.skip(DEVICE_NAME_LENGTH.toLong())
        val codecId = source.readInt()
        val mime = when (codecId) {
            CODEC_H264 -> "video/avc"
            CODEC_H265 -> "video/hevc"
            0 -> error("电视端无法获取画面")
            1 -> error("电视端画面配置出错")
            else -> error("unsupported codec 0x%08x".format(codecId))
        }

        var packet = ByteArray(512 * 1024)
        while (!stopped.get()) {
            val head = source.readLong()
            if (head and FLAG_SESSION != 0L) {
                val width = head.toInt() // low 32 bits of the first 8 bytes
                val height = source.readInt()
                decoder?.close()
                decoder = VideoDecoder(mime, width, height, surface)
                videoWidth = width
                videoHeight = height
                listener.onVideoSize(width, height)
                continue
            }
            val size = source.readInt()
            if (size > packet.size) packet = ByteArray(size)
            source.readFully(packet, size)
            val config = head and FLAG_CONFIG != 0L
            val pts = if (config) 0L else head and PTS_MASK
            val current = decoder ?: continue
            if (!current.queue(packet, size, pts, config)) break
        }
    }

    private fun okio.BufferedSource.readFully(target: ByteArray, size: Int) {
        var offset = 0
        while (offset < size) {
            val n = read(target, offset, size - offset)
            if (n < 0) throw java.io.EOFException()
            offset += n
        }
    }

    /** The server needs a moment to start listening; the stream open fails until it does. */
    private fun connectWithRetry(socket: String): AdbStream {
        val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
        var last: Exception? = null
        while (System.currentTimeMillis() < deadline && !stopped.get()) {
            try {
                return session.open(socket)
            } catch (e: Exception) {
                last = e
                Thread.sleep(100)
            }
        }
        error(serverError() ?: "启动超时${last?.let { "（${it.message}）" }.orEmpty()}")
    }

    private fun readServerLog(stream: AdbStream) {
        try {
            while (true) {
                val line = stream.source.readUtf8Line() ?: break
                Diag.i(TAG, "server: $line")
                synchronized(serverLog) {
                    serverLog.addLast(line)
                    if (serverLog.size > 20) serverLog.removeFirst()
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun serverError(): String? = synchronized(serverLog) {
        serverLog.lastOrNull { "ERROR" in it || "Exception" in it }
    }

    /**
     * Sends one touch pointer change. [x]/[y] are in video pixels.
     * [action] is MotionEvent.ACTION_DOWN / ACTION_UP / ACTION_MOVE for this pointer; the server turns
     * a second finger's DOWN/UP into POINTER_DOWN/POINTER_UP itself.
     */
    fun touch(action: Int, pointerId: Long, x: Float, y: Float, pressure: Float) {
        val w = videoWidth
        val h = videoHeight
        if (w == 0 || h == 0 || stopped.get()) return
        val message = ByteBuffer.allocate(TOUCH_MESSAGE_SIZE).apply {
            put(TYPE_INJECT_TOUCH_EVENT)
            put(action.toByte())
            putLong(pointerId)
            putInt(x.toInt().coerceIn(0, w - 1))
            putInt(y.toInt().coerceIn(0, h - 1))
            putShort(w.toShort())
            putShort(h.toShort())
            putShort(toU16FixedPoint(pressure))
            putInt(0) // action button
            putInt(0) // buttons
        }.array()
        try {
            controlWriter.execute {
                val stream = control ?: return@execute
                try {
                    stream.sink.write(message).flush()
                } catch (e: Exception) {
                    Diag.w(TAG, "control write failed", e)
                }
            }
        } catch (_: RejectedExecutionException) {
            // stop() ran between the check above and here; the touch has nowhere to go.
        }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        controlWriter.shutdownNow()
        // Closing the sockets makes the server exit and clean up on the TV.
        listOf(control, video, server).forEach { runCatching { it?.close() } }
        decoder?.close()
        decoder = null
    }

    private fun explain(e: Exception): String {
        val log = serverError()
        return when {
            log != null -> "启动失败：$log"
            e is java.io.EOFException -> "电视已断开"
            else -> "连接失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun toU16FixedPoint(value: Float): Short {
        val clamped = value.coerceIn(0f, 1f)
        return if (clamped >= 1f) 0xFFFF.toShort() else (clamped * 0x10000).toInt().toShort()
    }

    companion object {
        const val SERVER_VERSION = "5.0.1"
        private const val TAG = "ScrcpyMirror"
        private const val REMOTE_JAR = "/data/local/tmp/tvlink-scrcpy-server.jar"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val DEVICE_NAME_LENGTH = 64
        private const val CODEC_H264 = 0x68323634
        private const val CODEC_H265 = 0x68323635
        private const val FLAG_SESSION = 1L shl 63
        private const val FLAG_CONFIG = 1L shl 62
        private const val PTS_MASK = (1L shl 61) - 1
        private const val TYPE_INJECT_TOUCH_EVENT: Byte = 2
        private const val TOUCH_MESSAGE_SIZE = 32
    }
}
