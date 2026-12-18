package app.pix

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.pix.capture.ScreenCaptureService
import app.pix.model.BoardCalibration
import app.pix.model.BoardFrameAnalyzer
import app.pix.model.CalibrationPoint
import app.pix.model.PixelArt
import app.pix.model.PixelArtProcessor
import app.pix.overlay.TemplateOverlayService
import app.pix.ui.CalibrationPreviewView
import java.io.File
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {
    private var sourceBitmap: Bitmap? = null
    private var pixelArt: PixelArt? = null
    private var savedTemplate: File? = null
    private var capturedFrame: Bitmap? = null
    private var statusBarInsetPx = 0

    private lateinit var widthInput: EditText
    private lateinit var dimensionsLabel: TextView
    private lateinit var preview: ImageView
    private lateinit var capturePreview: CalibrationPreviewView
    private lateinit var captureStatus: TextView
    private lateinit var calibrationStatus: TextView
    private lateinit var saveCalibrationButton: Button
    private lateinit var saveBaselineButton: Button
    private lateinit var analyzeBoardButton: Button

    private val boardAnalyzer = BoardFrameAnalyzer()
    private var boardBaselineSaved = false
    private var receiverRegistered = false

    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) loadImage(uri)
    }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK || result.data == null) {
                captureStatus.text = "Захват экрана не разрешён"
                return@registerForActivityResult
            }
            val serviceIntent = Intent(this, ScreenCaptureService::class.java)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
            ContextCompat.startForegroundService(this, serviceIntent)
            captureStatus.text = "Захват разрешён. Переключитесь в Telegram: Pix получает кадры выбранного приложения и обновляет предпросмотр."
        }

    private val captureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ScreenCaptureService.ACTION_FRAME_AVAILABLE -> {
                    val path = intent.getStringExtra(ScreenCaptureService.EXTRA_FRAME_PATH)
                    if (path != null) loadCaptureFrame(path)
                }
                ScreenCaptureService.ACTION_CAPTURE_STOPPED -> {
                    captureStatus.text = "Захват экрана остановлен"
                }
                ScreenCaptureService.ACTION_CAPTURE_ERROR -> {
                    captureStatus.text = "Ошибка захвата: " +
                        (intent.getStringExtra(ScreenCaptureService.EXTRA_ERROR_MESSAGE) ?: "неизвестная ошибка")
                }
                ScreenCaptureService.ACTION_CAPTURE_VISIBILITY -> {
                    val visible = intent.getBooleanExtra(ScreenCaptureService.EXTRA_CONTENT_VISIBLE, false)
                    if (visible) {
                        captureStatus.text = "Окно Telegram видно. Предпросмотр обновляется."
                    } else {
                        captureStatus.text = "Telegram скрыт. Последний корректный кадр сохранён."
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        buildScreen()
        loadLatestCaptureFrame()
        restoreCalibrationSummary()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(ScreenCaptureService.ACTION_FRAME_AVAILABLE)
            addAction(ScreenCaptureService.ACTION_CAPTURE_STOPPED)
            addAction(ScreenCaptureService.ACTION_CAPTURE_ERROR)
            addAction(ScreenCaptureService.ACTION_CAPTURE_VISIBILITY)
        }
        ContextCompat.registerReceiver(
            this,
            captureReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    override fun onResume() {
        super.onResume()
        loadLatestCaptureFrame()
    }

    override fun onStop() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(captureReceiver) }
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setBackgroundColor(android.graphics.Color.rgb(14, 16, 34))
        }
        applySystemBarInsets(root)

        val scroll = ScrollView(this).apply {
            clipToPadding = false
            addView(root)
        }

        root.addView(TextView(this).apply {
            text = "PIXEL ART COMPANION"
            textSize = 23f
            setTextColor(android.graphics.Color.WHITE)
        }, matchWrap())

        root.addView(TextView(this).apply {
            text = "Подготовка пиксель-арта и совмещение шаблона с картой Pixel Battle."
            textSize = 14f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 8, bottom = 16))

        root.addView(sectionTitle("1. Шаблон"))
        root.addView(actionButton("Выбрать изображение") {
            imagePicker.launch("image/*")
        })

        widthInput = EditText(this).apply {
            hint = "Ширина в пикселях (например, 64)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("64")
            setTextColor(android.graphics.Color.WHITE)
            setHintTextColor(0xFF9CA3AF.toInt())
        }
        root.addView(widthInput, marginParams(top = 12))

        dimensionsLabel = TextView(this).apply {
            text = "Изображение ещё не выбрано"
            textSize = 14f
            setTextColor(0xFFFACC15.toInt())
        }
        root.addView(dimensionsLabel, marginParams(top = 8))

        root.addView(actionButton("Преобразовать в палитру Pixel Battle") {
            convertImage()
        }, marginParams(top = 12))

        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF202438.toInt())
        }
        root.addView(preview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(240)
        ).apply { topMargin = dp(12) })

        root.addView(actionButton("Показать шаблон поверх Telegram") {
            showOverlay()
        }, marginParams(top = 12))
        root.addView(actionButton("Скрыть шаблон") {
            stopService(Intent(this, TemplateOverlayService::class.java))
        }, marginParams(top = 6))

        root.addView(sectionTitle("2. Захват экрана Telegram"), marginParams(top = 24))
        root.addView(TextView(this).apply {
            text = "Запустите захват и в системном окне выберите приложение Telegram, а не весь экран. Так полупрозрачный шаблон Pix не попадёт в снимок и не исказит распознавание."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 10))

        root.addView(actionButton("Начать захват экрана") { startScreenCapture() })
        root.addView(actionButton("Остановить захват") { stopScreenCapture() }, marginParams(top = 6))

        captureStatus = TextView(this).apply {
            text = "Захват не запущен"
            textSize = 13f
            setTextColor(0xFFFACC15.toInt())
        }
        root.addView(captureStatus, marginParams(top = 8))

        root.addView(sectionTitle("3. Калибровка карты"), marginParams(top = 20))
        root.addView(TextView(this).apply {
            text = "На снимке коснитесь центра первой ячейки шаблона (верхний левый угол), затем центра последней ячейки (нижний правый угол). Перед этим совместите шаблон с игровой сеткой. Используйте жест щипка для увеличения и перетаскивание для точной установки отметок."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 8))

        calibrationStatus = TextView(this).apply {
            text = "Ожидается снимок Telegram. После его появления выберите две точки."
            textSize = 13f
            setTextColor(0xFFFACC15.toInt())
        }
        root.addView(calibrationStatus, marginParams(bottom = 8))

        capturePreview = CalibrationPreviewView(this)
        root.addView(capturePreview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(340)
        ))

        capturePreview.setOnCalibrationPoint { number, point ->
            calibrationStatus.text = if (number == 1) {
                "Точка 1 установлена: (%.1f, %.1f). Теперь выберите нижнюю правую ячейку.".format(point.x, point.y)
            } else {
                "Обе точки выбраны. Сохраните калибровку."
            }
            saveCalibrationButton.isEnabled = capturePreview.getCalibrationPoints() != null
        }

        saveCalibrationButton = actionButton("Сохранить калибровку") {
            saveCalibration()
        }.apply { isEnabled = false }
        root.addView(saveCalibrationButton, marginParams(top = 10))

        root.addView(actionButton("Сбросить точки") {
            capturePreview.clearPoints()
            saveCalibrationButton.isEnabled = false
            calibrationStatus.text = "Точки сброшены. Выберите верхнюю левую и нижнюю правую ячейки."
        }, marginParams(top = 6))

        root.addView(sectionTitle("4. Проверка цветов"), marginParams(top = 20))
        root.addView(TextView(this).apply {
            text = "Сначала сохраните чистый кадр: игровая палитра должна быть закрыта, выбранной ячейки быть не должно. При анализе Pix отслеживает общее затемнение карты и не заменяет сохранённый цвет затемнённой ячейки."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 8))

        saveBaselineButton = actionButton("Запомнить чистую карту") {
            saveCleanBaseline()
        }.apply { isEnabled = false }
        root.addView(saveBaselineButton)

        analyzeBoardButton = actionButton("Проверить цвета на текущем кадре") {
            analyzeCurrentFrame()
        }.apply { isEnabled = false }
        root.addView(analyzeBoardButton, marginParams(top = 6))

        setContentView(scroll)
    }

    private fun applySystemBarInsets(view: View) {
        val baseLeft = dp(20)
        val baseTop = dp(20)
        val baseRight = dp(20)
        val baseBottom = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            statusBarInsetPx = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            target.updatePadding(
                left = baseLeft + bars.left,
                top = baseTop + bars.top,
                right = baseRight + bars.right,
                bottom = baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun startScreenCapture() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        } else {
            manager.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(captureIntent)
    }

    private fun stopScreenCapture() {
        startService(
            Intent(this, ScreenCaptureService::class.java)
                .setAction(ScreenCaptureService.ACTION_STOP)
        )
        captureStatus.text = "Остановка захвата…"
    }

    private fun loadLatestCaptureFrame() {
        val frame = File(cacheDir, ScreenCaptureService.LAST_FRAME_FILE_NAME)
        if (frame.exists()) loadCaptureFrame(frame.absolutePath)
    }

    private fun loadCaptureFrame(path: String) {
        val bitmap = BitmapFactory.decodeFile(path) ?: return
        val oldFrame = capturedFrame
        val dimensionsChanged = oldFrame != null &&
            (oldFrame.width != bitmap.width || oldFrame.height != bitmap.height)
        oldFrame?.takeIf { it !== bitmap }?.recycle()
        capturedFrame = bitmap
        if (dimensionsChanged) {
            boardAnalyzer.clear()
            boardBaselineSaved = false
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().clear().apply()
        }
        capturePreview.setFrame(bitmap)
        captureStatus.text = "Получен кадр Telegram: ${bitmap.width} × ${bitmap.height}"
        if (capturePreview.getCalibrationPoints() == null) {
            calibrationStatus.text = if (dimensionsChanged) {
                "Размер окна изменился. Выполните калибровку заново."
            } else {
                "Получен кадр. Совместите шаблон с картой и выберите две крайние ячейки."
            }
        }
        val hasCalibration = loadCalibration(withScreenOffset = false) != null
        saveCalibrationButton.isEnabled = capturePreview.getCalibrationPoints() != null
        saveBaselineButton.isEnabled = hasCalibration
        analyzeBoardButton.isEnabled = hasCalibration && boardBaselineSaved
    }

    private fun loadImage(uri: Uri) {
        try {
            val bitmap = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it)
            } ?: error("Не удалось прочитать изображение")
            sourceBitmap = bitmap
            pixelArt = null
            savedTemplate = null
            preview.setImageBitmap(bitmap)
            dimensionsLabel.text = "Исходный размер: ${bitmap.width} × ${bitmap.height}"
            Toast.makeText(this, "Изображение загружено", Toast.LENGTH_SHORT).show()
        } catch (error: Exception) {
            Toast.makeText(this, error.message ?: "Ошибка загрузки", Toast.LENGTH_LONG).show()
        }
    }

    private fun convertImage() {
        val source = sourceBitmap ?: run {
            Toast.makeText(this, "Сначала выберите изображение", Toast.LENGTH_SHORT).show()
            return
        }
        val width = widthInput.text.toString().toIntOrNull()
        if (width == null || width !in 2..512) {
            widthInput.error = "Введите число от 2 до 512"
            return
        }
        try {
            val converted = PixelArtProcessor.convert(source, width)
            pixelArt = converted
            preview.setImageBitmap(converted.bitmap)
            dimensionsLabel.text = "Сетка: ${converted.width} × ${converted.height} • пропорции сохранены"
            val file = File(filesDir, "pixel-template.png")
            FileOutputStream(file).use { converted.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            savedTemplate = file
            saveCalibrationButton.isEnabled = capturePreview.getCalibrationPoints() != null
        } catch (error: Exception) {
            Toast.makeText(this, error.message ?: "Ошибка преобразования", Toast.LENGTH_LONG).show()
        }
    }

    private fun showOverlay() {
        val file = savedTemplate ?: run {
            Toast.makeText(this, "Сначала преобразуйте изображение", Toast.LENGTH_SHORT).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            Toast.makeText(this, "Разрешите Pix отображаться поверх других приложений, затем нажмите кнопку ещё раз", Toast.LENGTH_LONG).show()
            return
        }
        startForegroundService(Intent(this, TemplateOverlayService::class.java)
            .putExtra(TemplateOverlayService.EXTRA_IMAGE_PATH, file.absolutePath))
    }

    private fun saveCalibration() {
        val template = pixelArt ?: run {
            Toast.makeText(this, "Сначала преобразуйте изображение в пиксельную сетку", Toast.LENGTH_SHORT).show()
            return
        }
        val points = capturePreview.getCalibrationPoints() ?: run {
            Toast.makeText(this, "Нужно выбрать обе точки", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val calibration = BoardCalibration(
                templateWidth = template.width,
                templateHeight = template.height,
                firstCellCenter = CalibrationPoint(points.first.x, points.first.y),
                lastCellCenter = CalibrationPoint(points.second.x, points.second.y)
            )
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putInt(KEY_WIDTH, calibration.templateWidth)
                .putInt(KEY_HEIGHT, calibration.templateHeight)
                .putFloat(KEY_X1, calibration.firstCellCenter.x)
                .putFloat(KEY_Y1, calibration.firstCellCenter.y)
                .putFloat(KEY_X2, calibration.lastCellCenter.x)
                .putFloat(KEY_Y2, calibration.lastCellCenter.y)
                .putFloat(KEY_STATUS_OFFSET_Y, statusBarInsetPx.toFloat())
                .apply()

            boardAnalyzer.clear()
            boardBaselineSaved = false
            saveBaselineButton.isEnabled = capturedFrame != null
            analyzeBoardButton.isEnabled = capturedFrame != null
            calibrationStatus.text = "Калибровка сохранена. Шаг сетки: %.2f × %.2f px. Смещение системной панели: %d px."
                .format(calibration.stepX, calibration.stepY, statusBarInsetPx)
        } catch (error: Exception) {
            calibrationStatus.text = error.message ?: "Не удалось сохранить калибровку"
        }
    }

    private fun loadCalibration(withScreenOffset: Boolean): BoardCalibration? {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val width = prefs.getInt(KEY_WIDTH, 0)
        val height = prefs.getInt(KEY_HEIGHT, 0)
        if (width < 2 || height < 2) return null
        val offsetY = if (withScreenOffset) prefs.getFloat(KEY_STATUS_OFFSET_Y, 0f) else 0f
        return runCatching {
            BoardCalibration(
                templateWidth = width,
                templateHeight = height,
                firstCellCenter = CalibrationPoint(
                    prefs.getFloat(KEY_X1, 0f),
                    prefs.getFloat(KEY_Y1, 0f)
                ),
                lastCellCenter = CalibrationPoint(
                    prefs.getFloat(KEY_X2, 0f),
                    prefs.getFloat(KEY_Y2, 0f)
                ),
                contentOffsetY = offsetY
            )
        }.getOrNull()
    }

    private fun saveCleanBaseline() {
        val frame = capturedFrame ?: run {
            Toast.makeText(this, "Сначала получите кадр Telegram", Toast.LENGTH_SHORT).show()
            return
        }
        val calibration = loadCalibration(withScreenOffset = false) ?: run {
            Toast.makeText(this, "Сначала сохраните калибровку", Toast.LENGTH_SHORT).show()
            return
        }
        if (boardAnalyzer.saveCleanReference(frame, calibration)) {
            boardBaselineSaved = true
            analyzeBoardButton.isEnabled = true
            calibrationStatus.text = "Чистый кадр сохранён. Теперь можно проверять кадры; откройте палитру для проверки распознавания затемнения."
        } else {
            calibrationStatus.text = "Область калибровки выходит за границы кадра. Проверьте выбранные точки."
        }
    }

    private fun analyzeCurrentFrame() {
        val frame = capturedFrame ?: return
        val calibration = loadCalibration(withScreenOffset = false) ?: return
        val result = boardAnalyzer.analyze(frame, calibration) ?: run {
            calibrationStatus.text = "Калибровка выходит за границы кадра"
            return
        }
        calibrationStatus.text = when (result.visualState) {
            app.pix.model.BoardVisualState.PALETTE_OPEN ->
                "Обнаружено общее затемнение: вероятно, открыта палитра. Цвета кадра проигнорированы."
            else ->
                "Распознано: ${result.knownCount} ячеек; неизвестно: ${result.unknownCount}; затемнённых выбранных ячеек: ${result.dimmedCellCount}."
        }
    }

    private fun restoreCalibrationSummary() {
        val calibration = loadCalibration(withScreenOffset = false) ?: return
        calibrationStatus.text = "Сохранённая калибровка: шаг %.2f × %.2f px. Получите новый кадр и проверьте совмещение."
            .format(calibration.stepX, calibration.stepY)
        saveBaselineButton.isEnabled = capturedFrame != null
        analyzeBoardButton.isEnabled = capturedFrame != null && boardBaselineSaved
    }

    private fun sectionTitle(title: String): TextView =
        TextView(this).apply {
            text = title
            textSize = 17f
            setTextColor(0xFFFACC15.toInt())
        }

    private fun actionButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun marginParams(top: Int = 0, bottom: Int = 0) =
        matchWrap().apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    companion object {
        private const val PREFS_NAME = "pix_board_calibration"
        private const val KEY_WIDTH = "template_width"
        private const val KEY_HEIGHT = "template_height"
        private const val KEY_X1 = "first_x"
        private const val KEY_Y1 = "first_y"
        private const val KEY_X2 = "last_x"
        private const val KEY_Y2 = "last_y"
        private const val KEY_STATUS_OFFSET_Y = "status_offset_y"
    }
}
