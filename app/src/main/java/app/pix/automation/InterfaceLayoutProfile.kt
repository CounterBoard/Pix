package app.pix.automation

import android.content.SharedPreferences
import kotlin.math.abs

/**
 * Persisted Pixel Battle interface geometry. Values are fractions of the
 * screenshot dimensions, so a profile can be reused on another resolution
 * with the same game layout.
 */
data class InterfaceLayoutProfile(
    val referenceWidth: Int,
    val referenceHeight: Int,
    val canvasLeft: Float,
    val canvasTop: Float,
    val canvasBottom: Float,
    val colorButton: NormalizedRect,
    val placeButton: NormalizedRect,
    val placeRedProbe: NormalizedRect,
    val paletteGrid: NormalizedRect
) {
    /**
     * Saved normalized coordinates are reusable only while the game viewport
     * keeps approximately the same shape. A different orientation or a
     * substantially wider/narrower display needs a fresh manual setup; blindly
     * stretching the old profile would move taps onto unrelated controls.
     */
    fun isCompatibleWith(size: GameUiProfile.ScreenSize): Boolean {
        if (referenceWidth <= 0 || referenceHeight <= 0 ||
            size.width <= 0 || size.height <= 0
        ) return false
        if ((referenceWidth > referenceHeight) != (size.width > size.height)) return false
        val referenceAspect = referenceWidth.toDouble() / referenceHeight
        val currentAspect = size.width.toDouble() / size.height
        return abs(currentAspect - referenceAspect) / referenceAspect <= MAX_ASPECT_RATIO_DRIFT
    }

    fun rect(target: Target, size: GameUiProfile.ScreenSize): GameUiProfile.ScreenRect {
        val normalized = when (target) {
            Target.TOP_BOUNDARY -> NormalizedRect(0f, canvasTop - LINE_HALF_THICKNESS,
                1f, canvasTop + LINE_HALF_THICKNESS)
            Target.BOTTOM_BOUNDARY -> NormalizedRect(0f, canvasBottom - LINE_HALF_THICKNESS,
                1f, canvasBottom + LINE_HALF_THICKNESS)
            Target.LEFT_BOUNDARY -> NormalizedRect(canvasLeft - LINE_HALF_THICKNESS, canvasTop,
                canvasLeft + LINE_HALF_THICKNESS, canvasBottom)
            Target.COLOR_BUTTON -> colorButton
            Target.PLACE_BUTTON -> placeButton
            Target.PLACE_RED_PROBE -> placeRedProbe
            Target.PALETTE_GRID -> paletteGrid
        }
        return normalized.toPixels(size)
    }

    fun adjusted(
        target: Target,
        moveX: Float = 0f,
        moveY: Float = 0f,
        scale: Float = 1f
    ): InterfaceLayoutProfile {
        val safeScale = scale.coerceIn(MIN_SCALE_STEP, MAX_SCALE_STEP)
        return when (target) {
            Target.TOP_BOUNDARY -> copy(
                canvasTop = (canvasTop + moveY).coerceIn(MIN_CANVAS_TOP, canvasBottom - MIN_CANVAS_GAP)
            )
            Target.BOTTOM_BOUNDARY -> copy(
                canvasBottom = (canvasBottom + moveY).coerceIn(canvasTop + MIN_CANVAS_GAP, MAX_CANVAS_BOTTOM)
            )
            Target.LEFT_BOUNDARY -> copy(
                canvasLeft = (canvasLeft + moveX).coerceIn(MIN_CANVAS_LEFT, MAX_CANVAS_LEFT)
            )
            Target.COLOR_BUTTON -> copy(colorButton = colorButton.transformed(moveX, moveY, safeScale))
            Target.PLACE_BUTTON -> {
                val next = placeButton.transformed(moveX, moveY, safeScale)
                val relativeRed = placeRedProbe.relativeTo(placeButton)
                copy(
                    placeButton = next,
                    placeRedProbe = relativeRed.toAbsolute(next).clamped()
                )
            }
            Target.PLACE_RED_PROBE -> copy(
                placeRedProbe = placeRedProbe.transformed(moveX, moveY, safeScale)
                    .clampedInside(placeButton)
            )
            Target.PALETTE_GRID -> copy(paletteGrid = paletteGrid.transformed(moveX, moveY, safeScale))
        }
    }

    /**
     * Restores only the selected control to the geometry captured when the
     * editor was opened. Other manual adjustments remain untouched.
     */
    fun resetTarget(target: Target, baseline: InterfaceLayoutProfile): InterfaceLayoutProfile =
        when (target) {
            Target.TOP_BOUNDARY -> copy(canvasTop = baseline.canvasTop)
            Target.BOTTOM_BOUNDARY -> copy(canvasBottom = baseline.canvasBottom)
            Target.LEFT_BOUNDARY -> copy(canvasLeft = baseline.canvasLeft)
            Target.COLOR_BUTTON -> copy(colorButton = baseline.colorButton)
            Target.PLACE_BUTTON -> copy(
                placeButton = baseline.placeButton,
                placeRedProbe = baseline.placeRedProbe
            )
            Target.PLACE_RED_PROBE -> copy(placeRedProbe = baseline.placeRedProbe)
            Target.PALETTE_GRID -> copy(paletteGrid = baseline.paletteGrid)
        }.validated()

    fun validated(): InterfaceLayoutProfile = copy(
        canvasLeft = canvasLeft.coerceIn(MIN_CANVAS_LEFT, MAX_CANVAS_LEFT),
        canvasTop = canvasTop.coerceIn(MIN_CANVAS_TOP, canvasBottom - MIN_CANVAS_GAP),
        canvasBottom = canvasBottom.coerceIn(canvasTop + MIN_CANVAS_GAP, MAX_CANVAS_BOTTOM),
        colorButton = colorButton.clamped(),
        placeButton = placeButton.clamped(),
        placeRedProbe = placeRedProbe.clampedInside(placeButton),
        paletteGrid = paletteGrid.clamped()
    )

    fun save(preferences: SharedPreferences) {
        val safe = validated()
        val previousPalette = NormalizedRect(
            preferences.getFloat("${KEY_PALETTE_GRID}_l", Float.NaN),
            preferences.getFloat("${KEY_PALETTE_GRID}_t", Float.NaN),
            preferences.getFloat("${KEY_PALETTE_GRID}_r", Float.NaN),
            preferences.getFloat("${KEY_PALETTE_GRID}_b", Float.NaN)
        )
        val paletteChanged = previousPalette != safe.paletteGrid
        val baseDetected = preferences.getBoolean(KEY_BASE_DETECTED, false)
        val paletteDetected = preferences.getBoolean(KEY_PALETTE_DETECTED, false) && !paletteChanged
        preferences.edit()
            .putInt(KEY_REFERENCE_WIDTH, safe.referenceWidth)
            .putInt(KEY_REFERENCE_HEIGHT, safe.referenceHeight)
            .putFloat(KEY_CANVAS_LEFT, safe.canvasLeft)
            .putFloat(KEY_CANVAS_TOP, safe.canvasTop)
            .putFloat(KEY_CANVAS_BOTTOM, safe.canvasBottom)
            .putRect(KEY_COLOR_BUTTON, safe.colorButton)
            .putRect(KEY_PLACE_BUTTON, safe.placeButton)
            .putRect(KEY_PLACE_RED_PROBE, safe.placeRedProbe)
            .putRect(KEY_PALETTE_GRID, safe.paletteGrid)
            .putBoolean(KEY_PALETTE_DETECTED, paletteDetected)
            .putBoolean(KEY_PROFILE_READY, baseDetected && paletteDetected)
            .apply()
    }

    fun saveBaseOnly(preferences: SharedPreferences) {
        val safe = validated()
        preferences.edit()
            .putInt(KEY_REFERENCE_WIDTH, safe.referenceWidth)
            .putInt(KEY_REFERENCE_HEIGHT, safe.referenceHeight)
            .putFloat(KEY_CANVAS_LEFT, safe.canvasLeft)
            .putFloat(KEY_CANVAS_TOP, safe.canvasTop)
            .putFloat(KEY_CANVAS_BOTTOM, safe.canvasBottom)
            .putRect(KEY_COLOR_BUTTON, safe.colorButton)
            .putRect(KEY_PLACE_BUTTON, safe.placeButton)
            .putRect(KEY_PLACE_RED_PROBE, safe.placeRedProbe)
            .putRect(KEY_PALETTE_GRID, safe.paletteGrid)
            .putBoolean(KEY_BASE_DETECTED, true)
            .putBoolean(KEY_PALETTE_DETECTED, false)
            .putBoolean(KEY_PROFILE_READY, false)
            .apply()
    }

    fun savePalette(preferences: SharedPreferences) {
        preferences.edit()
            .putRect(KEY_PALETTE_GRID, paletteGrid.clamped())
            .putBoolean(KEY_PALETTE_DETECTED, true)
            .putBoolean(KEY_PROFILE_READY, preferences.getBoolean(KEY_BASE_DETECTED, false))
            .apply()
    }

    enum class Target(val label: String) {
        TOP_BOUNDARY("Верхняя граница"),
        BOTTOM_BOUNDARY("Нижняя граница поля · над координатами"),
        LEFT_BOUNDARY("Левая граница"),
        COLOR_BUTTON("Кнопка «Цвет»"),
        PLACE_BUTTON("Кнопка «Поставить»"),
        PLACE_RED_PROBE("Красная зона"),
        PALETTE_GRID("Сетка палитры")
    }

    companion object {
        const val KEY_REFERENCE_WIDTH = "ui_reference_width"
        const val KEY_REFERENCE_HEIGHT = "ui_reference_height"
        const val KEY_CANVAS_LEFT = "ui_canvas_left"
        const val KEY_CANVAS_TOP = "ui_canvas_top"
        const val KEY_CANVAS_BOTTOM = "ui_canvas_bottom"
        const val KEY_COLOR_BUTTON = "ui_color_button"
        const val KEY_PLACE_BUTTON = "ui_place_button"
        const val KEY_PLACE_RED_PROBE = "ui_place_red_probe"
        const val KEY_PALETTE_GRID = "ui_palette_grid"
        const val KEY_BASE_DETECTED = "ui_base_detected"
        const val KEY_PALETTE_DETECTED = "ui_palette_detected"
        const val KEY_PROFILE_READY = "ui_profile_ready"

        private const val MIN_CANVAS_LEFT = 0.06f
        private const val MAX_CANVAS_LEFT = 0.30f
        private const val MIN_CANVAS_TOP = 0.12f
        private const val MAX_CANVAS_BOTTOM = 0.94f
        private const val MIN_CANVAS_GAP = 0.25f
        private const val LINE_HALF_THICKNESS = 0.003f
        private const val MIN_SCALE_STEP = 0.75f
        private const val MAX_SCALE_STEP = 1.35f
        private const val MAX_ASPECT_RATIO_DRIFT = 0.10

        internal fun fromDetected(
            size: GameUiProfile.ScreenSize,
            layout: GameUiProfile.ScreenLayout,
            palette: GameUiProfile.PaletteGridLayout? = null
        ): InterfaceLayoutProfile {
            val width = size.width.toFloat()
            val height = size.height.toFloat()
            val actionHeight = layout.actionBarHeight.toFloat()
            val color = NormalizedRect(
                0.02f,
                (layout.actionBarTopY + actionHeight * 0.16f) / height,
                0.19f,
                (layout.actionBarTopY + actionHeight * 0.86f) / height
            )
            val place = NormalizedRect(
                0.69f,
                (layout.actionBarTopY + actionHeight * 0.14f) / height,
                0.985f,
                (layout.actionBarTopY + actionHeight * 0.88f) / height
            )
            val red = NormalizedRect(
                place.left + 0.012f,
                (place.top + place.bottom) / 2f - 0.006f,
                place.left + 0.040f,
                (place.top + place.bottom) / 2f + 0.006f
            )
            val grid = palette?.let {
                val first = it.center(0, 0)!!
                val last = it.center(3, 3)!!
                val horizontalStep = (last.x - first.x) / 3f
                val verticalStep = it.rowStep
                NormalizedRect(
                    (first.x - horizontalStep * 0.47f) / width,
                    (first.y - verticalStep * 0.47f) / height,
                    (last.x + horizontalStep * 0.47f) / width,
                    (last.y + verticalStep * 0.47f) / height
                )
            } ?: NormalizedRect(0.04f, 0.70f, 0.96f, 0.94f)
            return InterfaceLayoutProfile(
                size.width,
                size.height,
                layout.boardRect.left / width,
                layout.boardRect.top / height,
                layout.boardRect.bottomExclusive / height,
                color,
                place,
                red,
                grid
            ).validated()
        }

        /**
         * Approximate starting geometry for a user who must position every
         * interface anchor manually because automatic detection failed.
         * These are editor handles only; they are not trusted until saved.
         */
        fun manualDefaults(size: GameUiProfile.ScreenSize): InterfaceLayoutProfile {
            require(size.width > 0 && size.height > 0)
            val place = NormalizedRect(0.69f, 0.82f, 0.985f, 0.88f)
            return InterfaceLayoutProfile(
                referenceWidth = size.width,
                referenceHeight = size.height,
                canvasLeft = 0.13f,
                canvasTop = 0.24f,
                canvasBottom = GameUiProfile.estimatedCanvasBottom(size).toFloat() / size.height,
                colorButton = NormalizedRect(0.02f, 0.82f, 0.19f, 0.88f),
                placeButton = place,
                placeRedProbe = NormalizedRect(
                    place.left + 0.012f,
                    (place.top + place.bottom) / 2f - 0.006f,
                    place.left + 0.040f,
                    (place.top + place.bottom) / 2f + 0.006f
                ),
                paletteGrid = NormalizedRect(0.04f, 0.70f, 0.96f, 0.94f)
            ).validated()
        }

        fun read(preferences: SharedPreferences): InterfaceLayoutProfile? {
            if (!preferences.getBoolean(KEY_PROFILE_READY, false)) return null
            val width = preferences.getInt(KEY_REFERENCE_WIDTH, 0)
            val height = preferences.getInt(KEY_REFERENCE_HEIGHT, 0)
            if (width <= 0 || height <= 0) return null
            return InterfaceLayoutProfile(
                width,
                height,
                preferences.getFloat(KEY_CANVAS_LEFT, Float.NaN),
                preferences.getFloat(KEY_CANVAS_TOP, Float.NaN),
                preferences.getFloat(KEY_CANVAS_BOTTOM, Float.NaN),
                preferences.getRect(KEY_COLOR_BUTTON),
                preferences.getRect(KEY_PLACE_BUTTON),
                preferences.getRect(KEY_PLACE_RED_PROBE),
                preferences.getRect(KEY_PALETTE_GRID)
            ).takeIf { it.hasValidGeometry() }
        }

        fun readBase(preferences: SharedPreferences): InterfaceLayoutProfile? {
            if (!preferences.getBoolean(KEY_BASE_DETECTED, false)) return null
            val width = preferences.getInt(KEY_REFERENCE_WIDTH, 0)
            val height = preferences.getInt(KEY_REFERENCE_HEIGHT, 0)
            if (width <= 0 || height <= 0) return null
            return InterfaceLayoutProfile(
                width,
                height,
                preferences.getFloat(KEY_CANVAS_LEFT, Float.NaN),
                preferences.getFloat(KEY_CANVAS_TOP, Float.NaN),
                preferences.getFloat(KEY_CANVAS_BOTTOM, Float.NaN),
                preferences.getRect(KEY_COLOR_BUTTON),
                preferences.getRect(KEY_PLACE_BUTTON),
                preferences.getRect(KEY_PLACE_RED_PROBE),
                preferences.getRect(KEY_PALETTE_GRID).takeIf { it.isValid() }
                    ?: NormalizedRect(0.04f, 0.70f, 0.96f, 0.94f)
            ).takeIf { it.hasValidGeometry() }
        }

        private fun InterfaceLayoutProfile.hasValidGeometry(): Boolean =
            canvasLeft.isFinite() && canvasTop.isFinite() && canvasBottom.isFinite() &&
                canvasLeft in 0f..1f && canvasTop in 0f..1f &&
                canvasBottom in 0f..1f && canvasBottom > canvasTop &&
                colorButton.isValid() && placeButton.isValid() &&
                placeRedProbe.isValid() && paletteGrid.isValid()

        private fun SharedPreferences.Editor.putRect(key: String, rect: NormalizedRect) = apply {
            putFloat("${key}_l", rect.left)
            putFloat("${key}_t", rect.top)
            putFloat("${key}_r", rect.right)
            putFloat("${key}_b", rect.bottom)
        }

        private fun SharedPreferences.getRect(key: String): NormalizedRect = NormalizedRect(
            getFloat("${key}_l", Float.NaN),
            getFloat("${key}_t", Float.NaN),
            getFloat("${key}_r", Float.NaN),
            getFloat("${key}_b", Float.NaN)
        )
    }
}

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun toPixels(size: GameUiProfile.ScreenSize) = GameUiProfile.ScreenRect(
        (left * size.width).toInt(),
        (top * size.height).toInt(),
        ((right - left) * size.width).toInt().coerceAtLeast(1),
        ((bottom - top) * size.height).toInt().coerceAtLeast(1)
    )

    fun transformed(dx: Float, dy: Float, scale: Float): NormalizedRect {
        val centerX = (left + right) / 2f + dx
        val centerY = (top + bottom) / 2f + dy
        val halfWidth = width * scale / 2f
        val halfHeight = height * scale / 2f
        return NormalizedRect(
            centerX - halfWidth,
            centerY - halfHeight,
            centerX + halfWidth,
            centerY + halfHeight
        ).clamped()
    }

    fun clamped(): NormalizedRect {
        // Clamp the rectangle as a unit so the minimum dimensions remain
        // possible even when a drag moves a handle beyond the screen edge.
        val safeWidth = width.coerceIn(MIN_RECT_SIZE, 1f)
        val safeHeight = height.coerceIn(MIN_RECT_SIZE, 1f)
        val l = left.coerceIn(0f, 1f - safeWidth)
        val t = top.coerceIn(0f, 1f - safeHeight)
        return NormalizedRect(
            l,
            t,
            l + safeWidth,
            t + safeHeight
        )
    }

    fun clampedInside(parent: NormalizedRect): NormalizedRect {
        val safeWidth = width.coerceIn(MIN_RECT_SIZE, parent.width)
        val safeHeight = height.coerceIn(MIN_RECT_SIZE, parent.height)
        val centerX = ((left + right) / 2f).coerceIn(
            parent.left + safeWidth / 2f,
            parent.right - safeWidth / 2f
        )
        val centerY = ((top + bottom) / 2f).coerceIn(
            parent.top + safeHeight / 2f,
            parent.bottom - safeHeight / 2f
        )
        return NormalizedRect(
            centerX - safeWidth / 2f,
            centerY - safeHeight / 2f,
            centerX + safeWidth / 2f,
            centerY + safeHeight / 2f
        )
    }

    fun relativeTo(parent: NormalizedRect): NormalizedRect {
        val width = parent.width.coerceAtLeast(MIN_RECT_SIZE)
        val height = parent.height.coerceAtLeast(MIN_RECT_SIZE)
        return NormalizedRect(
            (left - parent.left) / width,
            (top - parent.top) / height,
            (right - parent.left) / width,
            (bottom - parent.top) / height
        )
    }

    fun toAbsolute(parent: NormalizedRect): NormalizedRect = NormalizedRect(
        parent.left + left * parent.width,
        parent.top + top * parent.height,
        parent.left + right * parent.width,
        parent.top + bottom * parent.height
    )

    fun isValid(): Boolean = left.isFinite() && top.isFinite() &&
        right.isFinite() && bottom.isFinite() &&
        left >= 0f && top >= 0f && right <= 1f && bottom <= 1f &&
        right > left && bottom > top

    companion object {
        private const val MIN_RECT_SIZE = 0.004f
    }
}
