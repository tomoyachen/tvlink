package dev.tvlink.mirror

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * Shows the TV screen and turns finger touches into touches on the TV.
 * The view is laid out with the video's aspect ratio, so view coordinates scale linearly to video pixels.
 */
@SuppressLint("ViewConstructor")
class MirrorSurfaceView(
    context: Context,
    private val createMirror: () -> ScrcpyMirror,
) : SurfaceView(context), SurfaceHolder.Callback {

    private var mirror: ScrcpyMirror? = null
    var videoWidth = 0
    var videoHeight = 0

    init {
        holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        mirror = createMirror().also { it.start(holder.surface) }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // Must finish before the surface goes away, or the decoder renders into a dead surface.
        mirror?.stop()
        mirror = null
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val m = mirror ?: return false
        if (videoWidth == 0 || width == 0) return true
        val sx = videoWidth.toFloat() / width
        val sy = videoHeight.toFloat() / height
        fun send(action: Int, index: Int, pressure: Float) {
            m.touch(action, event.getPointerId(index).toLong(), event.getX(index) * sx, event.getY(index) * sy, pressure)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> send(MotionEvent.ACTION_DOWN, event.actionIndex, 1f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> send(MotionEvent.ACTION_UP, event.actionIndex, 0f)
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) send(MotionEvent.ACTION_MOVE, i, 1f)
            MotionEvent.ACTION_CANCEL -> for (i in 0 until event.pointerCount) send(MotionEvent.ACTION_UP, i, 0f)
        }
        return true
    }
}
