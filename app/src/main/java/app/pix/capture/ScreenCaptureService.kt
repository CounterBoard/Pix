package app.pix.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

/**
 * Captures only the user-selected app when the Android share picker is used.
 * Ask the user to select Telegram, not the entire display, so Pix's own overlay
 * is excluded from the captured pixels.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var lastFrameAt = 0L
    @Volatile private var capturedContentVisible = true
    private var captureWidth = 0
    private var captureHeight = 0
    private var densityDpi = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == 0 || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startCaptureForeground()
        startProjection(resultCode, resultData)
        return START_NOT_STICKY
    }

    private fun startCaptureForeground() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Захват экрана Pix", NotificationManager.IMPORTANCE_LOW)
                .apply {
                    description = "Захватывает окно Telegram для калибровки игровой карты"
                    setShowBadge(false)
                }
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Pix: захват экрана активен")
            .setContentText("Выберите окно Telegram в системном окне захвата. Нажмите «Остановить», чтобы завершить.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startProjection(resultCode: Int, resultData: Intent) {
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val activeProjection = manager.getMediaProjection(resultCode, resultData)
                ?: error("Android не предоставил MediaProjection после подтверждения")
            projection = activeProjection

            workerThread = HandlerThread("PixScreenCapture").also { it.start() }
            workerHandler = Handler(workerThread!!.looper)

            val windowManager = getSystemService(WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = windowManager.maximumWindowMetrics.bounds
                captureWidth = bounds.width().coerceAtLeast(1)
                captureHeight = bounds.height().coerceAtLeast(1)
            } else {
                @Suppress("DEPRECATION")
                val metrics = DisplayMetrics().also { windowManager.defaultDisplay.getRealMetrics(it) }
                captureWidth = metrics.widthPixels.coerceAtLeast(1)
                captureHeight = metrics.heightPixels.coerceAtLeast(1)
            }
            densityDpi = resources.configuration.densityDpi

            projectionCallback = object : MediaProjection.Callback() {
                override fun onStop() {
                    sendBroadcast(Intent(ACTION_CAPTURE_STOPPED).setPackage(packageName))
                    stopSelf()
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    capturedContentVisible = isVisible
                    sendBroadcast(
                        Intent(ACTION_CAPTURE_VISIBILITY)
                            .setPackage(packageName)
                            .putExtra(EXTRA_CONTENT_VISIBLE, isVisible)
                    )
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (width > 0 && height > 0 &&
                        (width != captureWidth || height != captureHeight)
                    ) {
                        resizeCapture(width, height)
                    }
                }
            }
            activeProjection.registerCallback(projectionCallback!!, workerHandler)

            imageReader = createImageReader(captureWidth, captureHeight)
            virtualDisplay = activeProjection.createVirtualDisplay(
                "Pix-Telegram-Capture",
                captureWidth,
                captureHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader!!.surface,
                null,
                workerHandler
            )
        } catch (error: Exception) {
            sendBroadcast(
                Intent(ACTION_CAPTURE_ERROR)
                    .setPackage(packageName)
                    .putExtra(EXTRA_ERROR_MESSAGE, error.message ?: "Не удалось запустить захват экрана")
            )
            stopSelf()
        }
    }

    private fun createImageReader(width: Int, height: Int): ImageReader {
        return ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).also { reader ->
            reader.setOnImageAvailableListener({ source ->
                val now = SystemClock.elapsedRealtime()
                val image = try {
                    source.acquireLatestImage()
                } catch (_: IllegalStateException) {
                    null
                } ?: return@setOnImageAvailableListener

                image.use {
                    // Keep the last good Telegram frame while the selected app is hidden.
                    if (!capturedContentVisible) return@use
                    // Ignore intermediate frames to avoid unnecessary image processing and writes.
                    if (now - lastFrameAt < FRAME_INTERVAL_MS) return@use
                    lastFrameAt = now
                    processFrame(it)
                }
            }, workerHandler)
        }
    }

    private fun resizeCapture(width: Int, height: Int) {
        val nextReader = createImageReader(width, height)
        val oldReader = imageReader
        try {
            virtualDisplay?.resize(width, height, densityDpi)
            virtualDisplay?.setSurface(nextReader.surface)
            imageReader = nextReader
            captureWidth = width
            captureHeight = height
            oldReader?.close()
        } catch (error: Exception) {
            nextReader.close()
            sendBroadcast(
                Intent(ACTION_CAPTURE_ERROR)
                    .setPackage(packageName)
                    .putExtra(EXTRA_ERROR_MESSAGE, error.message ?: "Не удалось изменить размер захвата")
            )
        }
    }

    private fun processFrame(image: Image) {
        val plane = image.planes.firstOrNull() ?: return
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride < 4 || rowStride < image.width * pixelStride) return

        val bytes = buffer.duplicate()
        val pixels = IntArray(image.width * image.height)
        for (y in 0 until image.height) {
            val rowStart = y * rowStride
            for (x in 0 until image.width) {
                val index = rowStart + x * pixelStride
                val red = bytes.get(index).toInt() and 0xFF
                val green = bytes.get(index + 1).toInt() and 0xFF
                val blue = bytes.get(index + 2).toInt() and 0xFF
                val alpha = bytes.get(index + 3).toInt() and 0xFF
                pixels[y * image.width + x] = android.graphics.Color.argb(alpha, red, green, blue)
            }
        }

        val bitmap = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, image.width, 0, 0, image.width, image.height)

        val target = File(cacheDir, LAST_FRAME_FILE_NAME)
        val temporary = File(cacheDir, "$LAST_FRAME_FILE_NAME.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)
                output.flush()
                output.fd.sync()
            }
            if (target.exists()) target.delete()
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
            sendBroadcast(
                Intent(ACTION_FRAME_AVAILABLE)
                    .setPackage(packageName)
                    .putExtra(EXTRA_FRAME_PATH, target.absolutePath)
                    .putExtra(EXTRA_FRAME_WIDTH, image.width)
                    .putExtra(EXTRA_FRAME_HEIGHT, image.height)
            )
        } catch (_: Exception) {
            // A failed preview save does not terminate the user-authorized capture session.
        } finally {
            bitmap.recycle()
            temporary.delete()
        }
    }

    override fun onDestroy() {
        runCatching { projection?.unregisterCallback(projectionCallback!!) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.stop() }
        workerThread?.quitSafely()
        projection = null
        virtualDisplay = null
        imageReader = null
        workerHandler = null
        workerThread = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_FRAME_AVAILABLE = "app.pix.capture.FRAME_AVAILABLE"
        const val ACTION_CAPTURE_STOPPED = "app.pix.capture.CAPTURE_STOPPED"
        const val ACTION_CAPTURE_ERROR = "app.pix.capture.CAPTURE_ERROR"
        const val ACTION_CAPTURE_VISIBILITY = "app.pix.capture.CAPTURE_VISIBILITY"
        const val ACTION_STOP = "app.pix.capture.STOP"

        const val EXTRA_RESULT_CODE = "app.pix.capture.RESULT_CODE"
        const val EXTRA_RESULT_DATA = "app.pix.capture.RESULT_DATA"
        const val EXTRA_FRAME_PATH = "app.pix.capture.FRAME_PATH"
        const val EXTRA_FRAME_WIDTH = "app.pix.capture.FRAME_WIDTH"
        const val EXTRA_FRAME_HEIGHT = "app.pix.capture.FRAME_HEIGHT"
        const val EXTRA_ERROR_MESSAGE = "app.pix.capture.ERROR_MESSAGE"
        const val EXTRA_CONTENT_VISIBLE = "app.pix.capture.CONTENT_VISIBLE"

        private const val CHANNEL_ID = "pix_screen_capture"
        private const val NOTIFICATION_ID = 1602
        const val LAST_FRAME_FILE_NAME = "pix-latest-telegram-frame.jpg"
        private const val FRAME_INTERVAL_MS = 500L
    }
}
