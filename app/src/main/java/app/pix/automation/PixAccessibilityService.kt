package app.pix.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import app.pix.model.BoardCellKey
import app.pix.model.BoardColorRecognition
import app.pix.model.PaletteRecognition
import app.pix.model.PixelArtProcessor
import app.pix.overlay.TemplateOverlayService
import java.util.concurrent.Executor

/**
 * Accessibility is used for user-visible taps and one-shot screen inspection.
 * No continuous screen stream or manual streamed-screen calibration is used.
 */
class PixAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var commandReceiverRegistered = false
    private var running = false
    private var paused = false
    private var currentCell = 0
    private var currentPhase = CellPhase.CHECK_CELL
    private var pendingTargetHex: String? = null
    private var gridWidth = 0
    private var gridHeight = 0
    private var guideX = 0
    private var guideY = 0
    private var guideWidth = 0
    private var guideHeight = 0
    private var templateBitmap: Bitmap? = null
    private var nextCellRunnable: Runnable? = null

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_START_DRAW -> startDrawing()
                ACTION_PAUSE_DRAW -> pauseDrawing("Пауза")
                ACTION_STOP_DRAW -> stopDrawing()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction(ACTION_START_DRAW)
            addAction(ACTION_PAUSE_DRAW)
            addAction(ACTION_STOP_DRAW)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(commandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(commandReceiver, filter)
        }
        commandReceiverRegistered = true
        toast("Pix готов к управлению Pixel Battle")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        pauseDrawing("Управление прервано Android")
    }

    override fun onDestroy() {
        cancelNext()
        if (commandReceiverRegistered) {
            runCatching { unregisterReceiver(commandReceiver) }
            commandReceiverRegistered = false
        }
        templateBitmap?.recycle()
        templateBitmap = null
        super.onDestroy()
    }

    private fun startDrawing() {
        if (running) {
            toast("Pix уже выполняет расстановку")
            return
        }

        val prefs = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(TemplateOverlayService.KEY_LOCKED, false)) {
            toast("Сначала совместите шаблон с полем и нажмите 🔒")
            return
        }

        gridWidth = prefs.getInt(TemplateOverlayService.KEY_GRID_WIDTH, 0)
        gridHeight = prefs.getInt(TemplateOverlayService.KEY_GRID_HEIGHT, 0)
        guideX = prefs.getInt(TemplateOverlayService.KEY_SCREEN_X, -1)
        guideY = prefs.getInt(TemplateOverlayService.KEY_SCREEN_Y, -1)
        guideWidth = prefs.getInt(TemplateOverlayService.KEY_SCREEN_WIDTH, 0)
        guideHeight = prefs.getInt(TemplateOverlayService.KEY_SCREEN_HEIGHT, 0)

        if (gridWidth <= 0 || gridHeight <= 0 ||
            guideX < 0 || guideY < 0 ||
            guideWidth <= 0 || guideHeight <= 0
        ) {
            toast("Шаблон ещё не готов. Сначала откройте его поверх игры.")
            return
        }

        val imageFile = java.io.File(filesDir, TEMPLATE_FILE_NAME)
        val bitmap = BitmapFactoryCompat.decode(imageFile.absolutePath)
        if (bitmap == null) {
            toast("Не найден исходный файл изображения")
            return
        }
        templateBitmap?.recycle()
        templateBitmap = bitmap

        val progress = getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE)
        currentCell = progress.getInt(PROGRESS_CELL, 0).coerceIn(0, gridWidth * gridHeight)
        currentPhase = CellPhase.from(progress.getInt(PROGRESS_PHASE, CellPhase.CHECK_CELL.value))
        pendingTargetHex = progress.getString(PROGRESS_TARGET_HEX, null)
        if (currentPhase != CellPhase.CHECK_CELL && pendingTargetHex.isNullOrBlank()) {
            currentPhase = CellPhase.CHECK_CELL
        }
        running = true
        paused = false
        toast("Pix проверяет интерфейс Pixel Battle…")
        captureWithGuideHidden { screen ->
            if (!running) {
                screen.recycle()
                return@captureWithGuideHidden
            }
            if (!isTelegramForeground()) {
                screen.recycle()
                pauseDrawing("Pix работает только когда Telegram находится на переднем плане.")
                return@captureWithGuideHidden
            }
            val isPaletteOpen = GameUiProfile.paletteOpen(screen)
            if (!isPaletteOpen && !GameUiProfile.isPixelBattleScreen(screen)) {
                screen.recycle()
                pauseDrawing("Не удалось распознать кнопку «Цвет» и «ПОСТАВИТЬ». Откройте Pixel Battle.")
                return@captureWithGuideHidden
            }
            if (currentPhase == CellPhase.CHECK_CELL && isPaletteOpen) {
                screen.recycle()
                pauseDrawing("Сначала закройте палитру в Pixel Battle.")
                return@captureWithGuideHidden
            }
            if (currentPhase == CellPhase.PALETTE_OPEN && !isPaletteOpen &&
                GameUiProfile.placeButtonVisible(screen)
            ) {
                currentPhase = CellPhase.COLOR_CHOSEN
                saveProgressState()
            }
            val safe = validateAllCellPositions(screen.width, screen.height)
            screen.recycle()
            if (!safe) {
                pauseDrawing("Часть шаблона попадает на элементы интерфейса. Переместите или уменьшите изображение.")
                return@captureWithGuideHidden
            }
            toast("Рисование запущено: ${currentCell + 1} / ${gridWidth * gridHeight}")
            processNextCell()
        }
    }

    private fun validateAllCellPositions(screenWidth: Int, screenHeight: Int): Boolean {
        val size = GameUiProfile.ScreenSize(screenWidth, screenHeight)
        for (row in 0 until gridHeight) {
            for (column in 0 until gridWidth) {
                val point = cellCenter(column, row)
                if (!GameUiProfile.isSafeBoardTap(point, size)) return false
                if (isControlPanelOverlapping(point)) return false
            }
        }
        return true
    }

    private fun processNextCell() {
        if (!running || paused) return
        if (currentPhase != CellPhase.CHECK_CELL) {
            continueCurrentCell()
            return
        }
        val total = gridWidth * gridHeight
        if (currentCell >= total) {
            running = false
            toast("Готово! Все клетки шаблона обработаны.")
            return
        }

        val cellX = currentCell % gridWidth
        val cellY = currentCell / gridWidth
        captureWithGuideHidden { screen ->
            if (!running || paused) {
                screen.recycle()
                return@captureWithGuideHidden
            }

            val size = GameUiProfile.ScreenSize(screen.width, screen.height)
            if (!isTelegramForeground()) {
                screen.recycle()
                pauseDrawing("Telegram потерял фокус. Расстановка остановлена.")
                return@captureWithGuideHidden
            }
            if (GameUiProfile.paletteOpen(screen)) {
                screen.recycle()
                pauseDrawing("Открыта палитра. Закройте её и нажмите ▶ для продолжения.")
                return@captureWithGuideHidden
            }
            if (!GameUiProfile.isPixelBattleScreen(screen)) {
                screen.recycle()
                pauseDrawing("Интерфейс Pixel Battle изменился или свернут. Расстановка остановлена.")
                return@captureWithGuideHidden
            }

            val point = cellCenter(cellX, cellY)
            if (!GameUiProfile.isSafeBoardTap(point, size) || isControlPanelOverlapping(point)) {
                screen.recycle()
                pauseDrawing("Координата клетки попадает в запрещённую область интерфейса или под панель Pix.")
                return@captureWithGuideHidden
            }

            val sampleColor = sampleAt(screen, point.x.toInt(), point.y.toInt())
            screen.recycle()

            val currentHex: String? = when (val recognized = BoardColorRecognition.recognize(sampleColor)) {
                is PaletteRecognition.Exact -> recognized.hex
                PaletteRecognition.EmptyCanvas -> null
                is PaletteRecognition.Darkened -> {
                    pauseDrawing("Клетка выглядит затемнённой. Pix не будет угадывать её исходный цвет.")
                    return@captureWithGuideHidden
                }
                is PaletteRecognition.Unknown -> {
                    pauseDrawing("Цвет игровой клетки не распознан. Проверьте масштаб и совмещение шаблона.")
                    return@captureWithGuideHidden
                }
            }

            val targetHex = PixelArtProcessor.averageCellColor(
                templateBitmap ?: run {
                    pauseDrawing("Не удалось прочитать изображение шаблона.")
                    return@captureWithGuideHidden
                },
                gridWidth,
                gridHeight,
                cellX,
                cellY
            )

            if (currentHex?.equals(targetHex, ignoreCase = true) == true) {
                finishCellAndScheduleNext()
            } else {
                pendingTargetHex = targetHex
                currentPhase = CellPhase.BOARD_CELL_SELECTED
                saveProgressState()
                selectBoardCell(point) {
                    if (!running || paused) return@selectBoardCell
                    openColorPicker(size)
                }
            }
        }
    }

    private fun continueCurrentCell() {
        val targetHex = pendingTargetHex ?: run {
            currentPhase = CellPhase.CHECK_CELL
            saveProgressState()
            processNextCell()
            return
        }
        captureWithGuideHidden { screen ->
            if (!isTelegramForeground()) {
                screen.recycle()
                pauseDrawing("Telegram потерял фокус. Вернитесь в Pixel Battle и нажмите ▶.")
                return@captureWithGuideHidden
            }
            val size = GameUiProfile.ScreenSize(screen.width, screen.height)
            val paletteOpen = GameUiProfile.paletteOpen(screen)
            val gameScreen = GameUiProfile.isPixelBattleScreen(screen)
            val placeVisible = GameUiProfile.placeButtonVisible(screen)
            screen.recycle()

            when (currentPhase) {
                CellPhase.CHECK_CELL -> processNextCell()
                CellPhase.BOARD_CELL_SELECTED -> {
                    if (paletteOpen) {
                        currentPhase = CellPhase.PALETTE_OPEN
                        saveProgressState()
                        verifyPaletteThenChoose(targetHex, size)
                    } else if (gameScreen) {
                        openColorPicker(size)
                    } else {
                        pauseDrawing("Не удалось определить состояние выбранной клетки.")
                    }
                }
                CellPhase.PALETTE_OPEN -> {
                    if (paletteOpen) {
                        verifyPaletteThenChoose(targetHex, size)
                    } else if (placeVisible) {
                        currentPhase = CellPhase.COLOR_CHOSEN
                        saveProgressState()
                        closePaletteIfNeededThenPlace(size)
                    } else {
                        pauseDrawing("Палитра закрыта неожиданно. Проверьте игру и нажмите ▶.")
                    }
                }
                CellPhase.COLOR_CHOSEN -> closePaletteIfNeededThenPlace(size)
                CellPhase.PLACEMENT_SUBMITTED -> verifyPlacedCell()
            }
        }
    }

    private fun openColorPicker(size: GameUiProfile.ScreenSize) {
        if (!running || paused) return
        tap(GameUiProfile.colorButton(size)) {
            currentPhase = CellPhase.PALETTE_OPEN
            saveProgressState()
            handler.postDelayed({
                verifyPaletteThenChoose(pendingTargetHex ?: return@postDelayed, size)
            }, UI_SETTLE_MS)
        }
    }

    private fun verifyPaletteThenChoose(targetHex: String, size: GameUiProfile.ScreenSize) {
        if (!running || paused) return
        captureWithGuideHidden { screen ->
            val isTelegram = isTelegramForeground()
            val isPalette = GameUiProfile.paletteOpen(screen)
            screen.recycle()
            if (!isTelegram) {
                pauseDrawing("Telegram потерял фокус. Расстановка остановлена.")
                return@captureWithGuideHidden
            }
            if (!isPalette) {
                pauseDrawing("Кнопка «Цвет» не открыла ожидаемую палитру. Нажатия остановлены.")
                return@captureWithGuideHidden
            }
            val swatch = GameUiProfile.swatch(targetHex, size)
            if (swatch == null) {
                pauseDrawing("Цвет $targetHex отсутствует в палитре.")
                return@captureWithGuideHidden
            }
            tap(swatch) {
                currentPhase = CellPhase.COLOR_CHOSEN
                saveProgressState()
                handler.postDelayed({
                    closePaletteIfNeededThenPlace(size)
                }, UI_SETTLE_MS)
            }
        }
    }

    private fun closePaletteIfNeededThenPlace(size: GameUiProfile.ScreenSize) {
        if (!running || paused) return
        captureWithGuideHidden { screen ->
            val isTelegram = isTelegramForeground()
            val paletteStillOpen = GameUiProfile.paletteOpen(screen)
            val placeVisible = GameUiProfile.placeButtonVisible(screen)
            screen.recycle()

            if (!isTelegram) {
                pauseDrawing("Telegram потерял фокус. Расстановка остановлена.")
                return@captureWithGuideHidden
            }
            if (paletteStillOpen) {
                tap(GameUiProfile.paletteClose(size)) {
                    handler.postDelayed({
                        verifyPlaceAndTap(size)
                    }, UI_SETTLE_MS)
                }
            } else if (placeVisible) {
                tapPlace(size)
            } else {
                pauseDrawing("Не удалось подтвердить закрытие палитры и наличие кнопки «ПОСТАВИТЬ».")
            }
        }
    }

    private fun verifyPlaceAndTap(size: GameUiProfile.ScreenSize) {
        captureWithGuideHidden { screen ->
            val isTelegram = isTelegramForeground()
            val paletteStillOpen = GameUiProfile.paletteOpen(screen)
            val placeVisible = GameUiProfile.placeButtonVisible(screen)
            screen.recycle()
            if (!isTelegram) {
                pauseDrawing("Telegram потерял фокус. Расстановка остановлена.")
                return@captureWithGuideHidden
            }
            if (paletteStillOpen || !placeVisible) {
                pauseDrawing("Кнопка «ПОСТАВИТЬ» не распознана после закрытия палитры.")
            } else {
                tapPlace(size)
            }
        }
    }

    private fun tapPlace(size: GameUiProfile.ScreenSize) {
        tap(GameUiProfile.placeButton(size)) {
            currentPhase = CellPhase.PLACEMENT_SUBMITTED
            saveProgressState()
            cancelNext()
            nextCellRunnable = Runnable {
                nextCellRunnable = null
                verifyPlacedCell()
            }.also { handler.postDelayed(it, PIXEL_INTERVAL_MS) }
        }
    }

    /**
     * The mini-app may keep the selected square visually darkened after Place.
     * In this phase a Darkened recognition is safe to compare by its inferred
     * underlying palette color because the board cell was sampled before the
     * first selection and Place was already submitted.
     */
    private fun verifyPlacedCell() {
        if (!running || paused) return
        val targetHex = pendingTargetHex ?: run {
            pauseDrawing("Не сохранён цвет ожидающего размещения пикселя.")
            return
        }
        val point = cellCenter(currentCell % gridWidth, currentCell / gridWidth)
        captureWithGuideHidden { screen ->
            if (!isTelegramForeground()) {
                screen.recycle()
                pauseDrawing("Telegram потерял фокус. Вернитесь в Pixel Battle и нажмите ▶.")
                return@captureWithGuideHidden
            }
            if (GameUiProfile.paletteOpen(screen) || !GameUiProfile.isPixelBattleScreen(screen)) {
                screen.recycle()
                pauseDrawing("После нажатия «ПОСТАВИТЬ» интерфейс Pixel Battle изменился. Проверьте игру.")
                return@captureWithGuideHidden
            }
            val sample = sampleAt(screen, point.x.toInt(), point.y.toInt())
            screen.recycle()

            val placedHex = when (val result = BoardColorRecognition.recognize(sample)) {
                is PaletteRecognition.Exact -> result.hex
                is PaletteRecognition.Darkened -> result.underlyingHex
                PaletteRecognition.EmptyCanvas -> null
                is PaletteRecognition.Unknown -> null
            }
            if (placedHex.equals(targetHex, ignoreCase = true)) {
                completePlacedCell()
            } else {
                pauseDrawing("Не удалось подтвердить цвет $targetHex после размещения. Проверьте клетку и нажмите ▶ для повторной проверки.")
            }
        }
    }

    private fun completePlacedCell() {
        currentCell++
        currentPhase = CellPhase.CHECK_CELL
        pendingTargetHex = null
        saveProgressState()
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, currentCell)
            .apply()

        if (currentCell >= gridWidth * gridHeight) {
            running = false
            toast("Готово! Все клетки шаблона обработаны.")
        } else {
            processNextCell()
        }
    }

    private fun selectBoardCell(
        point: GameUiProfile.ScreenPoint,
        onSelected: () -> Unit
    ) {
        tap(point, onSelected)
    }

    private fun finishCellAndScheduleNext() {
        currentCell++
        currentPhase = CellPhase.CHECK_CELL
        pendingTargetHex = null
        saveProgressState()
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, currentCell)
            .apply()
        cancelNext()
        nextCellRunnable = Runnable {
            nextCellRunnable = null
            processNextCell()
        }.also { handler.postDelayed(it, PIXEL_INTERVAL_MS) }
    }

    private fun captureWithGuideHidden(callback: (Bitmap) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            pauseDrawing("Для распознавания экрана требуется Android 11 или новее.")
            return
        }
        sendBroadcast(Intent(TemplateOverlayService.ACTION_HIDE_GUIDE).setPackage(packageName))
        handler.postDelayed({
            if (!running || paused) {
                sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                return@postDelayed
            }
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val buffer: HardwareBuffer = screenshot.hardwareBuffer
                            val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            val bitmap = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            buffer.close()
                            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                            if (bitmap == null) {
                                pauseDrawing("Не удалось прочитать экран Pixel Battle.")
                            } else {
                                callback(bitmap)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                            pauseDrawing("Android не разрешил проверить экран (код $errorCode).")
                        }
                    }
                )
            } catch (error: Exception) {
                sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                pauseDrawing("Ошибка чтения экрана: ${error.message}")
            }
        }, GUIDE_HIDE_DELAY_MS)
    }

    private fun tap(point: GameUiProfile.ScreenPoint, onComplete: () -> Unit) {
        if (!running || paused) return
        val path = Path().apply { moveTo(point.x, point.y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS))
            .build()

        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (running && !paused) onComplete()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    pauseDrawing("Android отменил нажатие. Расстановка остановлена.")
                }
            },
            handler
        )
        if (!accepted) pauseDrawing("Android отклонил нажатие. Проверьте службу специальных возможностей.")
    }

    private fun cellCenter(x: Int, y: Int): GameUiProfile.ScreenPoint =
        GameUiProfile.ScreenPoint(
            guideX + (x + 0.5f) * guideWidth / gridWidth,
            guideY + (y + 0.5f) * guideHeight / gridHeight
        )

    private fun isControlPanelOverlapping(point: GameUiProfile.ScreenPoint): Boolean {
        // Read live bounds because the user may move the floating controls after
        // locking the guide; a stale rectangle could permit taps underneath them.
        val prefs = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
        val x = prefs.getInt(TemplateOverlayService.KEY_CONTROL_X, -1)
        val y = prefs.getInt(TemplateOverlayService.KEY_CONTROL_Y, -1)
        val width = prefs.getInt(TemplateOverlayService.KEY_CONTROL_WIDTH, 0)
        val height = prefs.getInt(TemplateOverlayService.KEY_CONTROL_HEIGHT, 0)
        if (x < 0 || y < 0 || width <= 0 || height <= 0) return false
        return point.x >= x && point.x <= x + width &&
            point.y >= y && point.y <= y + height
    }

    private fun isTelegramForeground(): Boolean {
        val root = rootInActiveWindow ?: return false
        val activePackage = root.packageName?.toString()?.lowercase().orEmpty()
        return activePackage.contains("telegram")
    }

    private fun sampleAt(bitmap: Bitmap, x: Int, y: Int): app.pix.model.RgbSample {
        val color = bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
        return app.pix.model.RgbSample(
            android.graphics.Color.red(color),
            android.graphics.Color.green(color),
            android.graphics.Color.blue(color)
        )
    }

    private fun pauseDrawing(message: String) {
        running = false
        paused = true
        cancelNext()
        toast(message)
    }

    private fun stopDrawing() {
        running = false
        paused = false
        cancelNext()
        currentCell = 0
        currentPhase = CellPhase.CHECK_CELL
        pendingTargetHex = null
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, 0)
            .putInt(PROGRESS_PHASE, CellPhase.CHECK_CELL.value)
            .remove(PROGRESS_TARGET_HEX)
            .apply()
        toast("Расстановка остановлена. Прогресс сброшен.")
    }

    private fun saveProgressState() {
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, currentCell)
            .putInt(PROGRESS_PHASE, currentPhase.value)
            .putString(PROGRESS_TARGET_HEX, pendingTargetHex)
            .apply()
    }

    private fun cancelNext() {
        nextCellRunnable?.let(handler::removeCallbacks)
        nextCellRunnable = null
    }

    private fun toast(message: String) {
        handler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    companion object {
        const val ACTION_START_DRAW = "app.pix.automation.START_DRAW"
        const val ACTION_PAUSE_DRAW = "app.pix.automation.PAUSE_DRAW"
        const val ACTION_STOP_DRAW = "app.pix.automation.STOP_DRAW"

        const val PROGRESS_PREFS = "pix_drawing_progress"
        const val PROGRESS_CELL = "current_cell"
        const val PROGRESS_PHASE = "current_phase"
        const val PROGRESS_TARGET_HEX = "pending_target_hex"

        private const val TEMPLATE_FILE_NAME = "pixel-template.png"
        private const val GUIDE_HIDE_DELAY_MS = 100L
        private const val UI_SETTLE_MS = 260L
        private const val TAP_DURATION_MS = 75L
        private const val PIXEL_INTERVAL_MS = 5_000L
    }

    private enum class CellPhase(val value: Int) {
        CHECK_CELL(0),
        BOARD_CELL_SELECTED(1),
        PALETTE_OPEN(2),
        COLOR_CHOSEN(3),
        PLACEMENT_SUBMITTED(4);

        companion object {
            fun from(value: Int): CellPhase =
                entries.firstOrNull { it.value == value } ?: CHECK_CELL
        }
    }

    private object BitmapFactoryCompat {
        fun decode(path: String): Bitmap? =
            android.graphics.BitmapFactory.decodeFile(path)
    }
}
