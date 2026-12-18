package app.pix.overlay

import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import android.widget.Toast
import android.graphics.BitmapFactory
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.WindowManager.LayoutParams

class TemplateOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var imageView: ImageView? = null
    private var params: LayoutParams? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разрешите отображение поверх других окон", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        val path = intent?.getStringExtra(EXTRA_IMAGE_PATH) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        showOverlay(path)
        return START_NOT_STICKY
    }

    private fun showOverlay(path: String) {
        removeOverlay()
        val bitmap = BitmapFactory.decodeFile(path) ?: run {
            Toast.makeText(this, "Не удалось открыть шаблон", Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        imageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            alpha = 0.48f
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnTouchListener(DragTouchListener { dx, dy ->
                params?.let {
                    it.x += dx
                    it.y += dy
                    windowManager?.updateViewLayout(this, it)
                }
            })
        }
        val width = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        val height = (resources.displayMetrics.heightPixels * 0.55f).toInt()
        params = LayoutParams(
            width,
            height,
            LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        windowManager?.addView(imageView, params)
    }

    private fun removeOverlay() {
        imageView?.let { view ->
            runCatching { windowManager?.removeView(view) }
        }
        imageView = null
        params = null
    }

    override fun onDestroy() {
        removeOverlay()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_IMAGE_PATH = "app.pix.extra.IMAGE_PATH"
    }

    private class DragTouchListener(
        private val onDrag: (Int, Int) -> Unit
    ) : android.view.View.OnTouchListener {
        private var lastX = 0f
        private var lastY = 0f

        override fun onTouch(view: android.view.View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.rawX
                    lastY = event.rawY
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - lastX).toInt()
                    val dy = (event.rawY - lastY).toInt()
                    lastX = event.rawX
                    lastY = event.rawY
                    onDrag(dx, dy)
                    return true
                }
            }
            return true
        }
    }
}
