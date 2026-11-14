package dev.tvlink.mirror

import dev.tvlink.Diag

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import kotlin.concurrent.thread

/**
 * Hardware H.264/H.265 decoder rendering straight to [surface].
 * Input is fed from the network thread; output buffers are released on a dedicated thread as
 * soon as they are ready, so frames are shown with no extra buffering.
 */
class VideoDecoder(mime: String, width: Int, height: Int, surface: Surface) {
    private val codec = MediaCodec.createDecoderByType(mime)
    @Volatile private var running = true
    private val output: Thread

    init {
        val format = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        codec.configure(format, surface, null, 0)
        codec.start()
        output = thread(name = "mirror-decoder-out", isDaemon = true) { drain() }
    }

    /** Blocks until an input buffer is free. Returns false once the decoder is closed. */
    fun queue(data: ByteArray, size: Int, ptsUs: Long, config: Boolean): Boolean {
        while (running) {
            val index = try {
                codec.dequeueInputBuffer(10_000)
            } catch (e: IllegalStateException) {
                return false
            }
            if (index < 0) continue
            val buffer = codec.getInputBuffer(index) ?: return false
            if (size > buffer.capacity()) {
                Diag.w(TAG, "packet of $size bytes exceeds input buffer ${buffer.capacity()}, dropped")
                codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
                return true
            }
            buffer.clear()
            buffer.put(data, 0, size)
            val flags = if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
            codec.queueInputBuffer(index, 0, size, ptsUs, flags)
            return true
        }
        return false
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (e: IllegalStateException) {
                break
            }
            if (index >= 0) codec.releaseOutputBuffer(index, true)
        }
    }

    fun close() {
        running = false
        output.join(500)
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private companion object {
        const val TAG = "VideoDecoder"
        const val MAX_INPUT_SIZE = 4 * 1024 * 1024
    }
}
