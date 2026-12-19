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
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import app.pix.model.BoardCellKey
import app.pix.automation.BoardScaleCalibrator
import app.pix.model.BoardColorRecognition
import app.pix.model.PaletteRecognition
import app.pix.model.PixelDrawOrder
import app.pix.model.PixelDrawOrderStore
import app.pix.model.PixelPalette
import app.pix.overlay.TemplateOverlayService
import java.util.concurrent.Executor
import kotlin.math.roundToInt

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
    private var skippedCells = 0
    private var currentPhase = CellPhase.CHECK_CELL
    private var pendingTargetHex: String? = null
    private var guardMode = false
    private var stopAfterCurrentCell = false
    private var guardPassActive = false
    private val guardMismatchCells = java.util.ArrayDeque<Int>()
    private var targetHexByCell: Array<String>? = null
    // currentCell is a position in this precomputed route, not a row-major index.
    private var drawOrder = IntArray(0)
    private var drawOrderFingerprint = 0
    private var gridWidth = 0
    private var gridHeight = 0
    private var guideX = 0
    private var guideY = 0
    private var guideWidth = 0
    private var guideHeight = 0
    private var templateBitmap: Bitmap? = null
    private var nextCellRunnable: Runnable? = null
    private var lastScreenshotRequestAtMs = 0L
    private var screenshotInFlight = false

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_START_DRAW -> startDrawing()
                ACTION_STOP_DRAW -> stopDrawing()
                ACTION_TOGGLE_GUARD -> toggleGuardMode()
                ACTION_CALIBRATE_SCALE -> calibrateScale()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction(ACTION_START_DRAW)
            addAction(ACTION_STOP_DRAW)
            addAction(ACTION_TOGGLE_GUARD)
            addAction(ACTION_CALIBRATE_SCALE)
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

    private fun toggleGuardMode() {
        if (!guardMode) {
            guardMode = true
            stopAfterCurrentCell = false
            guardPassActive = false
            guardMismatchCells.clear()
            toast("Защита включена. Pix будет непрерывно проверять и исправлять шаблон.")
            if (!running) startDrawing()
        } else {
            guardMode = false
            guardPassActive = false
            guardMismatchCells.clear()
            if (running) {
                stopAfterCurrentCell = true
                toast("Защита выключена. Pix завершит текущий пиксель и остановит проверку.")
            } else {
                stopAfterCurrentCell = false
                toast("Защита выключена.")
            }
        }
    }


    /**
     * One-shot scale calibration. It never places pixels or changes the
     * template geometry; it compares the prepared overlay's cell dimensions
     * with the measured pitch of the user's 2×2 marker on the game board.
     */
    private fun calibrateScale() {
        if (running) {
            toast("Сначала остановите рисование или защиту, затем проверьте масштаб.")
            return
        }

        val prefs = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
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
            toast("Сначала подготовьте и откройте шаблон.")
            return
        }

        running = true
        paused = false
        toast("Ищу калибровочный узор 2×2 на игровом поле…")
        captureWithGuideHidden { screen ->
            if (!running || paused) {
                screen.recycle()
                return@captureWithGuideHidden
            }

            val size = GameUiProfile.ScreenSize(screen.width, screen.height)
            val bounds = GameUiProfile.calibrationSearchRect(size)
            val pixels = IntArray(screen.width * screen.height)
            screen.getPixels(pixels, 0, screen.width, 0, 0, screen.width, screen.height)
            val detection = BoardScaleCalibrator.detect(
                screen.width,
                screen.height,
                pixels,
                BoardScaleCalibrator.Bounds(bounds.left, bounds.top, bounds.width, bounds.height)
            )
            screen.recycle()

            running = false
            paused = false
            when (detection) {
                BoardScaleCalibrator.Detection.NotFound -> toast(
                    "Калибровочный узор 2×2 не найден. Проверьте порядок цветов и чёрную рамку " +
                        "шириной не менее одной клетки со всех сторон."
                )
                BoardScaleCalibrator.Detection.Ambiguous -> toast(
                    "Найдено несколько калибровочных узоров 2×2. Оставьте на поле только один."
                )
                is BoardScaleCalibrator.Detection.Found -> {
                    val marker = detection.marker
                    val templateCellWidth = guideWidth.toDouble() / gridWidth
                    val templateCellHeight = guideHeight.toDouble() / gridHeight
                    val advice = BoardScaleCalibrator.compare(
                        templateCellWidth,
                        templateCellHeight,
                        marker.cellWidth,
                        marker.cellHeight
                    )
                    val templateSize = String.format(
                        java.util.Locale.US, "%.1f×%.1f",
                        templateCellWidth, templateCellHeight
                    )
                    val gameSize = String.format(
                        java.util.Locale.US, "%.1f×%.1f",
                        marker.cellWidth, marker.cellHeight
                    )
                    when (advice) {
                        BoardScaleCalibrator.Advice.SHRINK_MAP -> toast(
                            "Уменьшите карту. Клетка шаблона $templateSize px; игровая клетка $gameSize px."
                        )
                        BoardScaleCalibrator.Advice.ENLARGE_MAP -> toast(
                            "Увеличьте карту. Клетка шаблона $templateSize px; игровая клетка $gameSize px."
                        )
                        BoardScaleCalibrator.Advice.MATCH -> toast(
                            "Масштаб совпадает. Шаблон $templateSize px; игровая клетка $gameSize px."
                        )
                        BoardScaleCalibrator.Advice.CHECK_PROPORTIONS -> toast(
                            "Размеры по горизонтали и вертикали различаются. Проверьте пропорции шаблона и карты."
                        )
                    }
                }
            }
        }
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

        // Read one center pixel from each already-quantized template cell.
        // The palette bitmap contains exact swatch colors, so this is faster
        // than averaging each cell again and also supplies the route checksum.
        val templateColors = readTemplatePalette(bitmap)
        drawOrderFingerprint = PixelDrawOrder.fingerprint(gridWidth, gridHeight, templateColors)
        val routeFile = java.io.File(filesDir, DRAW_ORDER_FILE_NAME)
        val savedOrder = PixelDrawOrderStore.read(routeFile, gridWidth, gridHeight)
        drawOrder = if (savedOrder != null &&
            savedOrder.fingerprint == drawOrderFingerprint &&
            PixelDrawOrder.isValid(savedOrder.indices, gridWidth * gridHeight)
        ) {
            savedOrder.indices
        } else {
            PixelDrawOrder.create(gridWidth, gridHeight, templateColors).also { order ->
                PixelDrawOrderStore.write(
                    routeFile, gridWidth, gridHeight, drawOrderFingerprint, order
                )
            }
        }
        targetHexByCell = templateColors
        guardPassActive = false
        guardMismatchCells.clear()

        val progress = getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE)
        val savedFingerprint = progress.getInt(PROGRESS_ORDER_FINGERPRINT, Int.MIN_VALUE)
        if (savedFingerprint != drawOrderFingerprint) {
            // Progress from the previous row-major algorithm (or another art)
            // cannot be reused with this route.
            currentCell = 0
            currentPhase = CellPhase.CHECK_CELL
            pendingTargetHex = null
            progress.edit()
                .putInt(PROGRESS_CELL, 0)
                .putInt(PROGRESS_PHASE, CellPhase.CHECK_CELL.value)
                .putInt(PROGRESS_ORDER_FINGERPRINT, drawOrderFingerprint)
                .remove(PROGRESS_TARGET_HEX)
                .apply()
        } else {
            currentCell = progress.getInt(PROGRESS_CELL, 0).coerceIn(0, gridWidth * gridHeight)
            currentPhase = CellPhase.from(progress.getInt(PROGRESS_PHASE, CellPhase.CHECK_CELL.value))
            pendingTargetHex = progress.getString(PROGRESS_TARGET_HEX, null)
        }
        if (currentCell == 0) skippedCells = 0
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
            val isPaletteOpen = GameUiProfile.paletteOpen(screen)
            if (!isPaletteOpen && !GameUiProfile.isPixelBattleScreen(screen)) {
                val diagnostic = GameUiProfile.diagnostics(screen)
                screen.recycle()
                pauseDrawing("Не распознан Pixel Battle. $diagnostic")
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
            val hasDrawableCells = validateAllCellPositions(screen.width, screen.height)
            screen.recycle()
            if (!hasDrawableCells) {
                pauseDrawing("Все клетки шаблона попадают на запрещённые области. Переместите шаблон или панель Pix.")
                return@captureWithGuideHidden
            }
            toast("Экран распознан. Шаблон проверен; начинаю с клетки ${currentCell + 1}.")
            processNextCell()
        }
    }

    /**
     * A template may cross a HUD or a floating control. Only those individual
     * cells are blocked; they must not prevent drawing every other safe cell.
     */
    private fun validateAllCellPositions(screenWidth: Int, screenHeight: Int): Boolean {
        val size = GameUiProfile.ScreenSize(screenWidth, screenHeight)
        for (row in 0 until gridHeight) {
            for (column in 0 until gridWidth) {
                val point = cellCenter(column, row)
                if (GameUiProfile.isSafeBoardTap(point, size) &&
                    !isControlPanelOverlapping(point)
                ) return true
            }
        }
        return false
    }

    private fun processNextCell() {
        if (!running || paused) return
        if (stopAfterCurrentCell) {
            stopGuardAfterCurrentCell()
            return
        }
        if (guardMode && currentPhase == CellPhase.CHECK_CELL && !guardPassActive) {
            scanGuardPass()
            return
        }
        if (currentPhase != CellPhase.CHECK_CELL) {
            continueCurrentCell()
            return
        }
        val total = gridWidth * gridHeight
        if (currentCell >= total) {
            running = false
            toast("Готово! Пропущено клеток из-за интерфейса: $skippedCells.")
            return
        }

        val flatCellIndex = drawOrder.getOrNull(currentCell) ?: run {
            pauseDrawing("Не удалось прочитать маршрут пикселизации.")
            return
        }
        val cellX = flatCellIndex % gridWidth
        val cellY = flatCellIndex / gridWidth
        captureWithGuideHidden { screen ->
            if (!running || paused) {
                screen.recycle()
                return@captureWithGuideHidden
            }

            val size = GameUiProfile.ScreenSize(screen.width, screen.height)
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
                skipCurrentCell()
                return@captureWithGuideHidden
            }

            val recognition = recognizeCellAt(screen, cellX, cellY)
            screen.recycle()
            handleCurrentCellRecognition(
                cellX, cellY, point, size, recognition, retryAttempt = 0
            )
        }
    }

    private fun handleCurrentCellRecognition(
        cellX: Int,
        cellY: Int,
        point: GameUiProfile.ScreenPoint,
        size: GameUiProfile.ScreenSize,
        recognition: PaletteRecognition,
        retryAttempt: Int
    ) {
        val currentHex: String? = when (recognition) {
            is PaletteRecognition.Exact -> recognition.hex
            PaletteRecognition.EmptyCanvas -> null
            is PaletteRecognition.Darkened, is PaletteRecognition.Unknown -> {
                if (retryAttempt < MAX_CELL_COLOR_RETRIES) {
                    publishAutomationStatus(
                        "Цвет клетки (${cellX + 1}, ${cellY + 1}) распознан неуверенно. " +
                            "Повторная проверка ${retryAttempt + 1}/$MAX_CELL_COLOR_RETRIES…"
                    )
                    handler.postDelayed({
                        retryCurrentCellRecognition(cellX, cellY, retryAttempt + 1)
                    }, CELL_COLOR_RECHECK_DELAY_MS)
                } else {
                    val reason = when (recognition) {
                        is PaletteRecognition.Darkened -> "Клетка остаётся затемнённой."
                        is PaletteRecognition.Unknown -> "Цвет клетки остаётся нераспознанным."
                        else -> "Цвет клетки не удалось проверить."
                    }
                    pauseDrawing(
                        "$reason Координаты: x=${cellX + 1}, y=${cellY + 1}. " +
                            "Проверьте совмещение шаблона и масштаб."
                    )
                }
                return
            }
        }

        val targetHex = targetColorForCell(cellX, cellY) ?: run {
            pauseDrawing("Не удалось прочитать изображение шаблона.")
            return
        }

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

    private fun retryCurrentCellRecognition(cellX: Int, cellY: Int, retryAttempt: Int) {
        if (!running || paused) return
        captureWithGuideHidden { screen ->
            if (!running || paused) {
                screen.recycle()
                return@captureWithGuideHidden
            }
            if (GameUiProfile.paletteOpen(screen)) {
                screen.recycle()
                pauseDrawing("Защита приостановлена: закройте палитру Pixel Battle.")
                return@captureWithGuideHidden
            }
            if (!GameUiProfile.isPixelBattleScreen(screen)) {
                val diagnostic = GameUiProfile.diagnostics(screen)
                screen.recycle()
                pauseDrawing("Не распознан Pixel Battle. $diagnostic")
                return@captureWithGuideHidden
            }

            val point = cellCenter(cellX, cellY)
            val size = GameUiProfile.ScreenSize(screen.width, screen.height)
            if (!GameUiProfile.isSafeBoardTap(point, size) || isControlPanelOverlapping(point)) {
                screen.recycle()
                skipCurrentCell()
                return@captureWithGuideHidden
            }
            val recognition = recognizeCellAt(screen, cellX, cellY)
            screen.recycle()
            handleCurrentCellRecognition(cellX, cellY, point, size, recognition, retryAttempt)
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
            val isPalette = GameUiProfile.paletteOpen(screen)
            screen.recycle()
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
            val paletteStillOpen = GameUiProfile.paletteOpen(screen)
            val placeVisible = GameUiProfile.placeButtonVisible(screen)
            screen.recycle()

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
            val paletteStillOpen = GameUiProfile.paletteOpen(screen)
            val placeVisible = GameUiProfile.placeButtonVisible(screen)
            screen.recycle()
            if (paletteStillOpen || !placeVisible) {
                pauseDrawing("Кнопка «ПОСТАВИТЬ» не распознана после закрытия палитры.")
            } else {
                tapPlace(size)
            }
        }
    }

    private fun tapPlace(size: GameUiProfile.ScreenSize) {
        tap(GameUiProfile.placeButton(size)) {
            // The game can keep the button disabled for longer than five seconds.
            // Advance only after the button visibly leaves its busy state and
            // returns to the active #E50914 color.
            waitForPlaceButtonReady(observedBusy = false, polls = 0)
        }
    }

    private fun waitForPlaceButtonReady(observedBusy: Boolean, polls: Int) {
        if (!running || paused) return
        if (polls >= MAX_PLACE_BUTTON_POLLS) {
            pauseDrawing("Кнопка «ПОСТАВИТЬ» не вернулась к активному цвету #E50914. Проверьте Pixel Battle и нажмите ▶ для повтора.")
            return
        }

        captureWithGuideHidden { screen ->
            val isReady = GameUiProfile.placeButtonReady(screen)
            screen.recycle()

            when {
                !isReady -> {
                    if (polls % 5 == 0) toast("Pixel Battle обрабатывает пиксель. Жду кнопку «ПОСТАВИТЬ»…")
                    handler.postDelayed({
                        waitForPlaceButtonReady(observedBusy = true, polls = polls + 1)
                    }, PLACE_BUTTON_POLL_INTERVAL_MS)
                }
                observedBusy -> {
                    publishAutomationStatus("Кнопка «ПОСТАВИТЬ» активна. Перехожу к следующему пикселю.")
                    finishCellAndScheduleNext()
                }
                else -> {
                    // A very fast response may complete between two captures.
                    // Require observing the busy state to avoid double placing.
                    handler.postDelayed({
                        waitForPlaceButtonReady(observedBusy = false, polls = polls + 1)
                    }, PLACE_BUTTON_POLL_INTERVAL_MS)
                }
            }
        }
    }

    private fun selectBoardCell(
        point: GameUiProfile.ScreenPoint,
        onSelected: () -> Unit
    ) {
        tap(point, onSelected)
    }

    private fun skipCurrentCell() {
        skippedCells++
        if (guardMode && guardPassActive) {
            advanceGuardPass()
            return
        }
        currentCell++
        currentPhase = CellPhase.CHECK_CELL
        pendingTargetHex = null
        saveProgressState()
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, currentCell)
            .apply()
        handler.post { processNextCell() }
    }

    private fun finishCellAndScheduleNext() {
        currentPhase = CellPhase.CHECK_CELL
        pendingTargetHex = null

        if (guardMode && guardPassActive) {
            advanceGuardPass()
            return
        }

        currentCell++
        saveProgressState()
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, currentCell)
            .apply()

        if (stopAfterCurrentCell) {
            stopGuardAfterCurrentCell()
            return
        }

        scheduleNextCell()
    }

    /**
     * A guard pass has already checked every board cell in one screenshot.
     * Process only the cells found to be incorrect, then request one fresh
     * screenshot for the next whole-board verification pass.
     */
    private fun advanceGuardPass() {
        currentPhase = CellPhase.CHECK_CELL
        pendingTargetHex = null
        if (guardMismatchCells.isNotEmpty()) {
            currentCell = guardMismatchCells.removeFirst()
            saveProgressState()
            scheduleNextCell()
        } else {
            guardPassActive = false
            currentCell = 0
            saveProgressState()
            cancelNext()
            nextCellRunnable = Runnable {
                nextCellRunnable = null
                processNextCell()
            }.also { handler.post(it) }
        }
    }

    private fun scheduleNextCell() {
        cancelNext()
        nextCellRunnable = Runnable {
            nextCellRunnable = null
            processNextCell()
        }.also { handler.post(it) }
    }

    private fun readTemplatePalette(bitmap: Bitmap): Array<String> {
        val paletteByArgb = PixelPalette.colors.associate { it.color to it.hex }
        return Array(gridWidth * gridHeight) { index ->
            val cellX = index % gridWidth
            val cellY = index / gridWidth
            val x = ((cellX + 0.5) * bitmap.width / gridWidth)
                .toInt().coerceIn(0, bitmap.width - 1)
            val y = ((cellY + 0.5) * bitmap.height / gridHeight)
                .toInt().coerceIn(0, bitmap.height - 1)
            val color = bitmap.getPixel(x, y)
            paletteByArgb[color] ?: PixelPalette.nearest(color).hex
        }
    }

    private fun targetColorForCell(cellX: Int, cellY: Int): String? {
        val index = cellY * gridWidth + cellX
        return targetHexByCell?.getOrNull(index)
    }

    private fun scanGuardPass(retryAttempt: Int = 0) {
        if (!running || paused) return
        captureWithGuideHidden { screen ->
            if (!running || paused) {
                screen.recycle()
                return@captureWithGuideHidden
            }
            val size = GameUiProfile.ScreenSize(screen.width, screen.height)
            if (GameUiProfile.paletteOpen(screen)) {
                screen.recycle()
                pauseDrawing("Защита приостановлена: закройте палитру Pixel Battle.")
                return@captureWithGuideHidden
            }
            if (!GameUiProfile.isPixelBattleScreen(screen)) {
                val diagnostic = GameUiProfile.diagnostics(screen)
                screen.recycle()
                pauseDrawing("Защита не распознала Pixel Battle. $diagnostic")
                return@captureWithGuideHidden
            }
            if (stopAfterCurrentCell) {
                screen.recycle()
                stopGuardAfterCurrentCell()
                return@captureWithGuideHidden
            }

            guardMismatchCells.clear()
            var blocked = 0
            var problem: String? = null
            var problemCellX = -1
            var problemCellY = -1
            val total = gridWidth * gridHeight
            for (position in 0 until total) {
                val index = drawOrder[position]
                val cellX = index % gridWidth
                val cellY = index / gridWidth
                val point = cellCenter(cellX, cellY)
                if (!GameUiProfile.isSafeBoardTap(point, size) ||
                    isControlPanelOverlapping(point)
                ) {
                    blocked++
                    continue
                }

                val current = when (val recognized = recognizeCellAt(screen, cellX, cellY)) {
                    is PaletteRecognition.Exact -> recognized.hex
                    PaletteRecognition.EmptyCanvas -> null
                    is PaletteRecognition.Darkened -> {
                        problem = "Клетка затемнена и не распознана надёжно."
                        problemCellX = cellX
                        problemCellY = cellY
                        null
                    }
                    is PaletteRecognition.Unknown -> {
                        problem = "Цвет клетки не распознан надёжно."
                        problemCellX = cellX
                        problemCellY = cellY
                        null
                    }
                }
                if (problem != null) break

                val target = targetColorForCell(cellX, cellY)
                if (!current.equals(target, ignoreCase = true)) {
                    guardMismatchCells.addLast(position)
                }
            }
            screen.recycle()

            if (!running || paused) return@captureWithGuideHidden
            if (problem != null) {
                guardMismatchCells.clear()
                if (retryAttempt < MAX_CELL_COLOR_RETRIES) {
                    publishAutomationStatus(
                        "$problem Проверяю поле повторно: " +
                            "${retryAttempt + 1}/$MAX_CELL_COLOR_RETRIES…"
                    )
                    handler.postDelayed({
                        scanGuardPass(retryAttempt + 1)
                    }, CELL_COLOR_RECHECK_DELAY_MS)
                } else {
                    pauseDrawing(
                        "$problem Координаты: x=${problemCellX + 1}, y=${problemCellY + 1}. " +
                            "Проверьте совмещение шаблона и масштаб."
                    )
                }
                return@captureWithGuideHidden
            }

            skippedCells = blocked
            currentPhase = CellPhase.CHECK_CELL
            pendingTargetHex = null
            if (guardMismatchCells.isEmpty()) {
                guardPassActive = false
                currentCell = 0
                saveProgressState()
                publishAutomationStatus("Защита активна: все доступные пиксели совпадают. Продолжаю проверку.")
                cancelNext()
                nextCellRunnable = Runnable {
                    nextCellRunnable = null
                    processNextCell()
                }.also { handler.post(it) }
            } else {
                guardPassActive = true
                currentCell = guardMismatchCells.removeFirst()
                saveProgressState()
                processNextCell()
            }
        }
    }

    private fun stopGuardAfterCurrentCell() {
        stopAfterCurrentCell = false
        guardPassActive = false
        guardMismatchCells.clear()
        running = false
        paused = false
        toast("Защита выключена. Проверка остановлена.")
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
            requestScreenshotWithRetry(callback, 0)
        }, GUIDE_HIDE_DELAY_MS)
    }

    /**
     * Android reports ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (3) when
     * consecutive AccessibilityService screenshots are requested too close
     * together. Retry that specific transient error instead of stopping Pix.
     * Keep the guide hidden while waiting so it cannot contaminate the sample.
     */
    private fun requestScreenshotWithRetry(
        callback: (Bitmap) -> Unit,
        retryAttempt: Int
    ) {
        if (!running || paused) {
            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
            return
        }

        // Accessibility screenshots are rate-limited by Android. Space requests
        // proactively so Pix does not repeatedly trigger error code 3.
        if (screenshotInFlight) {
            handler.postDelayed({
                requestScreenshotWithRetry(callback, retryAttempt)
            }, SCREENSHOT_IN_FLIGHT_RECHECK_MS)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val waitForLimit = if (lastScreenshotRequestAtMs == 0L) {
            0L
        } else {
            MIN_SCREENSHOT_INTERVAL_MS - (now - lastScreenshotRequestAtMs)
        }
        if (waitForLimit > 0L) {
            handler.postDelayed({
                requestScreenshotWithRetry(callback, retryAttempt)
            }, waitForLimit)
            return
        }

        lastScreenshotRequestAtMs = now
        screenshotInFlight = true
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        screenshotInFlight = false
                        val buffer: HardwareBuffer = screenshot.hardwareBuffer
                        val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        val bitmap = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        buffer.close()
                        sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                        if (bitmap == null) {
                            pauseDrawing("Не удалось прочитать экран Pixel Battle.")
                        } else {
                            try {
                                callback(bitmap)
                            } catch (error: Exception) {
                                bitmap.recycle()
                                pauseDrawing("Pix остановил запуск из-за ошибки обработки кадра: ${error.message ?: error.javaClass.simpleName}")
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        screenshotInFlight = false
                        if (errorCode == 3) {
                            val retryDelay = screenshotRetryDelayMs(retryAttempt)
                            publishAutomationStatus(
                                "Android временно ограничил частоту снимков. " +
                                    "Следующая попытка через ${retryDelay / 1000.0} с…"
                            )
                            handler.postDelayed({
                                requestScreenshotWithRetry(callback, retryAttempt + 1)
                            }, retryDelay)
                        } else {
                            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                            pauseDrawing("Android не разрешил проверить экран (код $errorCode).")
                        }
                    }
                }
            )
        } catch (error: Exception) {
            screenshotInFlight = false
            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
            pauseDrawing("Ошибка чтения экрана: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun screenshotRetryDelayMs(retryAttempt: Int): Long {
        val multiplier = 1L shl retryAttempt.coerceIn(0, 3)
        return (SCREENSHOT_RETRY_BASE_DELAY_MS * multiplier)
            .coerceAtMost(SCREENSHOT_RETRY_MAX_DELAY_MS)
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

    /**
     * Samples the center and four inner diagonal points of one logical cell.
     * Offsets are capped so even a small cell is never sampled outside its
     * own rectangle.
     */
    private fun recognizeCellAt(
        bitmap: Bitmap,
        cellX: Int,
        cellY: Int
    ): PaletteRecognition {
        val center = cellCenter(cellX, cellY)
        val cellWidth = guideWidth.toFloat() / gridWidth
        val cellHeight = guideHeight.toFloat() / gridHeight
        val maxOffsetX = ((cellWidth - 1f) / 2f).coerceAtLeast(0f).toInt()
        val maxOffsetY = ((cellHeight - 1f) / 2f).coerceAtLeast(0f).toInt()
        val offsetX = (cellWidth * CELL_SAMPLE_OFFSET_RATIO).roundToInt()
            .coerceAtMost(maxOffsetX)
        val offsetY = (cellHeight * CELL_SAMPLE_OFFSET_RATIO).roundToInt()
            .coerceAtMost(maxOffsetY)
        val centerX = center.x.roundToInt()
        val centerY = center.y.roundToInt()
        val offsets = arrayOf(
            0 to 0,
            -offsetX to -offsetY,
            offsetX to -offsetY,
            -offsetX to offsetY,
            offsetX to offsetY
        )
        val samples = offsets.map { (dx, dy) ->
            sampleAt(bitmap, centerX + dx, centerY + dy)
        }
        return BoardColorRecognition.recognize(samples)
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
        if (!guardMode) stopAfterCurrentCell = false
        guardPassActive = false
        guardMismatchCells.clear()
        cancelNext()
        toast(message)
    }

    private fun stopDrawing() {
        running = false
        paused = false
        guardMode = false
        stopAfterCurrentCell = false
        guardPassActive = false
        guardMismatchCells.clear()
        cancelNext()
        currentCell = 0
        skippedCells = 0
        currentPhase = CellPhase.CHECK_CELL
        pendingTargetHex = null
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, 0)
            .putInt(PROGRESS_PHASE, CellPhase.CHECK_CELL.value)
            .putInt(PROGRESS_ORDER_FINGERPRINT, drawOrderFingerprint)
            .remove(PROGRESS_TARGET_HEX)
            .apply()
        toast("Расстановка остановлена. Прогресс сброшен.")
    }

    private fun saveProgressState() {
        getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE).edit()
            .putInt(PROGRESS_CELL, currentCell)
            .putInt(PROGRESS_PHASE, currentPhase.value)
            .putInt(PROGRESS_ORDER_FINGERPRINT, drawOrderFingerprint)
            .putString(PROGRESS_TARGET_HEX, pendingTargetHex)
            .apply()
    }

    private fun cancelNext() {
        nextCellRunnable?.let(handler::removeCallbacks)
        nextCellRunnable = null
    }

    private fun publishAutomationStatus(message: String) {
        // The floating toolbar remains visible while screenshot colors are checked.
        sendBroadcast(
            Intent(TemplateOverlayService.ACTION_AUTOMATION_STATUS)
                .setPackage(packageName)
                .putExtra(TemplateOverlayService.EXTRA_AUTOMATION_STATUS, message)
                .putExtra(TemplateOverlayService.EXTRA_GUARD_ACTIVE, guardMode)
        )
    }

    private fun toast(message: String) {
        // Keep the result visible on the floating toolbar after the short toast
        // disappears. This is especially important when Start is rejected by
        // screen recognition or a safety check.
        publishAutomationStatus(message)
        handler.post { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    companion object {
        const val ACTION_START_DRAW = "app.pix.automation.START_DRAW"
        const val ACTION_STOP_DRAW = "app.pix.automation.STOP_DRAW"
        const val ACTION_TOGGLE_GUARD = "app.pix.automation.TOGGLE_GUARD"
        const val ACTION_CALIBRATE_SCALE = "app.pix.automation.CALIBRATE_SCALE"

        const val PROGRESS_PREFS = "pix_drawing_progress"
        const val PROGRESS_CELL = "current_cell"
        const val PROGRESS_PHASE = "current_phase"
        const val PROGRESS_TARGET_HEX = "pending_target_hex"
        const val PROGRESS_ORDER_FINGERPRINT = "draw_order_fingerprint"

        private const val TEMPLATE_FILE_NAME = "pixel-template.png"
        private const val DRAW_ORDER_FILE_NAME = "pixel-template.order"
        private const val GUIDE_HIDE_DELAY_MS = 80L
        private const val UI_SETTLE_MS = 180L
        private const val TAP_DURATION_MS = 65L
        private const val PLACE_BUTTON_POLL_INTERVAL_MS = 1_000L
        private const val MAX_PLACE_BUTTON_POLLS = 120
        private const val MIN_SCREENSHOT_INTERVAL_MS = 1_050L
        private const val SCREENSHOT_IN_FLIGHT_RECHECK_MS = 100L
        private const val SCREENSHOT_RETRY_BASE_DELAY_MS = 1_200L
        private const val SCREENSHOT_RETRY_MAX_DELAY_MS = 5_000L
        private const val MAX_CELL_COLOR_RETRIES = 2
        private const val CELL_COLOR_RECHECK_DELAY_MS = 250L
        private const val CELL_SAMPLE_OFFSET_RATIO = 0.22f
    }

    private enum class CellPhase(val value: Int) {
        CHECK_CELL(0),
        BOARD_CELL_SELECTED(1),
        PALETTE_OPEN(2),
        COLOR_CHOSEN(3);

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
