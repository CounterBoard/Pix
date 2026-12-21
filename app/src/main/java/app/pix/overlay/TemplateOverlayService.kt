package app.pix.overlay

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
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import app.pix.automation.GameUiProfile
import app.pix.automation.InterfaceLayoutProfile
import app.pix.automation.NormalizedRect
import app.pix.automation.PixAccessibilityService
import app.pix.model.PaletteGrid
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
    private var setupMode = false
    private var editorMode = false
    private var setupStatus: TextView? = null
    private var paletteScanButton: TextView? = null
    private var editorView: InterfaceEditorView? = null
    private var editorProfile: InterfaceLayoutProfile? = null
    private var editorNeedsBaseSave = false
    private var saveBaseButton: TextView? = null
    private var editorTargetSpinner: Spinner? = null
    private var editorTarget = InterfaceLayoutProfile.Target.TOP_BOUNDARY
    private var editorCollapseButton: TextView? = null
    private var editorHeaderTitle: TextView? = null
    private var editorCloseButton: TextView? = null
    private var editorRows: LinearLayout? = null
    private var editorOverlayParams: WindowManager.LayoutParams? = null
    private var editorScreenSize: GameUiProfile.ScreenSize? = null
    private var editorResetProfile: InterfaceLayoutProfile? = null
    private var editorCommittedProfile: InterfaceLayoutProfile? = null
    private val editorUndoStack = java.util.ArrayDeque<InterfaceLayoutProfile>()
    private var setupRows: LinearLayout? = null

    private val guideVisibilityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_HIDE_GUIDE -> {
                    // Hide only the image: the floating controls stay on screen
                    // while Pix checks game colors and button readiness.
                    guideTemporarilyHidden = true
                    guideView?.visibility = View.INVISIBLE
                    if (setupMode || editorMode) {
                        controlBar?.visibility = View.INVISIBLE
                        editorView?.visibility = View.INVISIBLE
                    }
                }
                ACTION_SHOW_GUIDE -> {
                    guideTemporarilyHidden = false
                    if (!collapsed) guideView?.visibility = View.VISIBLE
                    if (setupMode || editorMode) {
                        controlBar?.visibility = View.VISIBLE
                        editorView?.visibility = if (editorMode) View.VISIBLE else View.GONE
                    }
                }
                ACTION_EXPAND_GUIDE_FOR_VALIDATION -> {
                    guideTemporarilyHidden = false
                    if (collapsed) toggleCollapsed()
                    guideView?.visibility = View.VISIBLE
                }
                ACTION_APPLY_AUTO_ALIGNMENT -> applyAutoAlignment(intent)
                ACTION_INTERFACE_SETUP_STATUS -> updateSetupStatus(intent)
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
            addAction(ACTION_EXPAND_GUIDE_FOR_VALIDATION)
            addAction(ACTION_AUTOMATION_STATUS)
            addAction(ACTION_APPLY_AUTO_ALIGNMENT)
            addAction(ACTION_INTERFACE_SETUP_STATUS)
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
        setupMode = intent?.getBooleanExtra(EXTRA_SETUP_MODE, false) == true
        editorMode = intent?.getBooleanExtra(EXTRA_EDITOR_MODE, false) == true
        if (setupMode) {
            showInterfaceSetupPanel()
            return START_NOT_STICKY
        }
        if (editorMode) {
            showInterfaceEditor()
            return START_NOT_STICKY
        }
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

    private fun showInterfaceSetupPanel() {
        removeWindows()
        setupMode = true
        editorMode = false
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val currentSize = GameUiProfile.ScreenSize(
            resources.displayMetrics.widthPixels.coerceAtLeast(1),
            resources.displayMetrics.heightPixels.coerceAtLeast(1)
        )
        val storedBase = InterfaceLayoutProfile.readBase(preferences)
        val baseReady = preferences.getBoolean(InterfaceLayoutProfile.KEY_BASE_DETECTED, false) &&
            storedBase?.isCompatibleWith(currentSize) == true
        val paletteReady = preferences.getBoolean(InterfaceLayoutProfile.KEY_PALETTE_DETECTED, false) &&
            InterfaceLayoutProfile.read(preferences)?.isCompatibleWith(currentSize) == true

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = panelBackground()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val collapse = control("▾", "Свернуть или развернуть мастер настройки").apply {
            setOnClickListener {
                val rows = setupRows ?: return@setOnClickListener
                val hidden = rows.visibility == View.VISIBLE
                rows.visibility = if (hidden) View.GONE else View.VISIBLE
                text = if (hidden) "▸" else "▾"
                val params = controlParams ?: return@setOnClickListener
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                windowManager?.updateViewLayout(controlBar, params)
            }
            setOnTouchListener(
                CollapseDragListener(ViewConfiguration.get(this@TemplateOverlayService).scaledTouchSlop) { dx, dy ->
                    moveSetupPanel(dx, dy)
                }
            )
        }
        header.addView(collapse, compactButtonParams())
        header.addView(TextView(this).apply {
            text = "Настройка интерфейса"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(6), 0, dp(6), 0)
        }, LinearLayout.LayoutParams(0, WindowManager.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(control("×", "Закрыть мастер настройки").apply {
            setOnClickListener { stopSelf() }
        }, compactButtonParams())
        panel.addView(header)

        val rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        setupRows = rows
        rows.addView(control("1 · Проверить основной экран", "Распознать рамку Онлайн, кнопку Цвет и ПОСТАВИТЬ").apply {
            setOnClickListener { sendAutomationCommand(PixAccessibilityService.ACTION_DETECT_BASE_INTERFACE) }
        }, LinearLayout.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, dp(38)).apply {
            topMargin = dp(7)
        })
        paletteScanButton = control("2 · Проверить открытую палитру", "Распознать и запомнить сетку 4×4").apply {
            isEnabled = baseReady
            alpha = if (baseReady) 1f else 0.42f
            setOnClickListener { sendAutomationCommand(PixAccessibilityService.ACTION_DETECT_PALETTE) }
        }
        rows.addView(paletteScanButton, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, dp(38)
        ).apply { topMargin = dp(5) })

        setupStatus = TextView(this).apply {
            text = when {
                paletteReady -> "Интерфейс и палитра уже определены."
                baseReady -> "Основной экран найден. Откройте палитру и нажмите шаг 2."
                else -> "Откройте Pixel Battle с закрытой палитрой и выполните шаг 1."
            }
            textSize = 12f
            maxLines = 4
            setTextColor(if (paletteReady) 0xFF22C55E.toInt() else 0xFFFACC15.toInt())
            setPadding(dp(5), dp(7), dp(5), dp(3))
        }
        rows.addView(setupStatus)
        panel.addView(rows)

        val params = WindowManager.LayoutParams(
            dp(280),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(100)
        }
        try {
            windowManager?.addView(panel, params)
            controlBar = panel
            controlParams = params
            collapseButton = collapse
        } catch (error: Exception) {
            Toast.makeText(this, "Не удалось открыть мастер: ${error.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun showInterfaceEditor() {
        removeWindows()
        setupMode = false
        editorMode = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val currentSize = GameUiProfile.ScreenSize(
            resources.displayMetrics.widthPixels.coerceAtLeast(1),
            resources.displayMetrics.heightPixels.coerceAtLeast(1)
        )
        editorScreenSize = currentSize
        val storedProfile = InterfaceLayoutProfile.readBase(preferences)
        val savedProfile = storedProfile?.takeIf { it.isCompatibleWith(currentSize) }
        val profile = savedProfile ?: InterfaceLayoutProfile.manualDefaults(currentSize)
        editorNeedsBaseSave = savedProfile == null
        editorResetProfile = profile
        editorCommittedProfile = profile
        editorUndoStack.clear()
        if (storedProfile != null && savedProfile == null) {
            preferences.edit()
                .putBoolean(InterfaceLayoutProfile.KEY_BASE_DETECTED, false)
                .putBoolean(InterfaceLayoutProfile.KEY_PALETTE_DETECTED, false)
                .putBoolean(InterfaceLayoutProfile.KEY_PROFILE_READY, false)
                .apply()
        }
        editorProfile = profile

        val frame = editorFrameRect(profile, editorTarget, currentSize)
        val overlay = InterfaceEditorView(this, profile, editorTarget) { updated, selected, persist ->
            editorProfile = updated
            editorTarget = selected
            if (persist) {
                val committed = editorCommittedProfile
                if (committed != null && committed != updated) {
                    if (editorUndoStack.size >= MAX_EDITOR_UNDO) editorUndoStack.removeFirst()
                    editorUndoStack.addLast(committed)
                }
                editorCommittedProfile = updated
                updated.save(preferences)
                GameUiProfile.setManualProfile(updated)
            }
            editorView?.setProfile(updated, selected)
            updateEditorSelectionWindow()
        }.apply {
            setFrame(frame.left, frame.top, currentSize)
        }
        val overlayParams = WindowManager.LayoutParams(
            frame.width,
            frame.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = frame.left
            y = frame.top
        }
        editorOverlayParams = overlayParams

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = panelBackground()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        editorCollapseButton = control("▾", "Свернуть или развернуть панель настройки").apply {
            setOnClickListener { toggleEditorPanel() }
            setOnTouchListener(
                CollapseDragListener(ViewConfiguration.get(this@TemplateOverlayService).scaledTouchSlop) { dx, dy ->
                    moveSetupPanel(dx, dy)
                }
            )
        }
        header.addView(editorCollapseButton, compactButtonParams())
        editorHeaderTitle = TextView(this).apply {
            text = "Ручная настройка"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(dp(6), 0, dp(6), 0)
        }
        header.addView(editorHeaderTitle, LinearLayout.LayoutParams(
            0, WindowManager.LayoutParams.WRAP_CONTENT, 1f
        ))
        editorCloseButton = control("×", "Сохранить настройки и закрыть редактор").apply {
            setOnClickListener { stopSelf() }
        }
        header.addView(editorCloseButton, compactButtonParams())
        panel.addView(header)

        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        editorRows = rows
        val spinner = Spinner(this).apply {
            val labels = InterfaceLayoutProfile.Target.entries.map { it.label }
            adapter = object : ArrayAdapter<String>(
                this@TemplateOverlayService,
                android.R.layout.simple_spinner_item,
                labels
            ) {
                private fun styledRow(position: Int, recycled: View?): View {
                    val row = (recycled as? TextView) ?: TextView(this@TemplateOverlayService)
                    row.text = getItem(position).orEmpty()
                    row.textSize = 14f
                    row.setTextColor(Color.WHITE)
                    row.gravity = Gravity.CENTER_VERTICAL
                    row.setPadding(dp(12), dp(7), dp(12), dp(7))
                    row.background = GradientDrawable().apply {
                        setColor(0xE61B2035.toInt())
                        cornerRadius = dp(7).toFloat()
                    }
                    return row
                }
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View =
                    styledRow(position, convertView)
                override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View =
                    styledRow(position, convertView)
            }
            setBackground(panelBackground())
            setPadding(dp(4), 0, dp(4), 0)
            setSelection(InterfaceLayoutProfile.Target.entries.indexOf(editorTarget).coerceAtLeast(0))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    editorTarget = InterfaceLayoutProfile.Target.entries[position]
                    editorView?.setProfile(editorProfile ?: return, editorTarget)
                    updateEditorSelectionWindow()
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
        }
        editorTargetSpinner = spinner
        rows.addView(spinner, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, dp(42)
        ).apply { topMargin = dp(5) })

        val editActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        editActions.addView(control("Отменить", "Отменить последнее ручное изменение").apply {
            textSize = 11f
            setOnClickListener { undoEditorChange() }
        }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(4) })
        editActions.addView(control("Сбросить элемент", "Вернуть выбранный элемент к исходной разметке").apply {
            textSize = 11f
            setOnClickListener { resetEditorTarget() }
        }, LinearLayout.LayoutParams(0, dp(36), 1f))
        rows.addView(editActions)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        actions.addView(control("Готово", "Сохранить настройки и закрыть редактор").apply {
            setOnClickListener { stopSelf() }
        }, LinearLayout.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, dp(36)))
        rows.addView(actions)

        saveBaseButton = control(
            "Сохранить основную разметку",
            "Подтвердить вручную расставленные границы и кнопки, чтобы перейти к проверке палитры"
        ).apply {
            visibility = if (editorNeedsBaseSave) View.VISIBLE else View.GONE
            setOnClickListener {
                val current = editorProfile ?: return@setOnClickListener
                current.saveBaseOnly(preferences)
                GameUiProfile.setManualProfile(current)
                editorCommittedProfile = current
                editorNeedsBaseSave = false
                visibility = View.GONE
                Toast.makeText(
                    this@TemplateOverlayService,
                    "Основная разметка сохранена. Шаблон можно показать; палитру проверьте перед рисованием.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        rows.addView(saveBaseButton, LinearLayout.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, dp(36)
        ).apply { topMargin = dp(4) })

        panel.addView(rows)

        val panelParams = WindowManager.LayoutParams(
            min(dp(340), resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(dp(260)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(70)
        }

        try {
            editorView = overlay
            controlBar = panel
            controlParams = panelParams
            windowManager?.addView(overlay, overlayParams)
            windowManager?.addView(panel, panelParams)
            controlsRow = rows
        } catch (error: Exception) {
            runCatching { windowManager?.removeView(overlay) }
            runCatching { windowManager?.removeView(panel) }
            Toast.makeText(this, "Не удалось открыть редактор: ${error.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun editorFrameRect(
        profile: InterfaceLayoutProfile,
        target: InterfaceLayoutProfile.Target,
        size: GameUiProfile.ScreenSize
    ): GameUiProfile.ScreenRect {
        val selected = profile.rect(target, size)
        val padding = dp(28)
        val left = (selected.left - padding).coerceAtLeast(0)
        val top = (selected.top - padding).coerceAtLeast(0)
        val right = (selected.rightExclusive + padding).coerceAtMost(size.width)
        val bottom = (selected.bottomExclusive + padding).coerceAtMost(size.height)
        return GameUiProfile.ScreenRect(
            left, top,
            (right - left).coerceAtLeast(1),
            (bottom - top).coerceAtLeast(1)
        )
    }

    private fun updateEditorSelectionWindow() {
        val profile = editorProfile ?: return
        val size = editorScreenSize ?: return
        val params = editorOverlayParams ?: return
        val frame = editorFrameRect(profile, editorTarget, size)
        params.width = frame.width
        params.height = frame.height
        params.x = frame.left
        params.y = frame.top
        editorView?.setFrame(frame.left, frame.top, size)
        editorView?.let { view -> runCatching { windowManager?.updateViewLayout(view, params) } }
    }

    private fun commitEditorProfile(updated: InterfaceLayoutProfile) {
        val previous = editorCommittedProfile
        if (previous != null && previous != updated) {
            if (editorUndoStack.size >= MAX_EDITOR_UNDO) editorUndoStack.removeFirst()
            editorUndoStack.addLast(previous)
        }
        editorProfile = updated
        editorCommittedProfile = updated
        updated.save(getSharedPreferences(PREFS_NAME, MODE_PRIVATE))
        GameUiProfile.setManualProfile(updated)
        editorView?.setProfile(updated, editorTarget)
        updateEditorSelectionWindow()
    }

    private fun undoEditorChange() {
        val previous = editorUndoStack.pollLast()
        if (previous == null) {
            Toast.makeText(this, "Изменений для отмены нет.", Toast.LENGTH_SHORT).show()
            return
        }
        editorProfile = previous
        editorCommittedProfile = previous
        previous.save(getSharedPreferences(PREFS_NAME, MODE_PRIVATE))
        GameUiProfile.setManualProfile(previous)
        editorView?.setProfile(previous, editorTarget)
        updateEditorSelectionWindow()
    }

    private fun resetEditorTarget() {
        val current = editorProfile ?: return
        val baseline = editorResetProfile ?: return
        val updated = current.resetTarget(editorTarget, baseline)
        if (updated == current) {
            Toast.makeText(this, "Выбранный элемент уже соответствует исходной разметке.", Toast.LENGTH_SHORT).show()
            return
        }
        commitEditorProfile(updated)
    }

    private fun panelBackground() = GradientDrawable().apply {
        setColor(0xB80E1022.toInt())
        setStroke(dp(1), 0xFF9CA3AF.toInt())
        cornerRadius = dp(11).toFloat()
    }

    private fun moveSetupPanel(dx: Int, dy: Int) {
        controlParams?.let { params ->
            params.x = (params.x + dx).coerceIn(0, resources.displayMetrics.widthPixels - dp(56))
            params.y = (params.y + dy).coerceIn(dp(16), resources.displayMetrics.heightPixels - dp(60))
            controlBar?.let { windowManager?.updateViewLayout(it, params) }
        }
    }

    private fun updateSetupStatus(intent: Intent) {
        val stage = intent.getStringExtra(EXTRA_INTERFACE_STAGE).orEmpty()
        val success = intent.getBooleanExtra(EXTRA_INTERFACE_SUCCESS, false)
        val message = intent.getStringExtra(EXTRA_INTERFACE_STATUS).orEmpty()
        setupStatus?.text = message
        setupStatus?.setTextColor(if (success) 0xFF22C55E.toInt() else 0xFFFACC15.toInt())
        val preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (stage == "base") {
            if (success) {
                editorNeedsBaseSave = false
                saveBaseButton?.visibility = View.GONE
            }
            paletteScanButton?.isEnabled = success ||
                preferences.getBoolean(InterfaceLayoutProfile.KEY_BASE_DETECTED, false)
            paletteScanButton?.alpha = if (paletteScanButton?.isEnabled == true) 1f else 0.42f
            if (success && editorMode) {
                InterfaceLayoutProfile.readBase(preferences)?.let { refreshed ->
                    editorProfile = refreshed
                    editorCommittedProfile = refreshed
                    editorResetProfile = refreshed
                    editorUndoStack.clear()
                    editorView?.setProfile(refreshed, editorTarget)
                    updateEditorSelectionWindow()
                }
            }
        }
        if (stage == "palette" && success) {
            InterfaceLayoutProfile.read(preferences)?.let { refreshed ->
                editorProfile = refreshed
                editorCommittedProfile = refreshed
                editorResetProfile = refreshed
                editorUndoStack.clear()
                editorView?.setProfile(refreshed, editorTarget)
                updateEditorSelectionWindow()
            }
            setupStatus?.text = "$message Вернитесь в приложение Pix: теперь доступна кнопка «Показать шаблон»."
        }
    }

    private fun toggleEditorPanel() {
        val rows = editorRows ?: return
        val collapsedNow = rows.visibility == View.VISIBLE
        rows.visibility = if (collapsedNow) View.GONE else View.VISIBLE
        editorHeaderTitle?.visibility = if (collapsedNow) View.GONE else View.VISIBLE
        editorCloseButton?.visibility = if (collapsedNow) View.GONE else View.VISIBLE
        editorCollapseButton?.text = if (collapsedNow) "▸" else "▾"
        controlParams?.width = if (collapsedNow) {
            dp(48)
        } else {
            (resources.displayMetrics.widthPixels - dp(16)).coerceAtLeast(dp(280))
        }
        controlBar?.post {
            controlParams?.let { windowManager?.updateViewLayout(controlBar, it) }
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
        val savedPreferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedLayout = InterfaceLayoutProfile.read(savedPreferences)
            ?: InterfaceLayoutProfile.readBase(savedPreferences)
        GameUiProfile.setManualProfile(savedLayout)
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
        editorView?.let { runCatching { windowManager?.removeView(it) } }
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
        setupStatus = null
        paletteScanButton = null
        editorView = null
        editorOverlayParams = null
        editorScreenSize = null
        editorResetProfile = null
        editorCommittedProfile = null
        editorUndoStack.clear()
        editorProfile = null
        editorTargetSpinner = null
        editorCollapseButton = null
        editorHeaderTitle = null
        editorCloseButton = null
        editorRows = null
        setupRows = null
        setupMode = false
        editorMode = false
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
        const val EXTRA_SETUP_MODE = "app.pix.extra.SETUP_MODE"
        const val EXTRA_EDITOR_MODE = "app.pix.extra.EDITOR_MODE"
        const val ACTION_HIDE_GUIDE = "app.pix.overlay.HIDE_GUIDE"
        const val ACTION_SHOW_GUIDE = "app.pix.overlay.SHOW_GUIDE"
        const val ACTION_EXPAND_GUIDE_FOR_VALIDATION = "app.pix.overlay.EXPAND_GUIDE_FOR_VALIDATION"
        const val ACTION_AUTOMATION_STATUS = "app.pix.overlay.AUTOMATION_STATUS"
        const val ACTION_APPLY_AUTO_ALIGNMENT = "app.pix.overlay.APPLY_AUTO_ALIGNMENT"
        const val ACTION_INTERFACE_SETUP_STATUS = "app.pix.overlay.INTERFACE_SETUP_STATUS"
        const val EXTRA_INTERFACE_STAGE = "app.pix.overlay.INTERFACE_STAGE"
        const val EXTRA_INTERFACE_SUCCESS = "app.pix.overlay.INTERFACE_SUCCESS"
        const val EXTRA_INTERFACE_STATUS = "app.pix.overlay.INTERFACE_STATUS"
        const val EXTRA_ALIGNMENT_X = "app.pix.overlay.EXTRA_ALIGNMENT_X"
        const val EXTRA_ALIGNMENT_Y = "app.pix.overlay.EXTRA_ALIGNMENT_Y"
        const val EXTRA_ALIGNMENT_WIDTH = "app.pix.overlay.EXTRA_ALIGNMENT_WIDTH"
        const val EXTRA_ALIGNMENT_HEIGHT = "app.pix.overlay.EXTRA_ALIGNMENT_HEIGHT"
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
        private const val MAX_EDITOR_UNDO = 50
        private const val SCALE_STEP_UP = 1.08f
        private const val SCALE_STEP_DOWN = 0.92f
    }

    /**
     * A compact editing window around the selected target. It does not cover
     * the whole display, so unrelated taps continue to reach the app below.
     */
    private inner class InterfaceEditorView(
        context: android.content.Context,
        initialProfile: InterfaceLayoutProfile,
        initialTarget: InterfaceLayoutProfile.Target,
        private val onProfileChanged: (
            InterfaceLayoutProfile,
            InterfaceLayoutProfile.Target,
            Boolean
        ) -> Unit
    ) : View(context) {
        private var profile = initialProfile
        private var selectedTarget = initialTarget
        private var screenSize = GameUiProfile.ScreenSize(1, 1)
        private var frameLeft = 0
        private var frameTop = 0
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var resizing = false
        private var resizeSignX = 1f
        private var resizeSignY = 1f
        private var activeGesture = false

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x6638BDF8
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.YELLOW
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(12).toFloat()
            setShadowLayer(dp(2).toFloat(), 0f, 0f, Color.BLACK)
        }
        private val paletteSwatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            alpha = 0xA8
        }
        private val gridLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xD0FFFFFF.toInt()
            strokeWidth = dp(1).toFloat()
        }

        fun setFrame(left: Int, top: Int, size: GameUiProfile.ScreenSize) {
            frameLeft = left
            frameTop = top
            screenSize = size
            invalidate()
        }

        fun setProfile(updated: InterfaceLayoutProfile, target: InterfaceLayoutProfile.Target) {
            profile = updated
            selectedTarget = target
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val selected = profile.rect(selectedTarget, screenSize)
            val left = (selected.left - frameLeft).toFloat()
            val top = (selected.top - frameTop).toFloat()
            val right = (selected.rightExclusive - frameLeft).toFloat()
            val bottom = (selected.bottomExclusive - frameTop).toFloat()
            if (selectedTarget == InterfaceLayoutProfile.Target.PALETTE_GRID) {
                drawPaletteCells(canvas, left, top, right, bottom)
                val cellWidth = (right - left) / 4f
                val cellHeight = (bottom - top) / 4f
                for (column in 1..3) {
                    val x = left + column * cellWidth
                    canvas.drawLine(x, top, x, bottom, gridLinePaint)
                }
                for (row in 1..3) {
                    val y = top + row * cellHeight
                    canvas.drawLine(left, y, right, y, gridLinePaint)
                }
            } else {
                canvas.drawRect(left, top, right, bottom, fillPaint)
            }
            canvas.drawRect(left, top, right, bottom, borderPaint)
            if (selectedTarget != InterfaceLayoutProfile.Target.TOP_BOUNDARY &&
                selectedTarget != InterfaceLayoutProfile.Target.BOTTOM_BOUNDARY &&
                selectedTarget != InterfaceLayoutProfile.Target.LEFT_BOUNDARY
            ) {
                val handleRadius = dp(9).toFloat()
                listOf(left to top, right to top, left to bottom, right to bottom).forEach { (x, y) ->
                    canvas.drawCircle(x, y, handleRadius + dp(2), borderPaint)
                    canvas.drawCircle(x, y, handleRadius, handlePaint)
                }
            }
            canvas.drawText(
                selectedTarget.label,
                (left + dp(3)).coerceAtLeast(dp(2).toFloat()),
                (top - dp(6)).coerceAtLeast(dp(14).toFloat()),
                labelPaint
            )
        }

        private fun drawPaletteCells(
            canvas: Canvas,
            left: Float,
            top: Float,
            right: Float,
            bottom: Float
        ) {
            val cellWidth = (right - left) / 4f
            val cellHeight = (bottom - top) / 4f
            for (row in 0 until 4) {
                for (column in 0 until 4) {
                    val hex = PaletteGrid.colorAt(row, column) ?: continue
                    paletteSwatchPaint.color = Color.parseColor(hex)
                    paletteSwatchPaint.alpha = 0xA8
                    canvas.drawRect(
                        left + column * cellWidth + dp(1),
                        top + row * cellHeight + dp(1),
                        left + (column + 1) * cellWidth - dp(1),
                        top + (row + 1) * cellHeight - dp(1),
                        paletteSwatchPaint
                    )
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val selected = profile.rect(selectedTarget, screenSize)
            val left = (selected.left - frameLeft).toFloat()
            val top = (selected.top - frameTop).toFloat()
            val right = (selected.rightExclusive - frameLeft).toFloat()
            val bottom = (selected.bottomExclusive - frameTop).toFloat()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hitSlop = dp(18).toFloat()
                    activeGesture = event.x >= left - hitSlop &&
                        event.x <= right + hitSlop &&
                        event.y >= top - hitSlop &&
                        event.y <= bottom + hitSlop
                    if (!activeGesture) return false
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    val handleRadius = dp(30).toFloat()
                    val canResize = selectedTarget != InterfaceLayoutProfile.Target.TOP_BOUNDARY &&
                        selectedTarget != InterfaceLayoutProfile.Target.BOTTOM_BOUNDARY &&
                        selectedTarget != InterfaceLayoutProfile.Target.LEFT_BOUNDARY
                    val corners = listOf(
                        Triple(left, top, -1f to -1f),
                        Triple(right, top, 1f to -1f),
                        Triple(left, bottom, -1f to 1f),
                        Triple(right, bottom, 1f to 1f)
                    )
                    val corner = if (canResize) corners.minByOrNull { (x, y, _) ->
                        kotlin.math.hypot((event.x - x).toDouble(), (event.y - y).toDouble())
                    } else null
                    resizing = corner != null && kotlin.math.hypot(
                        (event.x - corner.first).toDouble(),
                        (event.y - corner.second).toDouble()
                    ) <= handleRadius
                    if (resizing) {
                        resizeSignX = corner!!.third.first
                        resizeSignY = corner.third.second
                    }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!activeGesture) return false
                    val dx = event.rawX - lastRawX
                    val dy = event.rawY - lastRawY
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    if (dx == 0f && dy == 0f) return true
                    val next = if (resizing) {
                        val scaleDelta = (
                            dx * resizeSignX / selected.width.coerceAtLeast(1) +
                                dy * resizeSignY / selected.height.coerceAtLeast(1)
                            ) / 2f
                        profile.adjusted(
                            selectedTarget,
                            scale = (1f + scaleDelta).coerceIn(0.75f, 1.35f)
                        )
                    } else {
                        profile.adjusted(
                            selectedTarget,
                            moveX = dx / screenSize.width.toFloat().coerceAtLeast(1f),
                            moveY = dy / screenSize.height.toFloat().coerceAtLeast(1f)
                        )
                    }.validated()
                    profile = next
                    onProfileChanged(next, selectedTarget, false)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (activeGesture) onProfileChanged(profile, selectedTarget, true)
                    activeGesture = false
                    resizing = false
                    return true
                }
            }
            return false
        }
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
