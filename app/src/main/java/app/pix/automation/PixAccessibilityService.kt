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
import app.pix.automation.BoardScaleCalibrator
import app.pix.model.BoardColorRecognition
import app.pix.model.PaletteRecognition
import app.pix.model.PixelDrawOrder
import app.pix.model.PixelDrawOrderStore
import app.pix.model.PixelPalette
import app.pix.overlay.TemplateOverlayService
import kotlin.math.roundToInt

/**
 * Accessibility is used for user-visible taps and one-shot screen inspection.
 * No continuous screen stream or manual streamed-screen calibration is used.
 */
class PixAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private var commandReceiverRegistered = false
    private var running = false
    private var interfaceScanInProgress = false
    // Invalidates delayed screenshot/gesture callbacks after stop, pause or a new run.
    private var automationSessionId = 0L
    private var paused = false
    private var alignmentInProgress = false
    private var startAfterAlignment = false
    private var automationRequested = false
    private var automationDrawing = false
    private var currentCell = 0
    private var skippedCells = 0
    private var currentPhase = CellPhase.CHECK_CELL
    private var pendingTargetHex: String? = null
    private var guardMode = false
    private var stopAfterCurrentCell = false
    private var guardPassActive = false
    private val guardMismatchCells = java.util.ArrayDeque<Int>()
    private val drawingPassCells = java.util.ArrayDeque<Pair<Int, PaletteRecognition>>()
    // Cell indices known to match the template in the most recent full-board scan.
    private val verifiedCorrectCellIndices = mutableSetOf<Int>()
    // A red Place button after a tap is not proof of failure; recheck these cells on the next board scan.
    private val deferredPlacementCellIndices = linkedSetOf<Int>()
    private var drawingPassActive = false
    private var drawingPassRetry = 0
    private var drawingPassScreenSize: GameUiProfile.ScreenSize? = null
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
    private var adaptiveAlignmentCandidate: BoardScaleCalibrator.Alignment? = null
    private var adaptiveAlignmentAgreement = 0
    private var alignmentRollback: AlignmentGeometry? = null

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            try {
                when (intent?.action) {
                    ACTION_START_DRAW -> startDrawing()
                    ACTION_STOP_DRAW -> stopDrawing()
                    ACTION_TOGGLE_GUARD -> toggleGuardMode()
                    ACTION_AUTO_ALIGN_TEMPLATE -> autoAlignTemplate()
                    ACTION_DETECT_BASE_INTERFACE -> detectBaseInterface()
                    ACTION_DETECT_PALETTE -> detectPaletteInterface()
                }
            } catch (error: Exception) {
                pauseDrawing("Pix восстановился после внутренней ошибки: ${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE).edit()
            .putBoolean(SERVICE_CONNECTED, true)
            .putLong(SERVICE_CONNECTED_AT, System.currentTimeMillis())
            .putInt(SERVICE_PROCESS_ID, android.os.Process.myPid())
            .putString(SERVICE_LAST_LIFECYCLE_EVENT, "onServiceConnected")
            .apply()
        val filter = IntentFilter().apply {
            addAction(ACTION_START_DRAW)
            addAction(ACTION_STOP_DRAW)
            addAction(ACTION_TOGGLE_GUARD)
            addAction(ACTION_AUTO_ALIGN_TEMPLATE)
            addAction(ACTION_DETECT_BASE_INTERFACE)
            addAction(ACTION_DETECT_PALETTE)
        }
        if (!commandReceiverRegistered) {
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(commandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(commandReceiver, filter)
                }
                commandReceiverRegistered = true
            } catch (error: Exception) {
                getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(SERVICE_CONNECTED, false)
                    .putString(SERVICE_LAST_LIFECYCLE_EVENT, "Ошибка регистрации команд: ${error.message}")
                    .apply()
                toast("Служба Pix подключилась, но не смогла принять команды. ${error.message ?: ""}")
                return
            }
        }
        toast("Pix готов к управлению Pixel Battle")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() {
        getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE).edit()
            .putLong(SERVICE_LAST_INTERRUPT_AT, System.currentTimeMillis())
            .putString(SERVICE_LAST_LIFECYCLE_EVENT, "onInterrupt: Android прервал работу службы")
            .apply()
        pauseDrawing("Управление прервано Android")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        automationSessionId++
        getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE).edit()
            .putBoolean(SERVICE_CONNECTED, false)
            .putLong(SERVICE_DISCONNECTED_AT, System.currentTimeMillis())
            .putString(SERVICE_LAST_LIFECYCLE_EVENT, "onUnbind: Android отключил службу")
            .apply()
        running = false
        alignmentInProgress = false
        startAfterAlignment = false
        automationRequested = false
        automationDrawing = false
        cancelNext()
        sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
        publishAutomationStatus("Служба специальных возможностей отключена Android. Проверьте её состояние в настройках.")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        getSharedPreferences(SERVICE_STATE_PREFS, MODE_PRIVATE).edit()
            .putBoolean(SERVICE_CONNECTED, false)
            .putLong(SERVICE_DISCONNECTED_AT, System.currentTimeMillis())
            .putString(SERVICE_LAST_LIFECYCLE_EVENT, "onDestroy: служба завершена")
            .apply()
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
            drawingPassActive = false
            drawingPassCells.clear()
            automationRequested = true
            automationDrawing = false
            if (alignmentInProgress) {
                startAfterAlignment = true
                toast("Защита включена. После автоматического совмещения начну проверять и исправлять поле.")
            } else {
                toast("Защита включена. Pix будет непрерывно проверять и исправлять шаблон.")
                if (!running) startDrawing()
            }
        } else {
            guardMode = false
            guardPassActive = false
            guardMismatchCells.clear()
            drawingPassActive = false
            drawingPassCells.clear()
            if (alignmentInProgress) {
                startAfterAlignment = false
                automationRequested = false
                automationDrawing = false
                toast("Защита выключена.")
            } else if (running) {
                stopAfterCurrentCell = true
                toast("Защита выключена. Pix завершит текущий пиксель и остановит проверку.")
            } else {
                stopAfterCurrentCell = false
                automationRequested = false
                automationDrawing = false
                toast("Защита выключена.")
            }
        }
    }


    /**
     * The L marker provides a coarse anchor and independent X/Y pitch. Two
     * separate screenshots then refine that estimate against repeated canvas
     * boundaries. The best-supported geometry is applied automatically.
     */
    private fun autoAlignTemplate() {
        if (running) {
            toast(if (alignmentInProgress) "Автоматическое совмещение уже выполняется."
                else "Сначала остановите рисование, затем совместите шаблон.")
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

        automationSessionId++
        running = true
        paused = false
        alignmentInProgress = true
        startAfterAlignment = guardMode
        automationRequested = guardMode
        automationDrawing = false
        adaptiveAlignmentCandidate = null
        adaptiveAlignmentAgreement = 0
        alignmentRollback = null
        toast("Ищу маркер 5×5 и уточняю сетку полотна по двум снимкам экрана…")

        captureWithGuideHidden { firstScreen ->
            if (!running || paused) {
                firstScreen.recycle()
                alignmentInProgress = false
                return@captureWithGuideHidden
            }

            val firstSize = GameUiProfile.ScreenSize(firstScreen.width, firstScreen.height)
            val firstSearch = GameUiProfile.calibrationSearchRect(firstSize)
            if (!isValidSearchArea(firstSearch, firstSize)) {
                firstScreen.recycle()
                failAutomaticAlignment("Не удалось определить безопасную область игрового поля.")
                return@captureWithGuideHidden
            }

            val firstPixels = copySearchArea(firstScreen, firstSearch)
            val firstIgnored = calibrationIgnoredAreas(firstSize, firstSearch, prefs)
            val localArea = BoardScaleCalibrator.Bounds(
                0, 0, firstSearch.width, firstSearch.height
            )
            val detection = BoardScaleCalibrator.detectCornerMarker(
                firstSearch.width,
                firstSearch.height,
                firstPixels,
                localArea,
                firstIgnored
            )

            when (detection) {
                BoardScaleCalibrator.Detection.NotFound -> {
                    firstScreen.recycle()
                    failAutomaticAlignment(
                        "Не найден маркер. Нарисуйте на поле угловую букву Г: 5 клеток вверх " +
                            "и 5 вправо одним цветом, с общей угловой клеткой. Другие клетки " +
                            "внутри квадрата 5×5 должны оставаться пустыми."
                    )
                }
                is BoardScaleCalibrator.Detection.Found -> {
                    val marker = detection.alignment
                    val minimumConfidence = minOf(
                        marker.horizontalConfidence, marker.verticalConfidence
                    )
                    if (minimumConfidence < MIN_ALIGNMENT_CONFIDENCE) {
                        firstScreen.recycle()
                        failAutomaticAlignment(
                            "Маркер найден, но его точность недостаточна: " +
                                "X ${(marker.horizontalConfidence * 100).roundToInt()}%, " +
                                "Y ${(marker.verticalConfidence * 100).roundToInt()}%. " +
                                "Проверьте все 9 клеток узора и повторите."
                        )
                        return@captureWithGuideHidden
                    }

                    // Refine from the first frame while the guide is already hidden.
                    val firstRefinement = BoardGridRefiner.refine(
                        firstSearch.width,
                        firstSearch.height,
                        firstPixels,
                        localArea,
                        marker,
                        gridWidth,
                        gridHeight,
                        firstIgnored
                    )
                    val markerOnScreen = marker.copy(
                        leftGridLine = marker.leftGridLine + firstSearch.left,
                        bottomGridLine = marker.bottomGridLine + firstSearch.top
                    )
                    val firstRefinementOnScreen = offsetGridRefinement(
                        firstRefinement, firstSearch.left, firstSearch.top
                    )
                    firstScreen.recycle()

                    publishAutomationStatus(
                        "Маркер найден. Проверяю повторяемость линий сетки по второму снимку…"
                    )
                    captureWithGuideHidden second@{ secondScreen ->
                        if (!running || paused) {
                            secondScreen.recycle()
                            return@second
                        }

                        val secondSize = GameUiProfile.ScreenSize(
                            secondScreen.width, secondScreen.height
                        )
                        val secondSearch = GameUiProfile.calibrationSearchRect(secondSize)
                        val secondRefinementOnScreen =
                            if (secondSize == firstSize &&
                                secondSearch.left == firstSearch.left &&
                                secondSearch.top == firstSearch.top &&
                                secondSearch.width == firstSearch.width &&
                                secondSearch.height == firstSearch.height
                            ) {
                                val secondPixels = copySearchArea(secondScreen, secondSearch)
                                val secondIgnored = calibrationIgnoredAreas(
                                    secondSize, secondSearch, prefs
                                )
                                val secondDetection = BoardScaleCalibrator.detectCornerMarker(
                                    secondSearch.width,
                                    secondSearch.height,
                                    secondPixels,
                                    BoardScaleCalibrator.Bounds(
                                        0, 0, secondSearch.width, secondSearch.height
                                    ),
                                    secondIgnored
                                )
                                val secondMarker = (secondDetection as? BoardScaleCalibrator.Detection.Found)
                                    ?.alignment
                                    ?.takeIf {
                                        minOf(it.horizontalConfidence, it.verticalConfidence) >= MIN_ALIGNMENT_CONFIDENCE &&
                                            markerEstimatesAgree(marker, it)
                                    }

                                if (secondMarker == null) {
                                    secondScreen.recycle()
                                    failAutomaticAlignment(
                                        "Независимый второй снимок не подтвердил положение и шаг Г-образного узора. " +
                                            "Проверьте маркер и повторите калибровку."
                                    )
                                    return@second
                                }

                                val secondLocal = BoardGridRefiner.refine(
                                    secondSearch.width,
                                    secondSearch.height,
                                    secondPixels,
                                    BoardScaleCalibrator.Bounds(
                                        0, 0, secondSearch.width, secondSearch.height
                                    ),
                                    secondMarker,
                                    gridWidth,
                                    gridHeight,
                                    secondIgnored
                                )
                                offsetGridRefinement(
                                    secondLocal, secondSearch.left, secondSearch.top
                                )
                            } else {
                                secondScreen.recycle()
                                failAutomaticAlignment(
                                    "Размер или область игрового поля изменились между контрольными снимками. " +
                                        "Калибровка отменена; повторите её на неподвижном экране."
                                )
                                return@second
                            }
                        secondScreen.recycle()

                        val refined = BoardGridRefiner.combine(
                            markerOnScreen,
                            firstRefinementOnScreen,
                            secondRefinementOnScreen
                        )
                        // Report an axis as refined only when the strict combiner
                        // actually moved it away from the marker estimate.
                        val gridXRefined =
                            kotlin.math.abs(refined.cellWidth - markerOnScreen.cellWidth) > 0.01 ||
                                kotlin.math.abs(refined.leftGridLine - markerOnScreen.leftGridLine) > 0.01
                        val gridYRefined =
                            kotlin.math.abs(refined.cellHeight - markerOnScreen.cellHeight) > 0.01 ||
                                kotlin.math.abs(refined.bottomGridLine - markerOnScreen.bottomGridLine) > 0.01
                        finishAutomaticAlignment(
                            refined, firstSearch, gridXRefined, gridYRefined
                        )
                    }
                }
            }
        }
    }

    private fun markerEstimatesAgree(
        first: BoardScaleCalibrator.Alignment,
        second: BoardScaleCalibrator.Alignment
    ): Boolean =
        kotlin.math.abs(first.cellWidth - second.cellWidth) <= maxOf(0.5, first.cellWidth * 0.08) &&
            kotlin.math.abs(first.cellHeight - second.cellHeight) <= maxOf(0.5, first.cellHeight * 0.08) &&
            kotlin.math.abs(first.leftGridLine - second.leftGridLine) <= maxOf(2.0, first.cellWidth * 0.30) &&
            kotlin.math.abs(first.bottomGridLine - second.bottomGridLine) <= maxOf(2.0, first.cellHeight * 0.30)

    private fun isValidSearchArea(
        area: GameUiProfile.ScreenRect,
        size: GameUiProfile.ScreenSize
    ): Boolean =
        area.left >= 0 && area.top >= 0 &&
            area.width > 0 && area.height > 0 &&
            area.left + area.width <= size.width &&
            area.top + area.height <= size.height

    private fun copySearchArea(
        screen: Bitmap,
        area: GameUiProfile.ScreenRect
    ): IntArray = IntArray(area.width * area.height).also { pixels ->
        screen.getPixels(
            pixels, 0, area.width,
            area.left, area.top, area.width, area.height
        )
    }

    /** Return HUD/control exclusions relative to the cropped board image. */
    private fun calibrationIgnoredAreas(
        size: GameUiProfile.ScreenSize,
        search: GameUiProfile.ScreenRect,
        prefs: android.content.SharedPreferences,
        additionalIgnoredAreas: List<BoardScaleCalibrator.Bounds> = emptyList()
    ): List<BoardScaleCalibrator.Bounds> {
        val absolute = mutableListOf<BoardScaleCalibrator.Bounds>()
        absolute += additionalIgnoredAreas
        val hud = GameUiProfile.coordinateHudRect(size)
        absolute += BoardScaleCalibrator.Bounds(hud.left, hud.top, hud.width, hud.height)

        val controlX = prefs.getInt(TemplateOverlayService.KEY_CONTROL_X, -1)
        val controlY = prefs.getInt(TemplateOverlayService.KEY_CONTROL_Y, -1)
        val controlWidth = prefs.getInt(TemplateOverlayService.KEY_CONTROL_WIDTH, 0)
        val controlHeight = prefs.getInt(TemplateOverlayService.KEY_CONTROL_HEIGHT, 0)
        if (controlX >= 0 && controlY >= 0 && controlWidth > 0 && controlHeight > 0) {
            absolute += BoardScaleCalibrator.Bounds(
                controlX, controlY, controlWidth, controlHeight
            )
        }

        return absolute.mapNotNull { area ->
            val left = maxOf(area.left, search.left)
            val top = maxOf(area.top, search.top)
            val right = minOf(area.rightExclusive, search.left + search.width)
            val bottom = minOf(area.bottomExclusive, search.top + search.height)
            if (right <= left || bottom <= top) null else BoardScaleCalibrator.Bounds(
                left - search.left, top - search.top, right - left, bottom - top
            )
        }
    }

    private fun offsetGridRefinement(
        refinement: BoardGridRefiner.Refinement,
        offsetX: Int,
        offsetY: Int
    ) = BoardGridRefiner.Refinement(
        horizontal = refinement.horizontal?.let {
            it.copy(origin = it.origin + offsetX)
        },
        vertical = refinement.vertical?.let {
            it.copy(origin = it.origin + offsetY)
        }
    )

    private fun finishAutomaticAlignment(
        alignment: BoardScaleCalibrator.Alignment,
        search: GameUiProfile.ScreenRect,
        gridXRefined: Boolean,
        gridYRefined: Boolean
    ) {
        if (!running || paused) return
        val left = alignment.leftGridLine.roundToInt()
        val bottom = alignment.bottomGridLine.roundToInt()
        val width = (alignment.cellWidth * gridWidth).roundToInt()
        val height = (alignment.cellHeight * gridHeight).roundToInt()
        val top = bottom - height
        val fitsBoard = width > 0 && height > 0 &&
            left >= search.left &&
            left + width <= search.left + search.width &&
            top >= search.top &&
            bottom <= search.top + search.height

        if (!fitsBoard) {
            failAutomaticAlignment(
                "Сетка найдена, но шаблон целиком не помещается в видимую область поля. " +
                    "Уменьшите масштаб карты и повторите."
            )
            return
        }
        // Apply provisionally, then verify the visible guide against independent
        // canvas evidence outside the guide rectangle. The result is not final yet.
        alignmentRollback = AlignmentGeometry(guideX, guideY, guideWidth, guideHeight)
        guideX = left
        guideY = top
        guideWidth = width
        guideHeight = height
        sendAlignmentToOverlay(left, top, width, height)
        publishAutomationStatus(
            "Предварительное совмещение применено. Проверяю шаблон отдельным контрольным снимком " +
                "с видимым наложением. Если сетка неразличима на текущем масштабе, " +
                    "проверка использует повторно найденный маркер; видимые границы цветных пикселей " +
                    "по-прежнему уточняют обе оси."
        )

        captureWithGuideVisible { validationScreen ->
            if (!running || paused || !alignmentInProgress) {
                validationScreen.recycle()
                return@captureWithGuideVisible
            }
            val validationSize = GameUiProfile.ScreenSize(
                validationScreen.width, validationScreen.height
            )
            val validationSearch = GameUiProfile.calibrationSearchRect(validationSize)
            if (!isValidSearchArea(validationSearch, validationSize) ||
                validationSearch.left != search.left ||
                validationSearch.top != search.top ||
                validationSearch.width != search.width ||
                validationSearch.height != search.height
            ) {
                validationScreen.recycle()
                failAutomaticAlignment("Контрольный снимок имеет другие размеры или область поля. Калибровка отменена.")
                return@captureWithGuideVisible
            }

            val guideArea = BoardScaleCalibrator.Bounds(
                guideX, guideY, guideWidth, guideHeight
            )
            val validationPixels = copySearchArea(validationScreen, validationSearch)
            val validationPrefs = getSharedPreferences(
                TemplateOverlayService.PREFS_NAME, MODE_PRIVATE
            )
            val validationIgnored = calibrationIgnoredAreas(
                validationSize, validationSearch, validationPrefs,
                additionalIgnoredAreas = listOf(guideArea)
            )
            val localInitial = alignment.copy(
                leftGridLine = alignment.leftGridLine - validationSearch.left,
                bottomGridLine = alignment.bottomGridLine - validationSearch.top
            )
            val localRefinement = BoardGridRefiner.refine(
                validationSearch.width,
                validationSearch.height,
                validationPixels,
                BoardScaleCalibrator.Bounds(
                    0, 0, validationSearch.width, validationSearch.height
                ),
                localInitial,
                gridWidth,
                gridHeight,
                validationIgnored
            )
            val observed = offsetGridRefinement(
                localRefinement, validationSearch.left, validationSearch.top
            )
            validationScreen.recycle()

            // The marker was independently redetected in the second hidden-guide
            // screenshot. Grid evidence from painted-cell transitions is used
            // whenever available, but a grid that is visually indistinguishable
            // at the current zoom must not invalidate an otherwise confirmed marker.
            val verdict = BoardAlignmentValidator.validate(
                alignment,
                observed,
                markerIndependentlyConfirmed = true
            )
            if (!verdict.accepted) {
                failAutomaticAlignment(
                    "Контрольная проверка не подтвердила точное совмещение: ${verdict.reason} " +
                        "Шаблон возвращён к прежнему положению. Проверьте маркер и доступные цветные участки полотна, затем повторите."
                )
                return@captureWithGuideVisible
            }

            alignmentRollback = null
            completeAutomaticAlignment(
                alignment, gridXRefined, gridYRefined,
                "Контрольный снимок с видимым шаблоном подтвердил обе оси: " +
                    "ошибка шага X/Y ${String.format(java.util.Locale.US, "%.2f/%.2f", verdict.horizontalPitchError, verdict.verticalPitchError)} px."
            )
        }
    }

    private fun completeAutomaticAlignment(
        alignment: BoardScaleCalibrator.Alignment,
        gridXRefined: Boolean,
        gridYRefined: Boolean,
        validationDetails: String
    ) {
        running = false
        paused = false
        alignmentInProgress = false
        automationDrawing = false
        automationRequested = guardMode

        val gridDetails = buildString {
            append("Размер клетки ")
            append(String.format(java.util.Locale.US, "%.2f × %.2f px", alignment.cellWidth, alignment.cellHeight))
            append(". Точность маркера X/Y ")
            append("${(alignment.horizontalConfidence * 100).roundToInt()}% / ")
            append("${(alignment.verticalConfidence * 100).roundToInt()}%. ")
            append(validationDetails)
            val gridAxes = mutableListOf<String>()
            if (gridXRefined) gridAxes += "X"
            if (gridYRefined) gridAxes += "Y"
            if (gridAxes.isNotEmpty()) {
                append(" Первичная сетка уточнила оси ")
                append(gridAxes.joinToString("/"))
                append(".")
            }
        }
        toast("Калибровка прошла строгую проверку. $gridDetails")

        if (startAfterAlignment) {
            startAfterAlignment = false
            handler.postDelayed({
                if (!running && !paused) startDrawing()
            }, START_AFTER_ALIGNMENT_DELAY_MS)
        }
    }

    private fun failAutomaticAlignment(message: String) {
        alignmentRollback?.let { previous ->
            guideX = previous.x
            guideY = previous.y
            guideWidth = previous.width
            guideHeight = previous.height
            if (previous.width > 0 && previous.height > 0) {
                sendAlignmentToOverlay(previous.x, previous.y, previous.width, previous.height)
            }
        }
        alignmentRollback = null
        running = false
        paused = false
        alignmentInProgress = false
        startAfterAlignment = false
        automationRequested = false
        automationDrawing = false
        if (guardMode) guardMode = false
        toast(message)
    }

    private fun captureWithGuideVisible(callback: (Bitmap) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            failAutomaticAlignment("Для контрольного снимка требуется Android 11 или новее.")
            return
        }
        // Force the guide out of its collapsed/hidden state so this is genuinely
        // a post-placement frame, not another marker-only screenshot.
        sendBroadcast(
            Intent(TemplateOverlayService.ACTION_EXPAND_GUIDE_FOR_VALIDATION)
                .setPackage(packageName)
        )
        handler.postDelayed({
            if (!isScreenshotFlowActive() || paused || !alignmentInProgress) return@postDelayed
            requestScreenshotWithRetry(callback, 0, observeScreen = false)
        }, GUIDE_VISIBLE_SETTLE_MS)
    }

    private fun sendAlignmentToOverlay(x: Int, y: Int, width: Int, height: Int) {
        sendBroadcast(
            Intent(TemplateOverlayService.ACTION_APPLY_AUTO_ALIGNMENT)
                .setPackage(packageName)
                .putExtra(TemplateOverlayService.EXTRA_ALIGNMENT_X, x)
                .putExtra(TemplateOverlayService.EXTRA_ALIGNMENT_Y, y)
                .putExtra(TemplateOverlayService.EXTRA_ALIGNMENT_WIDTH, width)
                .putExtra(TemplateOverlayService.EXTRA_ALIGNMENT_HEIGHT, height)
        )
    }

    private fun startDrawing() {
        if (running) {
            if (alignmentInProgress) {
                startAfterAlignment = true
                automationRequested = true
                automationDrawing = false
                toast("Запуск поставлен в очередь. Начну закрашивание сразу после совмещения шаблона.")
            } else {
                toast("Pix уже выполняет расстановку")
            }
            return
        }
        automationRequested = true
        automationDrawing = false
        adaptiveAlignmentCandidate = null
        adaptiveAlignmentAgreement = 0

        val prefs = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(TemplateOverlayService.KEY_LOCKED, false)) {
            automationRequested = false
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
            automationRequested = false
            toast("Шаблон ещё не готов. Сначала откройте его поверх игры.")
            return
        }

        val imageFile = java.io.File(filesDir, TEMPLATE_FILE_NAME)
        val bitmap = BitmapFactoryCompat.decode(imageFile.absolutePath)
        if (bitmap == null) {
            automationRequested = false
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
        drawingPassActive = false
        drawingPassCells.clear()

        val progress = getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE)
        val savedFingerprint = progress.getInt(PROGRESS_ORDER_FINGERPRINT, Int.MIN_VALUE)
        if (savedFingerprint != drawOrderFingerprint) {
            // Progress and deferred cells from another template cannot be reused.
            verifiedCorrectCellIndices.clear()
            deferredPlacementCellIndices.clear()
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
        automationSessionId++
        running = true
        paused = false
        automationDrawing = currentPhase != CellPhase.CHECK_CELL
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
        if (!guardMode && currentPhase == CellPhase.CHECK_CELL && !drawingPassActive) {
            scanDrawingPass()
            return
        }
        if (currentPhase != CellPhase.CHECK_CELL) {
            continueCurrentCell()
            return
        }
        val total = gridWidth * gridHeight
        if (currentCell >= total) {
            running = false
            automationRequested = false
            automationDrawing = false
            toast("Готово! Пропущено клеток из-за интерфейса: $skippedCells.")
            return
        }

        if (!guardMode && drawingPassActive) {
            val next = drawingPassCells.pollFirst()
            if (next == null) {
                drawingPassActive = false
                automationDrawing = false
                currentCell = 0
                saveProgressState()
                publishAutomationStatus("Шахматный проход завершён. Повторно проверяю оставшиеся клетки…")
                handler.postDelayed({ processNextCell() }, CELL_COLOR_RECHECK_DELAY_MS)
                return
            }
            val (position, recognition) = next
            currentCell = position
            val flatCellIndex = drawOrder.getOrNull(position) ?: run {
                pauseDrawing("Не удалось прочитать маршрут пикселизации.")
                return
            }
            val cellX = flatCellIndex % gridWidth
            val cellY = flatCellIndex / gridWidth
            val point = cellCenter(cellX, cellY)
            val size = drawingPassScreenSize ?: run {
                pauseDrawing("Не удалось определить размер снимка экрана.")
                return
            }
            if (!GameUiProfile.isSafeBoardTap(point, size) || isControlPanelOverlapping(point)) {
                skippedCells++
                processNextCell()
                return
            }
            handleCurrentCellRecognition(cellX, cellY, point, size, recognition, retryAttempt = 0)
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
                val reason = when (recognition) {
                    is PaletteRecognition.Darkened -> "Клетка затемнена."
                    is PaletteRecognition.Unknown -> "Цвет клетки пока не распознан."
                    else -> "Цвет клетки не удалось проверить."
                }
                if (drawingPassActive && !guardMode) {
                    publishAutomationStatus(
                        "$reason Координаты: x=${cellX + 1}, y=${cellY + 1}. " +
                            "Отложил клетку и продолжаю остальные…"
                    )
                    processNextCell()
                } else if (retryAttempt >= MAX_CELL_RECOGNITION_RETRIES) {
                    publishAutomationStatus(
                        "$reason Координаты: x=${cellX + 1}, y=${cellY + 1}. " +
                            "После ${retryAttempt} повторных проверок клетка отложена; продолжаю работу."
                    )
                    skipCurrentCell()
                } else {
                    publishAutomationStatus(
                        "$reason Координаты: x=${cellX + 1}, y=${cellY + 1}. " +
                            "Повтор распознавания ${retryAttempt + 1}/${MAX_CELL_RECOGNITION_RETRIES}…"
                    )
                    handler.postDelayed({
                        retryCurrentCellRecognition(cellX, cellY, retryAttempt + 1)
                    }, CELL_COLOR_RECHECK_DELAY_MS)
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
            if (!automationDrawing) {
                automationDrawing = true
                automationRequested = true
                publishAutomationStatus("Начинаю закрашивание пикселей…")
            }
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
                        currentPhase = CellPhase.COLOR_CHOSEN
                        saveProgressState()
                        closePaletteIfNeededThenPlace(size)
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

    private fun closePaletteIfNeededThenPlace(
        size: GameUiProfile.ScreenSize,
        retryAttempt: Int = 0
    ) {
        if (!running || paused) return
        captureWithGuideHidden { screen ->
            if (!running || paused) {
                screen.recycle()
                return@captureWithGuideHidden
            }
            val paletteStillOpen = GameUiProfile.paletteOpen(screen)
            val placeVisible = GameUiProfile.placeButtonVisible(screen)
            screen.recycle()

            when {
                paletteStillOpen -> {
                    tap(GameUiProfile.paletteClose(size)) {
                        handler.postDelayed({
                            verifyPlaceAndTap(size, retryAttempt = retryAttempt + 1)
                        }, UI_SETTLE_MS)
                    }
                }
                placeVisible -> tapPlace(size)
                retryAttempt < MAX_PLACE_BUTTON_VISIBILITY_RETRIES -> {
                    publishAutomationStatus(
                        "Палитра закрыта, ожидаю появления кнопки «ПОСТАВИТЬ» " +
                            "(${retryAttempt + 1}/$MAX_PLACE_BUTTON_VISIBILITY_RETRIES)…"
                    )
                    handler.postDelayed({
                        closePaletteIfNeededThenPlace(size, retryAttempt + 1)
                    }, PLACE_BUTTON_VISIBILITY_RETRY_DELAY_MS)
                }
                else -> pauseDrawing(
                    "Не удалось подтвердить закрытие палитры и наличие кнопки «ПОСТАВИТЬ». " +
                        "Проверка повторена $MAX_PLACE_BUTTON_VISIBILITY_RETRIES раза."
                )
            }
        }
    }

    private fun verifyPlaceAndTap(
        size: GameUiProfile.ScreenSize,
        retryAttempt: Int = 0
    ) {
        if (!running || paused) return
        captureWithGuideHidden { screen ->
            if (!running || paused) {
                screen.recycle()
                return@captureWithGuideHidden
            }
            val paletteStillOpen = GameUiProfile.paletteOpen(screen)
            val placeVisible = GameUiProfile.placeButtonVisible(screen)
            screen.recycle()
            when {
                paletteStillOpen -> {
                    if (retryAttempt >= MAX_PLACE_BUTTON_VISIBILITY_RETRIES) {
                        pauseDrawing("Палитра остаётся открытой после нажатия кнопки закрытия.")
                    } else {
                        closePaletteIfNeededThenPlace(size, retryAttempt + 1)
                    }
                }
                placeVisible -> tapPlace(size)
                retryAttempt < MAX_PLACE_BUTTON_VISIBILITY_RETRIES -> {
                    publishAutomationStatus(
                        "Проверяю появление кнопки «ПОСТАВИТЬ» после закрытия палитры " +
                            "(${retryAttempt + 1}/$MAX_PLACE_BUTTON_VISIBILITY_RETRIES)…"
                    )
                    handler.postDelayed({
                        verifyPlaceAndTap(size, retryAttempt + 1)
                    }, PLACE_BUTTON_VISIBILITY_RETRY_DELAY_MS)
                }
                else -> pauseDrawing(
                    "Кнопка «ПОСТАВИТЬ» не распознана после закрытия палитры. " +
                        "Повторная проверка не помогла."
                )
            }
        }
    }

    private fun tapPlace(size: GameUiProfile.ScreenSize) {
        val sessionId = automationSessionId
        tap(GameUiProfile.placeButton(size)) {
            publishAutomationStatus(
                "Pixel Battle обрабатывает пиксель. Жду кнопку «ПОСТАВИТЬ»… " +
                    "Прогресс: ${progressPercent()}%."
            )
            handler.postDelayed(
                { verifyPlaceButtonAfterTap(sessionId) },
                PLACE_BUTTON_VERIFY_DELAY_MS
            )
        }
    }

    /**
     * Check the left-side red samples once after a tap. If red disappeared,
     * the action was accepted. If red remains, defer this cell and continue:
     * spending stored pixels can make the button contract for only a fraction
     * of a second, so the button itself is not a reliable success signal.
     * Deferred cells are verified together with unknown cells by the next
     * full-board screenshot pass.
     */
    private fun verifyPlaceButtonAfterTap(sessionId: Long) {
        if (!running || paused || sessionId != automationSessionId) return
        val flatCellIndex = drawOrder.getOrNull(currentCell) ?: run {
            pauseDrawing("Не удалось определить клетку после нажатия «ПОСТАВИТЬ».")
            return
        }

        captureWithGuideHidden { screen ->
            if (!running || paused || sessionId != automationSessionId) {
                screen.recycle()
                return@captureWithGuideHidden
            }
            if (!GameUiProfile.isPixelBattleScreen(screen)) {
                val diagnostic = GameUiProfile.diagnostics(screen)
                screen.recycle()
                pauseDrawing("После нажатия «ПОСТАВИТЬ» не распознан Pixel Battle. $diagnostic")
                return@captureWithGuideHidden
            }

            val redStillVisible = GameUiProfile.placeButtonRedVisible(screen)
            screen.recycle()

            if (redStillVisible) {
                deferredPlacementCellIndices += flatCellIndex
                verifiedCorrectCellIndices.remove(flatCellIndex)
                val cellX = flatCellIndex % gridWidth
                val cellY = flatCellIndex / gridWidth
                publishAutomationStatus(
                    "Кнопка «ПОСТАВИТЬ» осталась красной. Клетка x=${cellX + 1}, " +
                        "y=${cellY + 1} отложена для повторной проверки. " +
                        "Прогресс: ${progressPercent()}%. Отложено: ${deferredPlacementCellIndices.size}."
                )
            } else {
                deferredPlacementCellIndices.remove(flatCellIndex)
                verifiedCorrectCellIndices += flatCellIndex
                publishAutomationStatus(
                    "Красный цвет кнопки «ПОСТАВИТЬ» исчез — нажатие принято. " +
                        "Прогресс: ${progressPercent()}%."
                )
            }
            finishCellAndScheduleNext()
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

        if (drawingPassActive) {
            currentPhase = CellPhase.CHECK_CELL
            pendingTargetHex = null
            processNextCell()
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
            automationDrawing = false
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

    /**
     * Classifies the board from one screenshot. Cells sharing an edge are split
     * across batches; uncertain cells are reconsidered on the next fresh pass.
     */
    private fun scanDrawingPass() {
        if (!running || paused) return
        captureWithGuideHidden { screen ->
            if (!running || paused) { screen.recycle(); return@captureWithGuideHidden }
            val size = GameUiProfile.ScreenSize(screen.width, screen.height)
            drawingPassScreenSize = size
            if (GameUiProfile.paletteOpen(screen)) {
                screen.recycle(); pauseDrawing("Открыта палитра. Закройте её и нажмите ▶ для продолжения."); return@captureWithGuideHidden
            }
            if (!GameUiProfile.isPixelBattleScreen(screen)) {
                screen.recycle(); pauseDrawing("Интерфейс Pixel Battle изменился или свернут. Расстановка остановлена."); return@captureWithGuideHidden
            }
            if (refineLiveAlignment(screen, size)) {
                screen.recycle()
                scheduleAfterLiveAlignment()
                return@captureWithGuideHidden
            }
            val candidates = mutableListOf<Pair<Int, PaletteRecognition>>()
            val verifiedCorrect = mutableSetOf<Int>()
            var uncertain = 0
            var blocked = 0
            val total = gridWidth * gridHeight
            for (position in 0 until total) {
                val index = drawOrder[position]
                val x = index % gridWidth
                val y = index / gridWidth
                val point = cellCenter(x, y)
                if (!GameUiProfile.isSafeBoardTap(point, size) || isControlPanelOverlapping(point)) { blocked++; continue }
                val recognized = recognizeCellAt(screen, x, y)
                when (recognized) {
                    is PaletteRecognition.Exact -> {
                        if (recognized.hex.equals(targetColorForCell(x, y), ignoreCase = true)) {
                            verifiedCorrect += index
                            deferredPlacementCellIndices.remove(index)
                        } else {
                            candidates += position to recognized
                        }
                    }
                    PaletteRecognition.EmptyCanvas -> if (targetColorForCell(x, y) != null) candidates += position to recognized
                    is PaletteRecognition.Darkened, is PaletteRecognition.Unknown -> uncertain++
                }
            }
            screen.recycle()
            if (!running || paused) return@captureWithGuideHidden

            // Greedy independent set: no two selected cells are orthogonal neighbors.
            val selected = mutableListOf<Pair<Int, PaletteRecognition>>()
            val selectedIndices = mutableSetOf<Int>()
            for (candidate in candidates) {
                val index = drawOrder[candidate.first]
                val x = index % gridWidth
                val y = index / gridWidth
                val adjacent = listOf((x - 1) to y, (x + 1) to y, x to (y - 1), x to (y + 1)).any { (nx, ny) ->
                    nx in 0 until gridWidth && ny in 0 until gridHeight && (ny * gridWidth + nx) in selectedIndices
                }
                if (!adjacent) { selected += candidate; selectedIndices += index }
            }
            verifiedCorrectCellIndices.clear()
            verifiedCorrectCellIndices.addAll(verifiedCorrect)
            drawingPassCells.clear()
            selected.forEach { drawingPassCells.addLast(it) }
            drawingPassActive = drawingPassCells.isNotEmpty()
            skippedCells = blocked
            currentPhase = CellPhase.CHECK_CELL
            pendingTargetHex = null
            currentCell = 0
            saveProgressState()
            if (drawingPassActive) {
                drawingPassRetry = 0
                publishAutomationStatus(
                    "Проверка по одному снимку: к исправлению ${selected.size}, " +
                        "не распознано ${uncertain}, отложено после нажатия: " +
                        "${deferredPlacementCellIndices.size}. Прогресс: ${progressPercent()}%. " +
                        "Соседние клетки отложены."
                )
                processNextCell()
            } else if (uncertain == 0) {
                drawingPassRetry = 0
                running = false
                automationRequested = false
                automationDrawing = false
                toast("Готово! Все доступные клетки совпадают. Пропущено из-за интерфейса: $skippedCells.")
            } else {
                automationDrawing = false
                drawingPassRetry++
                publishAutomationStatus(
                    "Ожидаю распознавания отложенных клеток: ${uncertain}; " +
                        "после нажатия кнопки отложено: ${deferredPlacementCellIndices.size}. " +
                        "Прогресс: ${progressPercent()}%. Повторная проверка №${drawingPassRetry}…"
                )
                handler.postDelayed({ processNextCell() }, CELL_COLOR_RECHECK_DELAY_MS)
            }
        }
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
            if (refineLiveAlignment(screen, size)) {
                screen.recycle()
                scheduleAfterLiveAlignment()
                return@captureWithGuideHidden
            }
            if (stopAfterCurrentCell) {
                screen.recycle()
                stopGuardAfterCurrentCell()
                return@captureWithGuideHidden
            }

            guardMismatchCells.clear()
            val verifiedCorrect = mutableSetOf<Int>()
            var blocked = 0
            var uncertain = 0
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

                var confidentlyRecognized = true
                val current = when (val recognized = recognizeCellAt(screen, cellX, cellY)) {
                    is PaletteRecognition.Exact -> recognized.hex
                    PaletteRecognition.EmptyCanvas -> null
                    is PaletteRecognition.Darkened -> {
                        uncertain++
                        confidentlyRecognized = false
                        null
                    }
                    is PaletteRecognition.Unknown -> {
                        uncertain++
                        confidentlyRecognized = false
                        null
                    }
                }
                if (confidentlyRecognized) {
                    val target = targetColorForCell(cellX, cellY)
                    if (current.equals(target, ignoreCase = true)) {
                        verifiedCorrect += index
                        deferredPlacementCellIndices.remove(index)
                    } else {
                        guardMismatchCells.addLast(position)
                    }
                }
            }
            screen.recycle()

            if (!running || paused) return@captureWithGuideHidden

            skippedCells = blocked
            verifiedCorrectCellIndices.clear()
            verifiedCorrectCellIndices.addAll(verifiedCorrect)
            currentPhase = CellPhase.CHECK_CELL
            pendingTargetHex = null
            if (guardMismatchCells.isEmpty()) {
                guardPassActive = false
                automationDrawing = false
                currentCell = 0
                saveProgressState()
                if (uncertain == 0) {
                    publishAutomationStatus(
                        "Защита активна: все доступные пиксели совпадают. " +
                            "Прогресс: ${progressPercent()}%. Продолжаю проверку."
                    )
                } else {
                    publishAutomationStatus(
                        "Защита активна. Не удалось уверенно распознать клеток: $uncertain; " +
                            "отложено после нажатия: ${deferredPlacementCellIndices.size}. " +
                            "Прогресс: ${progressPercent()}%. Повторно проверю их на следующем снимке."
                    )
                }
                cancelNext()
                nextCellRunnable = Runnable {
                    nextCellRunnable = null
                    processNextCell()
                }.also { handler.postDelayed(it, if (uncertain == 0) GUARD_IDLE_RECHECK_DELAY_MS else CELL_COLOR_RECHECK_DELAY_MS) }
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
        automationRequested = false
        automationDrawing = false
        toast("Защита выключена. Проверка остановлена.")
    }

    private fun detectBaseInterface() {
        if (running || interfaceScanInProgress) {
            sendInterfaceSetupStatus("base", false, "Остановите рисование или защиту перед настройкой интерфейса.")
            return
        }
        automationSessionId++
        cancelNext()
        running = false
        paused = false
        interfaceScanInProgress = true
        val preferences = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
        val previousProfile = InterfaceLayoutProfile.readBase(preferences)
        GameUiProfile.resetDetectedInterface()
        // Keep the persisted profile intact while the automatic scan runs.
        // It is restored only if automatic recognition fails.
        preferences.edit()
            .putBoolean(InterfaceLayoutProfile.KEY_PALETTE_DETECTED, false)
            .putBoolean(InterfaceLayoutProfile.KEY_PROFILE_READY, false)
            .apply()
        sendInterfaceSetupStatus(
            "base", false,
            "Проверяю основной экран. Откройте Pixel Battle с закрытой палитрой и оставьте экран без прокрутки."
        )
        captureWithGuideHidden { screen ->
            try {
                val size = GameUiProfile.ScreenSize(screen.width, screen.height)
                // Evaluate automatic recognition without using the saved manual
                // geometry as evidence; it is only a fallback after this check.
                val paletteAlreadyOpen = GameUiProfile.paletteOpen(screen)
                val layout = if (paletteAlreadyOpen) null else GameUiProfile.detectLayout(screen)
                val colorButtonFound = !paletteAlreadyOpen && GameUiProfile.colorButtonVisible(screen)
                val placeButtonFound = GameUiProfile.placeButtonVisible(screen)
                if (layout == null || !colorButtonFound || !placeButtonFound) {
                    GameUiProfile.setManualProfile(previousProfile)
                    val details = GameUiProfile.diagnostics(screen)
                    finishInterfaceScan(
                        if (paletteAlreadyOpen) {
                            "Сначала закройте палитру. Основной экран нужно проверить с закрытой палитрой."
                        } else {
                            "Не удалось подтвердить основной экран, кнопку «Цвет», рамку «Онлайн» и кнопку «ПОСТАВИТЬ». $details"
                        },
                        false,
                        "base"
                    )
                    return@captureWithGuideHidden
                }

                val profile = InterfaceLayoutProfile.fromDetected(size, layout)
                profile.saveBaseOnly(
                    getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
                )
                GameUiProfile.setManualProfile(null)
                finishInterfaceScan(
                    "Основной экран найден автоматически. Верхняя граница взята по нижнему краю окна «Онлайн». " +
                        "Теперь откройте палитру Pixel Battle и нажмите «Проверить палитру».",
                    true,
                    "base"
                )
            } catch (error: Exception) {
                GameUiProfile.setManualProfile(previousProfile)
                finishInterfaceScan(
                    "Ошибка определения основного экрана: ${error.message ?: error.javaClass.simpleName}",
                    false,
                    "base"
                )
            } finally {
                screen.recycle()
            }
        }
    }

    private fun detectPaletteInterface() {
        if (running || interfaceScanInProgress) {
            sendInterfaceSetupStatus("palette", false, "Остановите рисование или защиту перед настройкой интерфейса.")
            return
        }
        val preferences = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
        val baseProfile = InterfaceLayoutProfile.readBase(preferences)
        if (baseProfile == null) {
            sendInterfaceSetupStatus("palette", false, "Сначала выполните проверку основного экрана.")
            return
        }

        automationSessionId++
        cancelNext()
        running = false
        paused = false
        interfaceScanInProgress = true
        preferences.edit()
            .putBoolean(InterfaceLayoutProfile.KEY_PALETTE_DETECTED, false)
            .putBoolean(InterfaceLayoutProfile.KEY_PROFILE_READY, false)
            .apply()
        sendInterfaceSetupStatus(
            "palette", false,
            "Проверяю открытую палитру. Убедитесь, что видны все 16 цветных прямоугольников."
        )
        captureWithGuideHidden { screen ->
            try {
                val size = GameUiProfile.ScreenSize(screen.width, screen.height)
                if (!preferences.getBoolean(InterfaceLayoutProfile.KEY_BASE_DETECTED, false)) {
                    finishInterfaceScan("Сначала выполните проверку основного экрана.", false, "palette")
                    return@captureWithGuideHidden
                }

                // First search the palette automatically. If that geometry does
                // not match, try the rectangle the user may have placed manually
                // in the editor after the base screen was recognized.
                GameUiProfile.setManualProfile(null)
                var detected = GameUiProfile.detectPaletteForSetup(screen)
                val usedManualGrid = detected == null
                if (detected == null) {
                    GameUiProfile.setManualProfile(baseProfile)
                    detected = GameUiProfile.detectPaletteForSetup(screen)
                }
                if (detected == null) {
                    GameUiProfile.setManualProfile(null)
                    finishInterfaceScan(
                        "Не удалось проверить сетку 4×4. Оставьте видимыми все 16 цветов; " +
                            "если автоопределение не справляется, откройте «Ручную настройку интерфейса», " +
                            "передвиньте или измените сетку палитры и повторите проверку.",
                        false,
                        "palette"
                    )
                    return@captureWithGuideHidden
                }

                val grid = if (usedManualGrid) {
                    baseProfile.paletteGrid
                } else {
                    val first = detected.center(0, 0)!!
                    val last = detected.center(3, 3)!!
                    val horizontalStep = (last.x - first.x) / 3f
                    val verticalStep = detected.rowStep
                    NormalizedRect(
                        (first.x - horizontalStep * 0.47f) / size.width,
                        (first.y - verticalStep * 0.47f) / size.height,
                        (last.x + horizontalStep * 0.47f) / size.width,
                        (last.y + verticalStep * 0.47f) / size.height
                    ).clamped()
                }
                val completed = baseProfile.copy(paletteGrid = grid)
                completed.savePalette(preferences)
                GameUiProfile.setManualProfile(completed)
                finishInterfaceScan(
                    "Все 16 цветов найдены. Профиль интерфейса сохранён: теперь доступен показ шаблона и ручная настройка.",
                    true,
                    "palette"
                )
            } catch (error: Exception) {
                finishInterfaceScan(
                    "Ошибка проверки палитры: ${error.message ?: error.javaClass.simpleName}",
                    false,
                    "palette"
                )
            } finally {
                screen.recycle()
            }
        }
    }

    private fun sendInterfaceSetupStatus(
        stage: String,
        success: Boolean,
        message: String
    ) {
        sendBroadcast(
            Intent(TemplateOverlayService.ACTION_INTERFACE_SETUP_STATUS)
                .setPackage(packageName)
                .putExtra(TemplateOverlayService.EXTRA_INTERFACE_STAGE, stage)
                .putExtra(TemplateOverlayService.EXTRA_INTERFACE_SUCCESS, success)
                .putExtra(TemplateOverlayService.EXTRA_INTERFACE_STATUS, message)
        )
    }

    private fun finishInterfaceScan(
        message: String,
        success: Boolean,
        stage: String = "base"
    ) {
        interfaceScanInProgress = false
        sendBroadcast(
            Intent(TemplateOverlayService.ACTION_INTERFACE_SETUP_STATUS)
                .setPackage(packageName)
                .putExtra(TemplateOverlayService.EXTRA_INTERFACE_STAGE, stage)
                .putExtra(TemplateOverlayService.EXTRA_INTERFACE_SUCCESS, success)
                .putExtra(TemplateOverlayService.EXTRA_INTERFACE_STATUS, message)
        )
        if (success) toast(message)
        else toast(message)
    }

    private fun handleScreenshotFailure(message: String) {
        if (interfaceScanInProgress) {
            finishInterfaceScan(message, false)
        } else if (alignmentInProgress) {
            failAutomaticAlignment(message + " Итоговая калибровка не принята.")
        } else {
            pauseDrawing(message)
        }
    }

    private fun isScreenshotFlowActive(): Boolean = running || interfaceScanInProgress

    private fun captureWithGuideHidden(callback: (Bitmap) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) {
            if (interfaceScanInProgress) {
                finishInterfaceScan("Для распознавания экрана требуется Android 11 или новее.", false)
            } else {
                pauseDrawing("Для распознавания экрана требуется Android 11 или новее.")
            }
            return
        }
        sendBroadcast(Intent(TemplateOverlayService.ACTION_HIDE_GUIDE).setPackage(packageName))
        handler.postDelayed({
            if (!isScreenshotFlowActive() || paused) {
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
        retryAttempt: Int,
        observeScreen: Boolean = true
    ) {
        if (!isScreenshotFlowActive() || paused) {
            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
            return
        }

        // Accessibility screenshots are rate-limited by Android. Space requests
        // proactively so Pix does not repeatedly trigger error code 3.
        if (screenshotInFlight) {
            handler.postDelayed({
                requestScreenshotWithRetry(callback, retryAttempt, observeScreen)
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
                requestScreenshotWithRetry(callback, retryAttempt, observeScreen)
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
                        var bitmap: Bitmap? = null
                        var failure: Exception? = null
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            bitmap = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (error: Exception) {
                            failure = error
                        } finally {
                            runCatching { buffer.close() }
                        }

                        sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                        when {
                            failure != null -> handleScreenshotFailure(
                                "Не удалось преобразовать снимок экрана: ${failure.message ?: failure.javaClass.simpleName}"
                            )
                            bitmap == null -> handleScreenshotFailure("Не удалось прочитать экран Pixel Battle.")
                            else -> {
                                try {
                                    val captured = bitmap!!
                                    val savedProfile = if (interfaceScanInProgress) {
                                        null
                                    } else {
                                        val savedPreferences = getSharedPreferences(
                                            TemplateOverlayService.PREFS_NAME, MODE_PRIVATE
                                        )
                                        InterfaceLayoutProfile.read(savedPreferences)
                                            ?: InterfaceLayoutProfile.readBase(savedPreferences)
                                    }
                                    GameUiProfile.setManualProfile(savedProfile)
                                    if (observeScreen) GameUiProfile.observe(captured)
                                    callback(captured)
                                } catch (error: Exception) {
                                    runCatching { bitmap?.recycle() }
                                    handleScreenshotFailure("Pix не смог обработать кадр: ${error.message ?: error.javaClass.simpleName}")
                                }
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
                                requestScreenshotWithRetry(callback, retryAttempt + 1, observeScreen)
                            }, retryDelay)
                        } else {
                            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
                            handleScreenshotFailure("Android не разрешил проверить экран (код $errorCode).")
                        }
                    }
                }
            )
        } catch (error: Exception) {
            screenshotInFlight = false
            sendBroadcast(Intent(TemplateOverlayService.ACTION_SHOW_GUIDE).setPackage(packageName))
            handleScreenshotFailure("Ошибка чтения экрана: ${error.message ?: error.javaClass.simpleName}")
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
     * Read exactly the center pixel of one logical board cell. Sampling the
     * diagonals can cross into neighboring cells when the map is zoomed out,
     * so a single center sample is the authoritative color observation.
     */
    private fun recognizeCellAt(
        bitmap: Bitmap,
        cellX: Int,
        cellY: Int
    ): PaletteRecognition {
        val center = cellCenter(cellX, cellY)
        val centerX = center.x.roundToInt().coerceIn(0, bitmap.width - 1)
        val centerY = center.y.roundToInt().coerceIn(0, bitmap.height - 1)

        // Sample the center and four diagonal interior points. Keep the
        // offsets conservative so grid lines and neighbouring cells are not
        // sampled; for tiny cells the points naturally collapse to center.
        val pitchX = guideWidth.toDouble() / gridWidth.coerceAtLeast(1)
        val pitchY = guideHeight.toDouble() / gridHeight.coerceAtLeast(1)
        val offsetX = if (pitchX >= 4.0) (pitchX * 0.22).roundToInt().coerceAtLeast(1) else 0
        val offsetY = if (pitchY >= 4.0) (pitchY * 0.22).roundToInt().coerceAtLeast(1) else 0
        val points = listOf(
            centerX to centerY,
            (centerX - offsetX) to (centerY - offsetY),
            (centerX + offsetX) to (centerY - offsetY),
            (centerX - offsetX) to (centerY + offsetY),
            (centerX + offsetX) to (centerY + offsetY)
        )
        val samples = points.map { (x, y) ->
            sampleAt(bitmap, x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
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
        automationSessionId++
        running = false
        paused = true
        alignmentInProgress = false
        startAfterAlignment = false
        automationRequested = false
        automationDrawing = false
        if (!guardMode) stopAfterCurrentCell = false
        guardPassActive = false
        guardMismatchCells.clear()
        drawingPassActive = false
        drawingPassCells.clear()
        cancelNext()
        toast(message)
    }

    private fun stopDrawing() {
        automationSessionId++
        running = false
        paused = false
        alignmentInProgress = false
        startAfterAlignment = false
        automationRequested = false
        automationDrawing = false
        guardMode = false
        stopAfterCurrentCell = false
        guardPassActive = false
        guardMismatchCells.clear()
        drawingPassActive = false
        drawingPassCells.clear()
        verifiedCorrectCellIndices.clear()
        deferredPlacementCellIndices.clear()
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


    /**
     * Re-estimates the live board lattice during ordinary full-board scans.
     * A single edge pattern is never enough to move the guide: two consecutive
     * independent frames must agree before the update is applied.
     */
    private fun refineLiveAlignment(
        screen: Bitmap,
        size: GameUiProfile.ScreenSize
    ): Boolean {
        if (gridWidth < 12 || gridHeight < 12) return false
        val search = GameUiProfile.calibrationSearchRect(size)
        if (!isValidSearchArea(search, size)) return false

        val prefs = getSharedPreferences(TemplateOverlayService.PREFS_NAME, MODE_PRIVATE)
        val pixels = copySearchArea(screen, search)
        val ignored = calibrationIgnoredAreas(size, search, prefs)
        val initial = BoardScaleCalibrator.Alignment(
            cellWidth = guideWidth.toDouble() / gridWidth,
            cellHeight = guideHeight.toDouble() / gridHeight,
            leftGridLine = guideX.toDouble(),
            bottomGridLine = (guideY + guideHeight).toDouble(),
            horizontalConfidence = 1.0,
            verticalConfidence = 1.0
        )
        val local = BoardGridRefiner.refine(
            search.width,
            search.height,
            pixels,
            BoardScaleCalibrator.Bounds(0, 0, search.width, search.height),
            initial.copy(
                leftGridLine = initial.leftGridLine - search.left,
                bottomGridLine = initial.bottomGridLine - search.top
            ),
            gridWidth,
            gridHeight,
            ignored
        )
        val refinement = offsetGridRefinement(local, search.left, search.top)
        val xFit = refinement.horizontal?.takeIf {
            it.confidence >= LIVE_ALIGNMENT_MIN_CONFIDENCE
        }
        val yFit = refinement.vertical?.takeIf {
            it.confidence >= LIVE_ALIGNMENT_MIN_CONFIDENCE
        }

        if (xFit == null && yFit == null) {
            adaptiveAlignmentCandidate = null
            adaptiveAlignmentAgreement = 0
            return false
        }

        val candidate = BoardScaleCalibrator.Alignment(
            cellWidth = xFit?.pitch ?: initial.cellWidth,
            cellHeight = yFit?.pitch ?: initial.cellHeight,
            leftGridLine = xFit?.origin ?: initial.leftGridLine,
            bottomGridLine = yFit?.origin ?: initial.bottomGridLine,
            horizontalConfidence = xFit?.confidence ?: 0.0,
            verticalConfidence = yFit?.confidence ?: 0.0
        )
        if (!candidate.cellWidth.isFinite() || !candidate.cellHeight.isFinite() ||
            candidate.cellWidth !in LIVE_ALIGNMENT_MIN_PITCH..LIVE_ALIGNMENT_MAX_PITCH ||
            candidate.cellHeight !in LIVE_ALIGNMENT_MIN_PITCH..LIVE_ALIGNMENT_MAX_PITCH
        ) {
            adaptiveAlignmentCandidate = null
            adaptiveAlignmentAgreement = 0
            return false
        }

        val previous = adaptiveAlignmentCandidate
        val agrees = previous != null &&
            axisFitsAgree(
                previous.leftGridLine, previous.cellWidth,
                candidate.leftGridLine, candidate.cellWidth,
                xFit != null
            ) &&
            axisFitsAgree(
                previous.bottomGridLine, previous.cellHeight,
                candidate.bottomGridLine, candidate.cellHeight,
                yFit != null
            )

        if (!agrees) {
            adaptiveAlignmentCandidate = candidate
            adaptiveAlignmentAgreement = 1
            publishAutomationStatus(
                "Уточняю совмещение по сетке полотна: нужно ещё одно согласованное наблюдение. " +
                    "Изменять шаблон пока не буду."
            )
            return false
        }

        adaptiveAlignmentAgreement++
        val stable = candidate
        if (adaptiveAlignmentAgreement < LIVE_ALIGNMENT_REQUIRED_FRAMES) return false

        // Apply only well-supported axes, blending the estimate gradually so
        // small screenshot noise cannot visibly jump the whole template.
        val nextLeft = if (xFit != null) {
            guideX + ((stable.leftGridLine - guideX) * LIVE_ALIGNMENT_SMOOTHING).roundToInt()
        } else guideX
        val nextBottom = if (yFit != null) {
            guideY + guideHeight +
                ((stable.bottomGridLine - (guideY + guideHeight)) * LIVE_ALIGNMENT_SMOOTHING).roundToInt()
        } else guideY + guideHeight
        val nextWidth = if (xFit != null) {
            (stable.cellWidth * gridWidth).roundToInt()
        } else guideWidth
        val nextHeight = if (yFit != null) {
            (stable.cellHeight * gridHeight).roundToInt()
        } else guideHeight
        val nextTop = nextBottom - nextHeight

        val fitsBoard = nextWidth > 0 && nextHeight > 0 &&
            nextLeft >= search.left &&
            nextLeft + nextWidth <= search.left + search.width &&
            nextTop >= search.top &&
            nextBottom <= search.top + search.height
        if (!fitsBoard) {
            adaptiveAlignmentCandidate = null
            adaptiveAlignmentAgreement = 0
            publishAutomationStatus(
                "Сетка полотна дала координаты за пределами видимой области. " +
                    "Сохраняю предыдущее совмещение."
            )
            return false
        }

        val meaningfulChange =
            kotlin.math.abs(nextLeft - guideX) >= LIVE_ALIGNMENT_MIN_PIXEL_CHANGE ||
                kotlin.math.abs(nextTop - guideY) >= LIVE_ALIGNMENT_MIN_PIXEL_CHANGE ||
                kotlin.math.abs(nextWidth - guideWidth) >= LIVE_ALIGNMENT_MIN_PIXEL_CHANGE ||
                kotlin.math.abs(nextHeight - guideHeight) >= LIVE_ALIGNMENT_MIN_PIXEL_CHANGE

        adaptiveAlignmentCandidate = candidate
        if (!meaningfulChange) return false

        guideX = nextLeft
        guideY = nextTop
        guideWidth = nextWidth
        guideHeight = nextHeight
        sendAlignmentToOverlay(guideX, guideY, guideWidth, guideHeight)

        publishAutomationStatus(
            "Шаблон дополнительно подстроен по сетке полотна. " +
                "Клетка: ${String.format(java.util.Locale.US, "%.2f × %.2f", guideWidth.toDouble() / gridWidth, guideHeight.toDouble() / gridHeight)} px. " +
                "Продолжаю проверку с уточнёнными координатами."
        )
        return true
    }

    private fun axisFitsAgree(
        firstOrigin: Double,
        firstPitch: Double,
        secondOrigin: Double,
        secondPitch: Double,
        axisObserved: Boolean
    ): Boolean {
        if (!axisObserved) return true
        val pitchTolerance = maxOf(
            LIVE_ALIGNMENT_PITCH_ABSOLUTE_TOLERANCE,
            firstPitch * LIVE_ALIGNMENT_PITCH_RELATIVE_TOLERANCE
        )
        val originTolerance = maxOf(
            LIVE_ALIGNMENT_ORIGIN_ABSOLUTE_TOLERANCE,
            firstPitch * LIVE_ALIGNMENT_ORIGIN_RELATIVE_TOLERANCE
        )
        return kotlin.math.abs(firstPitch - secondPitch) <= pitchTolerance &&
            kotlin.math.abs(firstOrigin - secondOrigin) <= originTolerance
    }

    private fun scheduleAfterLiveAlignment() {
        cancelNext()
        nextCellRunnable = Runnable {
            nextCellRunnable = null
            processNextCell()
        }.also { handler.postDelayed(it, LIVE_ALIGNMENT_LAYOUT_SETTLE_MS) }
    }

    private fun progressPercent(): Int {
        val total = gridWidth * gridHeight
        if (total <= 0) return 0
        val accessible = (total - skippedCells).coerceAtLeast(1)
        return (verifiedCorrectCellIndices.size * 100.0 / accessible)
            .roundToInt()
            .coerceIn(0, 100)
    }

    private fun publishAutomationStatus(message: String) {
        // The floating toolbar remains visible while screenshot colors are checked.
        sendBroadcast(
            Intent(TemplateOverlayService.ACTION_AUTOMATION_STATUS)
                .setPackage(packageName)
                .putExtra(TemplateOverlayService.EXTRA_AUTOMATION_STATUS, message)
                .putExtra(TemplateOverlayService.EXTRA_GUARD_ACTIVE, guardMode)
                .putExtra(TemplateOverlayService.EXTRA_AUTOMATION_REQUESTED, automationRequested)
                .putExtra(TemplateOverlayService.EXTRA_AUTOMATION_DRAWING, automationDrawing)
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
        const val ACTION_AUTO_ALIGN_TEMPLATE = "app.pix.automation.AUTO_ALIGN_TEMPLATE"
        const val ACTION_DETECT_BASE_INTERFACE = "app.pix.automation.DETECT_BASE_INTERFACE"
        const val ACTION_DETECT_PALETTE = "app.pix.automation.DETECT_PALETTE"

        const val SERVICE_STATE_PREFS = "pix_accessibility_service_state"
        const val SERVICE_CONNECTED = "service_connected"
        const val SERVICE_CONNECTED_AT = "service_connected_at"
        const val SERVICE_DISCONNECTED_AT = "service_disconnected_at"
        const val SERVICE_PROCESS_ID = "service_process_id"
        const val SERVICE_LAST_INTERRUPT_AT = "service_last_interrupt_at"
        const val SERVICE_LAST_LIFECYCLE_EVENT = "service_last_lifecycle_event"

        const val PROGRESS_PREFS = "pix_drawing_progress"
        const val PROGRESS_CELL = "current_cell"
        const val PROGRESS_PHASE = "current_phase"
        const val PROGRESS_TARGET_HEX = "pending_target_hex"
        const val PROGRESS_ORDER_FINGERPRINT = "draw_order_fingerprint"

        private const val TEMPLATE_FILE_NAME = "pixel-template.png"
        private const val DRAW_ORDER_FILE_NAME = "pixel-template.order"
        private const val GUIDE_HIDE_DELAY_MS = 80L
        private const val GUIDE_VISIBLE_SETTLE_MS = 260L
        private const val UI_SETTLE_MS = 180L
        private const val TAP_DURATION_MS = 65L
        private const val PLACE_BUTTON_VERIFY_DELAY_MS = 180L
        private const val PLACE_BUTTON_VISIBILITY_RETRY_DELAY_MS = 300L
        private const val MAX_PLACE_BUTTON_VISIBILITY_RETRIES = 2
        private const val MIN_SCREENSHOT_INTERVAL_MS = 1_050L
        private const val SCREENSHOT_IN_FLIGHT_RECHECK_MS = 100L
        private const val SCREENSHOT_RETRY_BASE_DELAY_MS = 1_200L
        private const val SCREENSHOT_RETRY_MAX_DELAY_MS = 5_000L
        private const val CELL_COLOR_RECHECK_DELAY_MS = 1_100L
        private const val MAX_CELL_RECOGNITION_RETRIES = 2
        private const val MIN_ALIGNMENT_CONFIDENCE = 0.65
        private const val START_AFTER_ALIGNMENT_DELAY_MS = 350L
        private const val GUARD_IDLE_RECHECK_DELAY_MS = 2_500L
        private const val LIVE_ALIGNMENT_MIN_CONFIDENCE = 0.28
        private const val LIVE_ALIGNMENT_REQUIRED_FRAMES = 2
        private const val LIVE_ALIGNMENT_SMOOTHING = 0.65
        private const val LIVE_ALIGNMENT_MIN_PIXEL_CHANGE = 1
        private const val LIVE_ALIGNMENT_MIN_PITCH = 2.0
        private const val LIVE_ALIGNMENT_MAX_PITCH = 120.0
        private const val LIVE_ALIGNMENT_PITCH_ABSOLUTE_TOLERANCE = 0.45
        private const val LIVE_ALIGNMENT_PITCH_RELATIVE_TOLERANCE = 0.035
        private const val LIVE_ALIGNMENT_ORIGIN_ABSOLUTE_TOLERANCE = 1.25
        private const val LIVE_ALIGNMENT_ORIGIN_RELATIVE_TOLERANCE = 0.10
        private const val LIVE_ALIGNMENT_LAYOUT_SETTLE_MS = 300L
    }

    private data class AlignmentGeometry(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int
    )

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
