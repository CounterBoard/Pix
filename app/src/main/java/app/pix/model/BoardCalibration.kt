package app.pix.model

import kotlin.math.abs

data class CalibrationPoint(val x: Float, val y: Float)

data class ScreenPoint(val x: Float, val y: Float)

data class BoardCalibration(
    val templateWidth: Int,
    val templateHeight: Int,
    val firstCellCenter: CalibrationPoint,
    val lastCellCenter: CalibrationPoint,
    val contentOffsetX: Float = 0f,
    val contentOffsetY: Float = 0f
) {
    init {
        require(templateWidth >= 2) { "Ширина шаблона должна быть не меньше 2 пикселей" }
        require(templateHeight >= 2) { "Высота шаблона должна быть не меньше 2 пикселей" }
        require(lastCellCenter.x > firstCellCenter.x) {
            "Вторая точка должна находиться правее первой"
        }
        require(lastCellCenter.y > firstCellCenter.y) {
            "Вторая точка должна находиться ниже первой"
        }
        require(stepX >= MIN_CELL_STEP_PX && stepY >= MIN_CELL_STEP_PX) {
            "Слишком маленький шаг сетки. Увеличьте масштаб карты."
        }
        require(stepX <= MAX_CELL_STEP_PX && stepY <= MAX_CELL_STEP_PX) {
            "Слишком большой шаг сетки. Проверьте выбранные точки."
        }
    }

    val stepX: Float
        get() = (lastCellCenter.x - firstCellCenter.x) / (templateWidth - 1)

    val stepY: Float
        get() = (lastCellCenter.y - firstCellCenter.y) / (templateHeight - 1)

    fun screenCenterForCell(x: Int, y: Int): ScreenPoint? {
        if (x !in 0 until templateWidth || y !in 0 until templateHeight) return null
        return ScreenPoint(
            firstCellCenter.x + x * stepX + contentOffsetX,
            firstCellCenter.y + y * stepY + contentOffsetY
        )
    }

    fun containsScreenPoint(x: Float, y: Float): Boolean {
        val left = firstCellCenter.x + contentOffsetX
        val top = firstCellCenter.y + contentOffsetY
        val right = lastCellCenter.x + contentOffsetX
        val bottom = lastCellCenter.y + contentOffsetY
        return x >= left - stepX / 2f &&
            x <= right + stepX / 2f &&
            y >= top - stepY / 2f &&
            y <= bottom + stepY / 2f
    }

    companion object {
        const val MIN_CELL_STEP_PX = 3f
        const val MAX_CELL_STEP_PX = 300f
    }
}
