package app.pix

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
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
import android.text.Editable
import android.text.TextWatcher
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.pix.automation.InterfaceLayoutProfile
import app.pix.automation.PixAccessibilityService
import app.pix.model.PixelArt
import app.pix.model.PixelArtProcessor
import app.pix.model.PixelDrawOrderStore
import app.pix.overlay.TemplateOverlayService
import java.io.File
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {
    private var sourceBitmap: Bitmap? = null
    private var pixelArt: PixelArt? = null
    private var savedTemplate: File? = null
    private lateinit var gridWidthInput: EditText
    private lateinit var dimensionsLabel: TextView
    private lateinit var accessibilityStatus: TextView
    private lateinit var preview: ImageView
    private lateinit var prepareButton: Button
    private lateinit var overlayButton: Button
    private lateinit var interfaceSetupButton: Button
    private lateinit var manualLayoutButton: Button
    private lateinit var interfaceStatus: TextView

    private val imagePicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) loadImage(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        buildScreen()
        restoreSavedData()
    }

    override fun onResume() {
        super.onResume()
        refreshAccessibilityStatus()
        refreshInterfaceProfileStatus()
    }

    override fun onPause() {
        if (::gridWidthInput.isInitialized) {
            gridWidthInput.text.toString().toIntOrNull()?.takeIf { it in 1..512 }?.let { width ->
                getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit()
                    .putInt(KEY_GRID_WIDTH, width)
                    .commit()
            }
        }
        super.onPause()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            setBackgroundColor(0xFF0E1022.toInt())
        }
        applySystemBarInsets(root)

        val scroll = ScrollView(this).apply {
            clipToPadding = false
            addView(root)
        }

        root.addView(TextView(this).apply {
            text = "PIX"
            textSize = 28f
            setTextColor(0xFFFFFFFF.toInt())
        }, matchWrap())

        root.addView(TextView(this).apply {
            text = "Шаблон в исходном качестве. Совмещение с Pixel Battle выполняется прямо поверх Telegram."
            textSize = 14f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 18))

        root.addView(sectionTitle("1. Изображение"))
        root.addView(actionButton("Выбрать изображение") {
            imagePicker.launch("image/*")
        })

        gridWidthInput = EditText(this).apply {
            hint = "Клеток по ширине"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("64")
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF9CA3AF.toInt())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    s?.toString()?.toIntOrNull()?.takeIf { it in 1..512 }?.let { width ->
                        getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit()
                            .putInt(KEY_GRID_WIDTH, width)
                            .apply()
                    }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        root.addView(gridWidthInput, marginParams(top = 12))


        dimensionsLabel = TextView(this).apply {
            text = "Выберите изображение. Высота сетки рассчитается автоматически по его пропорциям."
            textSize = 14f
            setTextColor(0xFFFACC15.toInt())
        }
        root.addView(dimensionsLabel, marginParams(top = 8))

        prepareButton = actionButton("Подготовить шаблон") {
            prepareTemplate()
        }.apply { isEnabled = false }
        root.addView(prepareButton, marginParams(top = 12))

        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF202438.toInt())
            contentDescription = "Предпросмотр исходного изображения без уменьшения разрешения"
        }
        root.addView(preview, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
        ).apply { topMargin = dp(12) })

        root.addView(TextView(this).apply {
            text = "Изображение разбивается на заданное количество клеток. Для каждой клетки Pix усредняет исходные оттенки и подбирает ближайший цвет палитры в перцептивном пространстве CIELAB. Затем пиксельная версия увеличивается до исходного разрешения без размытия."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 8))

        root.addView(sectionTitle("2. Разрешения"), marginParams(top = 20))
        root.addView(TextView(this).apply {
            text = "Pix использует плавающее окно поверх Telegram и службу специальных возможностей Android для нажатий и проверки отдельных кадров экрана. Отдельная трансляция экрана и ручная калибровка не нужны."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 8))

        root.addView(actionButton("Разрешить отображение поверх Telegram") {
            requestOverlayPermission()
        })

        root.addView(actionButton("Включить управление Pix в специальных возможностях") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }, marginParams(top = 6))

        accessibilityStatus = TextView(this).apply {
            text = "Проверка разрешения управления…"
            textSize = 13f
            setTextColor(0xFFFACC15.toInt())
        }
        root.addView(accessibilityStatus, marginParams(top = 8))

        root.addView(sectionTitle("3. Плавающий шаблон"), marginParams(top = 20))
        root.addView(TextView(this).apply {
            text = "Откройте Telegram и Pixel Battle. Нажатие на кнопку ▾ сворачивает или разворачивает шаблон; перетаскивание этой же кнопки перемещает шаблон и панель Pix в обоих состояниях. Изменяйте масштаб кнопками − и +. Для автосовмещения нажмите ⌖: нарисуйте на поле букву Г из 5 клеток вверх и 5 вправо одним цветом (общая угловая клетка считается один раз; остальные клетки квадрата 5×5 оставьте пустыми). После совмещения шаблон зафиксируется сам. Панель Pix располагается над шаблоном."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 8))

        root.addView(sectionTitle("3. Интерфейс Pixel Battle"), marginParams(top = 20))
        root.addView(TextView(this).apply {
            text = "Перед первым показом шаблона откройте мастер настройки. Поверх игры появится небольшая панель: сначала проверьте основной экран Pixel Battle, затем откройте палитру и проверьте все 16 цветов. Только после обоих этапов Pix разрешит показать шаблон."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 8))

        interfaceSetupButton = actionButton("Определить интерфейс Pixel Battle") {
            startInterfaceSetup()
        }
        root.addView(interfaceSetupButton)

        interfaceStatus = TextView(this).apply {
            text = "Интерфейс ещё не проверен. Для допуска шаблона нужно распознать экран и открытую палитру."
            textSize = 13f
            setTextColor(0xFFFACC15.toInt())
        }
        root.addView(interfaceStatus, marginParams(top = 8))

        manualLayoutButton = actionButton("Ручная настройка интерфейса") {
            startManualLayoutEditor()
        }.apply { isEnabled = false }
        root.addView(manualLayoutButton, marginParams(top = 8))

        root.addView(sectionTitle("4. Плавающий шаблон"), marginParams(top = 20))
        root.addView(TextView(this).apply {
            text = "После определения интерфейса покажите шаблон поверх Pixel Battle. Нажатие на кнопку ▾ сворачивает или разворачивает шаблон; перетаскивание этой же кнопки перемещает шаблон и панель Pix в обоих состояниях. Изменяйте масштаб кнопками − и +. Для автосовмещения нажмите ⌖: нарисуйте на поле букву Г из 5 клеток вверх и 5 вправо одним цветом (общая угловая клетка считается один раз; остальные клетки квадрата 5×5 оставьте пустыми). После совмещения шаблон зафиксируется сам."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 6, bottom = 8))

        overlayButton = actionButton("Показать шаблон поверх Telegram") {
            showOverlay()
        }.apply { isEnabled = false }
        root.addView(overlayButton)

        root.addView(actionButton("Скрыть шаблон") {
            stopService(Intent(this, TemplateOverlayService::class.java))
        }, marginParams(top = 6))

        root.addView(TextView(this).apply {
            text = "Pix сначала рисует фигуры одного цвета в два шахматных прохода, затем заполняет оставшиеся клетки. Калибровочный узор и область в одну клетку вокруг него заполняются последними. Если Android отключает службу управления, проверьте, не попал ли Pix в список спящих приложений; в настройках батареи Samsung добавьте Pix в «Никогда не спящие приложения»."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 14))

        setContentView(scroll)
    }

    private fun applySystemBarInsets(view: View) {
        val base = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            target.updatePadding(
                left = base + bars.left,
                top = base + bars.top,
                right = base + bars.right,
                bottom = base + bars.bottom
            )
            insets
        }
    }


    /**
     * Read image bounds before allocating the full bitmap. Reject huge imports
     * early, then preserve an additional memory reserve for the rest of Pix.
     */
    private fun decodeSourceImage(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        require(width > 0 && height > 0) { "Не удалось определить размеры изображения" }

        val pixels = width.toLong() * height.toLong()
        require(pixels <= MAX_SOURCE_IMAGE_PIXELS) {
            "Изображение слишком большое: ${width} × ${height} px. Уменьшите его размер."
        }

        val runtime = Runtime.getRuntime()
        val usedHeap = runtime.totalMemory() - runtime.freeMemory()
        val availableHeap = (runtime.maxMemory() - usedHeap).coerceAtLeast(0L)
        val estimatedDecodeBytes = pixels * 4L + IMAGE_MEMORY_RESERVE_BYTES
        require(estimatedDecodeBytes <= availableHeap) {
            "Для загрузки изображения не хватает свободной памяти. Уменьшите его размер и повторите."
        }
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    private fun loadImage(uri: Uri) {
        val temporary = File(cacheDir, "selected-image-import.tmp")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            } ?: error("Не удалось открыть выбранное изображение")

            val bitmap = decodeSourceImage(temporary)
                ?: error("Не удалось прочитать изображение")
            val destination = File(filesDir, SOURCE_IMAGE_FILE_NAME)
            if (destination.exists() && !destination.delete()) {
                bitmap.recycle()
                error("Не удалось заменить сохранённое изображение")
            }
            if (!temporary.renameTo(destination)) {
                temporary.copyTo(destination, overwrite = true)
                temporary.delete()
            }

            sourceBitmap = bitmap
            pixelArt?.bitmap?.takeIf { it !== bitmap }?.recycle()
            pixelArt = null
            savedTemplate = null
            File(filesDir, TEMPLATE_FILE_NAME).delete()
            File(filesDir, DRAW_ORDER_FILE_NAME).delete()
            getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit()
                .remove(KEY_TEMPLATE_GRID_WIDTH)
                .remove(KEY_TEMPLATE_GRID_HEIGHT)
                .remove(KEY_TEMPLATE_FINGERPRINT)
                .apply()

            preview.setImageBitmap(bitmap)
            dimensionsLabel.text =
                "Оригинал: ${bitmap.width} × ${bitmap.height}. Задай ширину сетки — высота рассчитается автоматически."
            prepareButton.isEnabled = true
            overlayButton.isEnabled = false
            Toast.makeText(this, "Изображение сохранено в Pix", Toast.LENGTH_SHORT).show()
        } catch (error: Exception) {
            temporary.delete()
            Toast.makeText(this, error.message ?: "Ошибка загрузки изображения", Toast.LENGTH_LONG).show()
        }
    }

    /** Restore the original image, grid width and prepared template after a full app restart. */
    private fun restoreSavedData() {
        val settings = getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE)
        val rememberedWidth = settings.getInt(KEY_GRID_WIDTH, DEFAULT_GRID_WIDTH)
            .coerceIn(1, 512)
        gridWidthInput.setText(rememberedWidth.toString())

        val sourceFile = File(filesDir, SOURCE_IMAGE_FILE_NAME)
        val restoredSource = if (sourceFile.isFile) {
            runCatching { decodeSourceImage(sourceFile) }.getOrNull()
        } else null

        sourceBitmap = restoredSource
        if (restoredSource != null) {
            preview.setImageBitmap(restoredSource)
            dimensionsLabel.text =
                "Сохранённое изображение: ${restoredSource.width} × ${restoredSource.height}. " +
                    "Ширина сетки: $rememberedWidth."
            prepareButton.isEnabled = true
        } else {
            dimensionsLabel.text =
                "Выберите изображение. Высота сетки рассчитается автоматически по его пропорциям."
            prepareButton.isEnabled = false
        }

        val templateFile = File(filesDir, TEMPLATE_FILE_NAME)
        val templateWidth = settings.getInt(KEY_TEMPLATE_GRID_WIDTH, -1)
        val templateHeight = settings.getInt(KEY_TEMPLATE_GRID_HEIGHT, -1)
        val expectedFingerprint = settings.getInt(KEY_TEMPLATE_FINGERPRINT, Int.MIN_VALUE)
        val savedOrder = if (templateWidth > 0 && templateHeight > 0 && templateFile.isFile) {
            PixelDrawOrderStore.read(
                File(filesDir, DRAW_ORDER_FILE_NAME), templateWidth, templateHeight
            )
        } else null
        val templateBitmap = if (savedOrder != null &&
            savedOrder.fingerprint == expectedFingerprint
        ) BitmapFactory.decodeFile(templateFile.absolutePath) else null

        if (savedOrder != null && templateBitmap != null &&
            templateBitmap.width > 0 && templateBitmap.height > 0
        ) {
            val restoredArt = PixelArt(
                templateBitmap,
                savedOrder.width,
                savedOrder.height,
                savedOrder.indices,
                savedOrder.fingerprint
            )
            pixelArt = restoredArt
            savedTemplate = templateFile
            preview.setImageBitmap(templateBitmap)
            dimensionsLabel.text =
                "Восстановлен шаблон: ${restoredArt.gridWidth} × ${restoredArt.gridHeight} клеток • " +
                    "${templateBitmap.width} × ${templateBitmap.height} px"
            overlayButton.isEnabled = isInterfaceProfileReady()
        } else {
            pixelArt = null
            savedTemplate = null
            overlayButton.isEnabled = false
            if (restoredSource == null) prepareButton.isEnabled = false
        }
    }


    private fun prepareTemplate() {
        val source = sourceBitmap ?: return
        val columns = gridWidthInput.text.toString().toIntOrNull()
        if (columns == null || columns !in 1..512) {
            gridWidthInput.error = "Введите число от 1 до 512"
            return
        }

        try {
            val prepared = PixelArtProcessor.convert(source, columns)
            val file = File(filesDir, TEMPLATE_FILE_NAME)
            FileOutputStream(file).use { output ->
                if (!prepared.bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    error("Не удалось сохранить пикселизированный шаблон")
                }
                output.flush()
            }

            PixelDrawOrderStore.write(
                File(filesDir, DRAW_ORDER_FILE_NAME),
                prepared.gridWidth,
                prepared.gridHeight,
                prepared.drawOrderFingerprint,
                prepared.drawOrder
            )
            getSharedPreferences(SETTINGS_PREFS, MODE_PRIVATE).edit()
                .putInt(KEY_GRID_WIDTH, columns)
                .putInt(KEY_TEMPLATE_GRID_WIDTH, prepared.gridWidth)
                .putInt(KEY_TEMPLATE_GRID_HEIGHT, prepared.gridHeight)
                .putInt(KEY_TEMPLATE_FINGERPRINT, prepared.drawOrderFingerprint)
                .apply()

            pixelArt = prepared
            savedTemplate = file
            preview.setImageBitmap(prepared.bitmap)
            dimensionsLabel.text =
                "Пиксельная сетка: ${prepared.gridWidth} × ${prepared.gridHeight} • итоговый размер: ${prepared.bitmap.width} × ${prepared.bitmap.height} px • маршрут: цветовые области от нижнего левого угла"
            overlayButton.isEnabled = isInterfaceProfileReady()
            Toast.makeText(this, "Пиксельный шаблон подготовлен", Toast.LENGTH_SHORT).show()
        } catch (error: Exception) {
            Toast.makeText(this, error.message ?: "Ошибка подготовки шаблона", Toast.LENGTH_LONG).show()
        }
    }

    private fun startInterfaceSetup() {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        val serviceState = getSharedPreferences(
            PixAccessibilityService.SERVICE_STATE_PREFS, MODE_PRIVATE
        )
        val connected = serviceState.getBoolean(PixAccessibilityService.SERVICE_CONNECTED, false)
        val sameProcess = serviceState.getInt(
            PixAccessibilityService.SERVICE_PROCESS_ID, -1
        ) == android.os.Process.myPid()
        if (!connected || !sameProcess) {
            Toast.makeText(
                this,
                "Сначала включите службу Pix в специальных возможностях Android.",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        startForegroundService(
            Intent(this, TemplateOverlayService::class.java)
                .putExtra(TemplateOverlayService.EXTRA_SETUP_MODE, true)
        )
    }

    private fun startManualLayoutEditor() {
        if (!isInterfaceProfileReady()) {
            Toast.makeText(this, "Сначала завершите автоматическое определение экрана и палитры.", Toast.LENGTH_LONG).show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        startForegroundService(
            Intent(this, TemplateOverlayService::class.java)
                .putExtra(TemplateOverlayService.EXTRA_EDITOR_MODE, true)
        )
    }

    private fun isInterfaceProfileReady(): Boolean =
        getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
            .getBoolean(InterfaceLayoutProfile.KEY_PROFILE_READY, false) &&
            getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(InterfaceLayoutProfile.KEY_BASE_DETECTED, false) &&
            getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(InterfaceLayoutProfile.KEY_PALETTE_DETECTED, false)

    private fun refreshInterfaceProfileStatus() {
        if (!::interfaceStatus.isInitialized) return
        val preferences = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
        val base = preferences.getBoolean(InterfaceLayoutProfile.KEY_BASE_DETECTED, false)
        val palette = preferences.getBoolean(InterfaceLayoutProfile.KEY_PALETTE_DETECTED, false)
        val ready = isInterfaceProfileReady()
        interfaceStatus.text = when {
            ready -> "Интерфейс определён: экран, безопасная область и сетка палитры 4×4 сохранены."
            base -> "Основной экран найден. Откройте палитру Pixel Battle и проверьте сетку 4×4."
            else -> "Интерфейс ещё не проверен. Сначала будет проверен экран, затем открытая палитра."
        }
        interfaceStatus.setTextColor(if (ready) 0xFF22C55E.toInt() else 0xFFFACC15.toInt())
        if (::manualLayoutButton.isInitialized) manualLayoutButton.isEnabled = ready
        if (::overlayButton.isInitialized) {
            overlayButton.isEnabled = ready && savedTemplate != null && pixelArt != null
        }
        if (::interfaceSetupButton.isInitialized) {
            interfaceSetupButton.text = if (ready) "Повторно определить интерфейс Pixel Battle"
                else "Определить интерфейс Pixel Battle"
        }
    }

    private fun showOverlay() {
        if (!isInterfaceProfileReady()) {
            Toast.makeText(
                this,
                "Сначала определите основной экран Pixel Battle и откройте палитру для проверки 16 цветов.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val file = savedTemplate ?: run {
            Toast.makeText(this, "Сначала подготовьте шаблон", Toast.LENGTH_SHORT).show()
            return
        }
        val template = pixelArt ?: return

        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }

        val intent = Intent(this, TemplateOverlayService::class.java)
            .putExtra(TemplateOverlayService.EXTRA_IMAGE_PATH, file.absolutePath)
            .putExtra(TemplateOverlayService.EXTRA_GRID_WIDTH, template.gridWidth)
            .putExtra(TemplateOverlayService.EXTRA_GRID_HEIGHT, template.gridHeight)

        startForegroundService(intent)
    }

    private fun requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } else {
            Toast.makeText(this, "Разрешение на плавающие окна уже выдано", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshAccessibilityStatus() {
        if (!::accessibilityStatus.isInitialized) return
        val expected = ComponentName(this, PixAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty().split(':').any { it.equals(expected, ignoreCase = true) }

        val serviceState = getSharedPreferences(PixAccessibilityService.SERVICE_STATE_PREFS, MODE_PRIVATE)
        val connected = serviceState.getBoolean(PixAccessibilityService.SERVICE_CONNECTED, false)
        val servicePid = serviceState.getInt(PixAccessibilityService.SERVICE_PROCESS_ID, -1)
        val sameProcess = servicePid == android.os.Process.myPid()
        val lastEvent = serviceState.getString(
            PixAccessibilityService.SERVICE_LAST_LIFECYCLE_EVENT, "нет данных"
        )
        accessibilityStatus.text = when {
            !enabled ->
                "Управление не включено. Активируйте службу Pix в настройках специальных возможностей Android."
            connected && sameProcess ->
                "Управление Pix включено и подключено к Android."
            else ->
                "Служба отмечена включённой, но сейчас не подключена. Последнее событие: $lastEvent. " +
                    "Откройте настройки специальных возможностей и проверьте переключатель Pix."
        }
        accessibilityStatus.setTextColor(
            if (enabled && connected && sameProcess) 0xFF22C55E.toInt() else 0xFFFACC15.toInt()
        )
    }

    private fun sectionTitle(title: String) = TextView(this).apply {
        text = title
        textSize = 17f
        setTextColor(0xFFFACC15.toInt())
    }

    private fun actionButton(label: String, action: () -> Unit) =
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
        private const val SETTINGS_PREFS = "pix_user_settings"
        private const val KEY_GRID_WIDTH = "grid_width"
        private const val KEY_TEMPLATE_GRID_WIDTH = "template_grid_width"
        private const val KEY_TEMPLATE_GRID_HEIGHT = "template_grid_height"
        private const val KEY_TEMPLATE_FINGERPRINT = "template_fingerprint"
        private const val DEFAULT_GRID_WIDTH = 64
        private const val MAX_SOURCE_IMAGE_PIXELS = 50_000_000L
        private const val IMAGE_MEMORY_RESERVE_BYTES = 16L * 1024L * 1024L
        private const val SOURCE_IMAGE_FILE_NAME = "selected-source-image"
        private const val TEMPLATE_FILE_NAME = "pixel-template.png"
        private const val DRAW_ORDER_FILE_NAME = "pixel-template.order"
    }
}
