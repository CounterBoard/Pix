package app.pix.overlay

import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.pix.automation.GameUiProfile
import app.pix.automation.PixAccessibilityService
import kotlin.math.max
import kotlin.math.min

class TemplateOverlayService : Service() {
    private var windowManager: WindowManager? = null
    private var guideView: TemplateGuideView? = null
    private var controlBar: LinearLayout? = null
    private var guideParams: WindowManager.LayoutParams? = null
    private var controlParams: WindowManager.LayoutParams? = null
    private var guideBitmap: Bitmap? = null
    private var gridWidth = 0
    private var gridHeight = 0
    private var locked = false
    private var guideAlpha = 0.48f
    private var lockButton: TextView? = null
    private var opacityButton: TextView? = null
    private var automationStatus: TextView? = null
    private var automationButton: TextView? = null
    private var guardButton: TextView? = null
    private var collapseButton: TextView? = null
    private var controlsRow: LinearLayout? = null
    private var automationRequested = false
    private var automationActive = false
    private var guardActive = false
    private var collapsed = false
    private var guideTemporarilyHidden = false

    private val guideVisibilityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_HIDE_GUIDE -> {
                    // Hide only the image: the floating controls stay on screen
                    // while Pix checks game colors and button readiness.
                    guideTemporarilyHidden = true
                    guideView?.visibility = View.INVISIBLE
                }
                ACTION_SHOW_GUIDE -> {
                    guideTemporarilyHidden = false
                    if (!collapsed) guideView?.visibility = View.VISIBLE
                }
                ACTION_APPLY_AUTO_ALIGNMENT -> previewAutoAlignment(intent)
                ACTION_AUTOMATION_STATUS -> {
                    val message = intent.getStringExtra(EXTRA_AUTOMATION_STATUS).orEmpty()
                    automationStatus?.contentDescription = message
                    val errorCode = errorCodeFor(message)
                    val isError = errorCode != null
                    if (intent.hasExtra(EXTRA_GUARD_ACTIVE)) {
                        guardActive = intent.getBooleanExtra(EXTRA_GUARD_ACTIVE, false)
                        updateGuardButton()
                    }
                    if (intent.hasExtra(EXTRA_AUTOMATION_REQUESTED)) {
                        automationRequested = intent.getBooleanExtra(EXTRA_AUTOMATION_REQUESTED, false)
                    }
                    if (intent.hasExtra(EXTRA_AUTOMATION_DRAWING)) {
                        automationActive = intent.getBooleanExtra(EXTRA_AUTOMATION_DRAWING, false)
                    }
                    if (isError || message.startsWith("Готово") ||
                        message.startsWith("Расстановка остановлена") ||
                        message.startsWith("Защита выключена") || message == "Пауза"
                    ) {
                        automationRequested = false
                        automationActive = false
                    }
                    updateAutomationButton()
                    automationStatus?.text = if (errorCode != null) "E$errorCode · $message" else message
                    val isScaleWarning = message.startsWith("Уменьшите карту") ||
                        message.startsWith("Увеличьте карту") ||
                        message.startsWith("Размеры по горизонтали")
                    automationStatus?.setTextColor(
                        when {
                            isError -> 0xFFEF4444.toInt()
                            isScaleWarning -> 0xFFFACC15.toInt()
                            else -> 0xFF22C55E.toInt()
                        }
                    )
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(ACTION_HIDE_GUIDE)
            addAction(ACTION_SHOW_GUIDE)
            addAction(ACTION_AUTOMATION_STATUS)
            addAction(ACTION_APPLY_AUTO_ALIGNMENT)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(guideVisibilityReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(guideVisibilityReceiver, filter)
        }
    }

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
        gridWidth = intent.getIntExtra(EXTRA_GRID_WIDTH, 0)
        gridHeight = intent.getIntExtra(EXTRA_GRID_HEIGHT, 0)
        if (gridWidth <= 0 || gridHeight <= 0) {
            Toast.makeText(this, "Не заданы размеры сетки", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        showGuide(path)
        return START_NOT_STICKY
    }

    private fun startOverlayForeground() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Плавающий шаблон Pix", NotificationManager.IMPORTANCE_LOW)
                    .apply {
                        description = "Показывает оригинальное изображение поверх Pixel Battle"
                        setShowBadge(false)
                    }
            )
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Pix: шаблон активен")
            .setContentText("Совместите изображение с сеткой, зафиксируйте и используйте плавающие кнопки.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showGuide(path: String) {
        removeWindows()
        val bitmap = BitmapFactory.decodeFile(path) ?: run {
            Toast.makeText(this, "Не удалось открыть оригинал изображения", Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }

        guideBitmap = bitmap
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = resources.displayMetrics
        val initialRect = GameUiProfile.initialGuideRect(
            bitmap.width,
            bitmap.height,
            GameUiProfile.ScreenSize(metrics.widthPixels, metrics.heightPixels)
        )
        val width = initialRect.width
        val height = initialRect.height

        val image = TemplateGuideView(this, bitmap, gridWidth, gridHeight).apply {
            alpha = guideAlpha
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
            gravity = Gravity.TOP or Gravity.START
            x = initialRect.left
            y = initialRect.top
        }

        val controls = createControlBar()
        val controlsWindow = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(dp(240)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(250)
        }

        try {
            windowManager?.addView(image, imageWindow)
            windowManager?.addView(controls, controlsWindow)
            guideView = image
            guideParams = imageWindow
            controlBar = controls
            controlParams = controlsWindow
            controls.post { positionControlsAboveGuide() }
            image.post { persistGuideBounds() }
        } catch (error: Exception) {
            runCatching { windowManager?.removeView(image) }
            runCatching { windowManager?.removeView(controls) }
            Toast.makeText(this, "Не удалось показать шаблон: ${error.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun createControlBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = GradientDrawable().apply {
                setColor(0xF20E1022.toInt())
                setStroke(dp(1), 0xFF9CA3AF.toInt())
                cornerRadius = dp(12).toFloat()
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        controlsRow = row
        collapseButton = control(
            "▾",
            "Нажмите, чтобы свернуть; перетащите, чтобы переместить шаблон и панель Pix"
        ).apply {
            setOnClickListener { toggleCollapsed() }
            setOnTouchListener(
                CollapseDragListener(
                    touchSlop = ViewConfiguration.get(this@TemplateOverlayService).scaledTouchSlop
                ) { dx, dy -> moveOverlay(dx, dy) }
            )
        }
        row.addView(collapseButton, compactButtonParams())
        row.addView(control("−", "Уменьшить изображение").apply {
            setOnClickListener { resizeGuide(SCALE_STEP_DOWN) }
        }, buttonParams())
        row.addView(control("+", "Увеличить изображение").apply {
            setOnClickListener { resizeGuide(SCALE_STEP_UP) }
        }, buttonParams())
        lockButton = control("🔓", "Зафиксировать или освободить шаблон").apply {
            setOnClickListener { toggleLock() }
        }
        row.addView(lockButton, buttonParams())
        opacityButton = control("◐", "Изменить прозрачность").apply {
            setOnClickListener { cycleOpacity() }
        }
        row.addView(opacityButton, buttonParams())
        automationButton = control("▶", "Начать рисование").apply {
            setTextColor(0xFF22C55E.toInt())
            setOnClickListener {
                if (automationRequested || automationActive) {
                    automationRequested = false
                    automationActive = false
                    sendAutomationCommand(PixAccessibilityService.ACTION_STOP_DRAW)
                } else {
                    automationRequested = true
                    sendAutomationCommand(PixAccessibilityService.ACTION_START_DRAW)
                }
                updateAutomationButton()
            }
        }
        row.addView(automationButton, buttonParams())
        guardButton = control("🛡", "Включить непрерывную защиту пиксельарта").apply {
            setOnClickListener {
                guardActive = !guardActive
                updateGuardButton()
                if (guardActive) {
                    automationRequested = true
                } else if (!automationActive) {
                    automationRequested = false
                }
                updateAutomationButton()
                sendAutomationCommand(PixAccessibilityService.ACTION_TOGGLE_GUARD)
            }
        }
        row.addView(guardButton, buttonParams())
        row.addView(control("⌖", "Автоматически совместить по маркеру 5×5: пять клеток вверх и пять вправо одним цветом").apply {
            setOnClickListener {
                sendAutomationCommand(PixAccessibilityService.ACTION_AUTO_ALIGN_TEMPLATE)
            }
        }, buttonParams())
        bar.addView(row)
        automationStatus = TextView(this).apply {
            text = "Готов"
            textSize = 12f
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(0xFF22C55E.toInt())
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = "Состояние Pix"
            setPadding(dp(5), dp(5), dp(5), dp(3))
            setOnClickListener {
                val fullMessage = contentDescription?.toString().orEmpty()
                if (fullMessage.isNotBlank()) Toast.makeText(this@TemplateOverlayService, fullMessage, Toast.LENGTH_LONG).show()
            }
        }
        bar.addView(automationStatus, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(3) })
        return bar
    }


    private fun previewAutoAlignment(intent: Intent) {
        val x = intent.getIntExtra(EXTRA_ALIGNMENT_X, -1)
        val y = intent.getIntExtra(EXTRA_ALIGNMENT_Y, -1)
        val width = intent.getIntExtra(EXTRA_ALIGNMENT_WIDTH, 0)
        val height = intent.getIntExtra(EXTRA_ALIGNMENT_HEIGHT, 0)
        val cellWidth = intent.getDoubleExtra(EXTRA_ALIGNMENT_CELL_WIDTH, 0.0)
        val cellHeight = intent.getDoubleExtra(EXTRA_ALIGNMENT_CELL_HEIGHT, 0.0)
        val confidenceX = intent.getDoubleExtra(EXTRA_ALIGNMENT_CONFIDENCE_X, 0.0)
        val confidenceY = intent.getDoubleExtra(EXTRA_ALIGNMENT_CONFIDENCE_Y, 0.0)

        if (x < 0 || y < 0 || width <= 0 || height <= 0 ||
            cellWidth <= 0.0 || cellHeight <= 0.0
        ) {
            Toast.makeText(this, "Получены некорректные данные совмещения", Toast.LENGTH_SHORT).show()
            sendBroadcast(
                Intent(PixAccessibilityService.ACTION_ALIGNMENT_CANCELLED).setPackage(packageName)
            )
            return
        }

        val message = String.format(
            java.util.Locale.US,
            "Опорная точка — нижний левый угол маркера.\\nКоординаты: X %d px, Y %d px.\\n" +
                "Размер клетки: %.2f × %.2f px.\\nРазмер шаблона: %d × %d px.\\n" +
                "Уверенность распознавания: X %.0f%%, Y %.0f%%.\\n\\nПрименить это совмещение?",
            x, y + height, cellWidth, cellHeight, width, height,
            confidenceX * 100.0, confidenceY * 100.0
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle("Проверка совмещения")
            .setMessage(message)
            .setNegativeButton("Отмена") { _, _ ->
                sendBroadcast(
                    Intent(PixAccessibilityService.ACTION_ALIGNMENT_CANCELLED)
                        .setPackage(packageName)
                )
            }
            .setPositiveButton("Применить") { _, _ ->
                if (applyAutoAlignment(intent)) {
                    sendBroadcast(
                        Intent(PixAccessibilityService.ACTION_ALIGNMENT_CONFIRMED)
                            .setPackage(packageName)
                    )
                } else {
                    sendBroadcast(
                        Intent(PixAccessibilityService.ACTION_ALIGNMENT_CANCELLED)
                            .setPackage(packageName)
                    )
                }
            }
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        dialog.setOnCancelListener {
            sendBroadcast(
                Intent(PixAccessibilityService.ACTION_ALIGNMENT_CANCELLED)
                    .setPackage(packageName)
            )
        }
        runCatching { dialog.show() }.onFailure {
            sendBroadcast(
                Intent(PixAccessibilityService.ACTION_ALIGNMENT_CANCELLED)
                    .setPackage(packageName)
            )
            Toast.makeText(this, "Не удалось показать подтверждение совмещения", Toast.LENGTH_LONG).show()
        }
    }

    private fun applyAutoAlignment(intent: Intent): Boolean {
        val params = guideParams ?: run {
            Toast.makeText(this, "Шаблон не открыт", Toast.LENGTH_SHORT).show()
            return false
        }

        val x = intent.getIntExtra(EXTRA_ALIGNMENT_X, -1)
        val y = intent.getIntExtra(EXTRA_ALIGNMENT_Y, -1)
        val width = intent.getIntExtra(EXTRA_ALIGNMENT_WIDTH, 0)
        val height = intent.getIntExtra(EXTRA_ALIGNMENT_HEIGHT, 0)
        val maxWidth = (resources.displayMetrics.widthPixels * 1.8f).toInt()
        if (x < 0 || y < 0 || width <= 0 || height <= 0 ||
            width > maxWidth || height > maxWidth
        ) {
            Toast.makeText(this, "Получены некорректные координаты совмещения", Toast.LENGTH_SHORT).show()
            return false
        }

        params.x = x
        params.y = y
        params.width = width
        params.height = height
        locked = true
        lockButton?.text = "🔒"
        lockButton?.contentDescription = "Шаблон зафиксирован"
        // Persist the target geometry immediately: View.width/height may
        // still describe the previous layout until WindowManager completes
        // the next traversal.
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(KEY_SCREEN_X, x)
            .putInt(KEY_SCREEN_Y, y)
            .putInt(KEY_SCREEN_WIDTH, width)
            .putInt(KEY_SCREEN_HEIGHT, height)
            .putBoolean(KEY_LOCKED, true)
            .apply()
        guideView?.let { view ->
            windowManager?.updateViewLayout(view, params)
            view.post { positionControlsAboveGuide() }
        }
        return true
    }

    private fun updateAutomationButton() {
        automationButton?.text = when {
            automationActive -> "■"
            automationRequested -> "…"
            else -> "▶"
        }
        automationButton?.contentDescription = when {
            automationActive -> "Остановить рисование"
            automationRequested -> "Pix проверяет поле; нажмите, чтобы отменить запуск"
            else -> "Начать рисование"
        }
        automationButton?.setTextColor(if (automationActive) 0xFFEF4444.toInt() else 0xFF22C55E.toInt())
    }

    private fun updateGuardButton() {
        guardButton?.contentDescription =
            if (guardActive) "Выключить непрерывную защиту пиксельарта"
            else "Включить непрерывную защиту пиксельарта"
        guardButton?.setTextColor(if (guardActive) 0xFF22C55E.toInt() else Color.WHITE)
    }

    private fun toggleCollapsed() {
        collapsed = !collapsed
        val row = controlsRow ?: return
        for (index in 0 until row.childCount) {
            val child = row.getChildAt(index)
            child.visibility = if (!collapsed || child === collapseButton) View.VISIBLE else View.GONE
        }
        automationStatus?.visibility = if (collapsed) View.GONE else View.VISIBLE
        guideView?.visibility = if (collapsed || guideTemporarilyHidden) View.INVISIBLE else View.VISIBLE
        collapseButton?.text = if (collapsed) "▸" else "▾"
        collapseButton?.contentDescription =
            if (collapsed) {
                "Нажмите, чтобы развернуть шаблон и панель Pix; перетащите, чтобы переместить"
            } else {
                "Нажмите, чтобы свернуть шаблон и панель Pix; перетащите, чтобы переместить"
            }

        controlBar?.post {
            val bar = controlBar ?: return@post
            val params = controlParams ?: return@post
            params.width = if (collapsed) {
                WindowManager.LayoutParams.WRAP_CONTENT
            } else {
                (resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(dp(240))
            }
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            windowManager?.updateViewLayout(bar, params)
            positionControlsAboveGuide()
        }
    }

    private fun errorCodeFor(message: String): String? {
        val text = message.lowercase()
        return when {
            "код " in text || "ограничивать частоту захвата" in text ||
                "ошибка чтения экрана" in text || "не удалось прочитать экран" in text -> "01"
            "не распознан pixel battle" in text || "не удалось определить состояние" in text -> "02"
            "палитр" in text && ("не" in text || "отсутств" in text || "закрыта" in text) -> "03"
            "цвет игровой клетки" in text || ("цвет " in text && "отсутствует" in text) ||
                "затемнён" in text -> "04"
            "калибровочный узор" in text || "калибровочных узоров" in text -> "10"
            "android отменил нажатие" in text || "android отклонил нажатие" in text -> "05"
            "запрещённые области" in text || "безопасн" in text -> "06"
            "шаблон" in text && ("не готов" in text || "не найден" in text || "не удалось" in text) -> "07"
            "не вернулась к активному цвету" in text || "не распознана после закрытия" in text -> "08"
            "управление прервано" in text || "службу специальных возможностей" in text -> "09"
            "ошибка" in text || "не удалось" in text || "не распознан" in text -> "99"
            else -> null
        }
    }

    private fun sendAutomationCommand(action: String) {
        sendBroadcast(Intent(action).setPackage(packageName))
    }

    private fun toggleLock() {
        locked = !locked
        lockButton?.text = if (locked) "🔒" else "🔓"
        lockButton?.contentDescription = if (locked) "Шаблон зафиксирован" else "Разблокировать шаблон"
        persistGuideBounds()
        Toast.makeText(
            this,
            if (locked) "Шаблон зафиксирован" else "Шаблон можно перемещать и масштабировать",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun resizeGuide(factor: Float) {
        if (locked) {
            Toast.makeText(this, "Сначала разблокируйте шаблон", Toast.LENGTH_SHORT).show()
            return
        }
        val params = guideParams ?: return
        val nextWidth = (params.width * factor).toInt()
        val nextHeight = (params.height * factor).toInt()
        val minSize = dp(64)
        val maxWidth = (resources.displayMetrics.widthPixels * 1.8f).toInt()
        if (nextWidth < minSize || nextHeight < minSize ||
            nextWidth > maxWidth || nextHeight > maxWidth
        ) return

        params.width = nextWidth
        params.height = nextHeight
        guideView?.let { windowManager?.updateViewLayout(it, params) }
        positionControlsAboveGuide()
    }

    private fun cycleOpacity() {
        guideAlpha = when {
            guideAlpha < 0.42f -> 0.48f
            guideAlpha < 0.56f -> 0.62f
            else -> 0.34f
        }
        guideView?.alpha = guideAlpha
        opacityButton?.text = when (guideAlpha) {
            0.62f -> "◕"
            0.34f -> "◔"
            else -> "◐"
        }
    }

    private fun moveOverlay(dx: Int, dy: Int) {
        // Once locked, the guide stays fixed but the floating controls can still
        // be moved out of the way without disturbing the image alignment.
        if (!locked) {
            guideParams?.let { params ->
                params.x += dx
                params.y += dy
                guideView?.let { windowManager?.updateViewLayout(it, params) }
            }
        }
        controlParams?.let { params ->
            params.x += dx
            params.y += dy
            controlBar?.let { windowManager?.updateViewLayout(it, params) }
        }
        persistGuideBounds()
    }

    /**
     * Keep the toolbar outside the template image, directly above its current
     * top edge. Its fixed width keeps every control on a single row.
     */
    private fun positionControlsAboveGuide() {
        val bar = controlBar ?: return
        val params = controlParams ?: return
        val guide = guideParams ?: return
        bar.post {
            val currentBar = controlBar ?: return@post
            val currentParams = controlParams ?: return@post
            val currentGuide = guideParams ?: return@post
            currentParams.width = if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT
                else (resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(dp(240))
            currentParams.height = WindowManager.LayoutParams.WRAP_CONTENT
            currentParams.x = dp(8)
            currentParams.y = (currentGuide.y - currentBar.height - dp(8)).coerceAtLeast(dp(8))
            runCatching { windowManager?.updateViewLayout(currentBar, currentParams) }
            persistGuideBounds()
        }
    }

    private fun persistGuideBounds() {
        val image = guideView ?: return
        val location = IntArray(2)
        image.getLocationOnScreen(location)
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(KEY_GRID_WIDTH, gridWidth)
            .putInt(KEY_GRID_HEIGHT, gridHeight)
            .putInt(KEY_SCREEN_X, location[0])
            .putInt(KEY_SCREEN_Y, location[1])
            .putInt(KEY_SCREEN_WIDTH, image.width)
            .putInt(KEY_SCREEN_HEIGHT, image.height)
            .putBoolean(KEY_LOCKED, locked)
            .putFloat(KEY_ALPHA, guideAlpha)
            .apply()

        controlBar?.let { controls ->
            val controlLocation = IntArray(2)
            controls.getLocationOnScreen(controlLocation)
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putInt(KEY_CONTROL_X, controlLocation[0])
                .putInt(KEY_CONTROL_Y, controlLocation[1])
                .putInt(KEY_CONTROL_WIDTH, controls.width)
                .putInt(KEY_CONTROL_HEIGHT, controls.height)
                .apply()
        }
    }

    private fun removeWindows() {
        guideView?.let { runCatching { windowManager?.removeView(it) } }
        controlBar?.let { runCatching { windowManager?.removeView(it) } }
        guideView = null
        controlBar = null
        guideParams = null
        controlParams = null
        lockButton = null
        opacityButton = null
        automationStatus = null
        automationButton = null
        guardButton = null
        collapseButton = null
        controlsRow = null
        automationRequested = false
        automationActive = false
        guardActive = false
        collapsed = false
        guideTemporarilyHidden = false
        guideBitmap = null
    }

    private fun control(text: String, description: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        contentDescription = description
        background = GradientDrawable().apply {
            setColor(0xFF1F2937.toInt())
            cornerRadius = dp(7).toFloat()
        }
        isClickable = true
    }

    private fun buttonParams() = LinearLayout.LayoutParams(dp(26), dp(32)).apply {
        marginStart = dp(2)
        marginEnd = dp(2)
    }

    private fun compactButtonParams() = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
        marginStart = dp(2)
        marginEnd = dp(2)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        runCatching { unregisterReceiver(guideVisibilityReceiver) }
        removeWindows()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_IMAGE_PATH = "app.pix.extra.IMAGE_PATH"
        const val EXTRA_GRID_WIDTH = "app.pix.extra.GRID_WIDTH"
        const val EXTRA_GRID_HEIGHT = "app.pix.extra.GRID_HEIGHT"
        const val ACTION_HIDE_GUIDE = "app.pix.overlay.HIDE_GUIDE"
        const val ACTION_SHOW_GUIDE = "app.pix.overlay.SHOW_GUIDE"
        const val ACTION_AUTOMATION_STATUS = "app.pix.overlay.AUTOMATION_STATUS"
        const val ACTION_APPLY_AUTO_ALIGNMENT = "app.pix.overlay.APPLY_AUTO_ALIGNMENT"
        const val EXTRA_ALIGNMENT_X = "app.pix.overlay.EXTRA_ALIGNMENT_X"
        const val EXTRA_ALIGNMENT_Y = "app.pix.overlay.EXTRA_ALIGNMENT_Y"
        const val EXTRA_ALIGNMENT_WIDTH = "app.pix.overlay.EXTRA_ALIGNMENT_WIDTH"
        const val EXTRA_ALIGNMENT_HEIGHT = "app.pix.overlay.EXTRA_ALIGNMENT_HEIGHT"
        const val EXTRA_ALIGNMENT_CELL_WIDTH = "app.pix.overlay.EXTRA_ALIGNMENT_CELL_WIDTH"
        const val EXTRA_ALIGNMENT_CELL_HEIGHT = "app.pix.overlay.EXTRA_ALIGNMENT_CELL_HEIGHT"
        const val EXTRA_ALIGNMENT_CONFIDENCE_X = "app.pix.overlay.EXTRA_ALIGNMENT_CONFIDENCE_X"
        const val EXTRA_ALIGNMENT_CONFIDENCE_Y = "app.pix.overlay.EXTRA_ALIGNMENT_CONFIDENCE_Y"
        const val EXTRA_AUTOMATION_STATUS = "app.pix.overlay.EXTRA_AUTOMATION_STATUS"
        const val EXTRA_GUARD_ACTIVE = "app.pix.overlay.EXTRA_GUARD_ACTIVE"
        const val EXTRA_AUTOMATION_REQUESTED = "app.pix.overlay.EXTRA_AUTOMATION_REQUESTED"
        const val EXTRA_AUTOMATION_DRAWING = "app.pix.overlay.EXTRA_AUTOMATION_DRAWING"

        const val PREFS_NAME = "pix_overlay_state"
        const val KEY_GRID_WIDTH = "grid_width"
        const val KEY_GRID_HEIGHT = "grid_height"
        const val KEY_SCREEN_X = "screen_x"
        const val KEY_SCREEN_Y = "screen_y"
        const val KEY_SCREEN_WIDTH = "screen_width"
        const val KEY_SCREEN_HEIGHT = "screen_height"
        const val KEY_LOCKED = "locked"
        const val KEY_ALPHA = "alpha"
        const val KEY_CONTROL_X = "control_x"
        const val KEY_CONTROL_Y = "control_y"
        const val KEY_CONTROL_WIDTH = "control_width"
        const val KEY_CONTROL_HEIGHT = "control_height"

        private const val CHANNEL_ID = "pix_template_overlay"
        private const val NOTIFICATION_ID = 1601
        private const val SCALE_STEP_UP = 1.08f
        private const val SCALE_STEP_DOWN = 0.92f
    }

    private class TemplateGuideView(
        context: android.content.Context,
        private val bitmap: Bitmap,
        private val columns: Int,
        private val rows: Int
    ) : View(context) {
        // Keep palette-colored blocks crisp; bilinear filtering would blend
        // neighbouring cells and introduce colors not present in the game palette.
        private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isFilterBitmap = false
        }
        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x55FFFFFF
            strokeWidth = 1f
            style = Paint.Style.STROKE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawBitmap(bitmap, null, android.graphics.Rect(0, 0, width, height), bitmapPaint)
            // Fine, low-contrast grid lines reveal the exact logical game-cell spacing.
            for (column in 1 until columns) {
                val x = width.toFloat() * column / columns
                canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            }
            for (row in 1 until rows) {
                val y = height.toFloat() * row / rows
                canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
            }
        }
    }

    /**
     * A short tap toggles collapse state; a deliberate drag moves the same
     * overlay in either state. Motion below Android's touch slop remains a tap.
     */
    private class CollapseDragListener(
        private val touchSlop: Int,
        private val onDrag: (Int, Int) -> Unit
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    lastX = event.rawX
                    lastY = event.rawY
                    dragging = false
                    view.isPressed = true
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val totalX = event.rawX - downX
                    val totalY = event.rawY - downY
                    val slop = touchSlop.toFloat()
                    if (!dragging && totalX * totalX + totalY * totalY > slop * slop) {
                        dragging = true
                        view.isPressed = false
                    }

                    val dx = (event.rawX - lastX).toInt()
                    val dy = (event.rawY - lastY).toInt()
                    lastX = event.rawX
                    lastY = event.rawY
                    if (dragging && (dx != 0 || dy != 0)) onDrag(dx, dy)
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    if (!dragging) view.performClick()
                    dragging = false
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    dragging = false
                    return true
                }
            }
            return true
        }
    }
}
