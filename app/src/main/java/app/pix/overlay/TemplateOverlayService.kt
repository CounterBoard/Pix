package app.pix.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast

class TemplateOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var imageView: ImageView? = null
    private var gripView: TextView? = null
    private var imageParams: WindowManager.LayoutParams? = null
    private var gripParams: WindowManager.LayoutParams? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Разрешите отображение поверх других окон", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        startOverlayForeground()

        val path = intent?.getStringExtra(EXTRA_IMAGE_PATH) ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        showOverlay(path)
        return START_NOT_STICKY
    }

    private fun startOverlayForeground() {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Плавающий шаблон Pix",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Показывает шаблон пиксель-арта поверх Telegram"
                    setShowBadge(false)
                }
            )
        }

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Pix: шаблон активен")
            .setContentText("Переместите шаблон за маркер. Нажатия по карте проходят сквозь него.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showOverlay(path: String) {
        removeOverlay()
        val bitmap = BitmapFactory.decodeFile(path) ?: run {
            Toast.makeText(this, "Не удалось открыть шаблон", Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }

        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = manager

        val displayWidth = resources.displayMetrics.widthPixels
        val displayHeight = resources.displayMetrics.heightPixels
        val width = (displayWidth * 0.72f).toInt().coerceAtLeast(dp(120))
        val height = (displayHeight * 0.55f).toInt().coerceAtLeast(dp(120))

        val image = ImageView(this).apply {
            setImageBitmap(bitmap)
            alpha = 0.48f
            scaleType = ImageView.ScaleType.FIT_CENTER
            // The image itself must never intercept taps intended for the game board.
        }
        val imageWindow = WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val grip = TextView(this).apply {
            text = "↔"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = GradientDrawable().apply {
                setColor(0xDD0E1022.toInt())
                setStroke(dp(2), 0xFFFACC15.toInt())
                cornerRadius = dp(8).toFloat()
            }
            contentDescription = "Переместить шаблон Pix"
            setOnTouchListener(GripTouchListener { dx, dy ->
                moveOverlay(dx, dy)
            })
        }
        val gripWindow = WindowManager.LayoutParams(
            dp(48),
            dp(48),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            x = -width / 2 + dp(6)
            y = -height / 2 + dp(6)
        }

        try {
            manager.addView(image, imageWindow)
            manager.addView(grip, gripWindow)
            imageView = image
            gripView = grip
            imageParams = imageWindow
            gripParams = gripWindow
        } catch (error: Exception) {
            runCatching { manager.removeView(image) }
            runCatching { manager.removeView(grip) }
            Toast.makeText(this, "Не удалось показать шаблон: ${error.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun moveOverlay(dx: Int, dy: Int) {
        imageParams?.let { params ->
            params.x += dx
            params.y += dy
            imageView?.let { view ->
                runCatching { windowManager?.updateViewLayout(view, params) }
            }
        }
        gripParams?.let { params ->
            params.x += dx
            params.y += dy
            gripView?.let { view ->
                runCatching { windowManager?.updateViewLayout(view, params) }
            }
        }
    }

    private fun removeOverlay() {
        imageView?.let { view -> runCatching { windowManager?.removeView(view) } }
        gripView?.let { view -> runCatching { windowManager?.removeView(view) } }
        imageView = null
        gripView = null
        imageParams = null
        gripParams = null
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        removeOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_IMAGE_PATH = "app.pix.extra.IMAGE_PATH"
        private const val CHANNEL_ID = "pix_template_overlay"
        private const val NOTIFICATION_ID = 1601
    }

    private class GripTouchListener(
        private val onDrag: (Int, Int) -> Unit
    ) : View.OnTouchListener {
        private var lastX = 0f
        private var lastY = 0f

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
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
                    if (dx != 0 || dy != 0) onDrag(dx, dy)
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> return true
            }
            return true
        }
    }
}
