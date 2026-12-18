package app.pix.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.max
import kotlin.math.min

class CalibrationPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val markerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val baseRect = RectF()
    private val imageRect = RectF()
    private var bitmap: Bitmap? = null
    private var firstPoint: PointF? = null
    private var secondPoint: PointF? = null
    private var pointListener: ((Int, PointF) -> Unit)? = null
    private var viewScale = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var moved = false
    private var multiTouch = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val previous = viewScale
                viewScale = (viewScale * detector.scaleFactor).coerceIn(1f, 16f)
                val factor = viewScale / previous
                offsetX = detector.focusX - (detector.focusX - offsetX) * factor
                offsetY = detector.focusY - (detector.focusY - offsetY) * factor
                clampOffsets()
                invalidate()
                return true
            }
        }
    )

    init {
        setBackgroundColor(Color.rgb(25, 29, 46))
        isClickable = true
        contentDescription = "Предпросмотр карты. Увеличьте двумя пальцами и коснитесь центра первой, затем последней ячейки шаблона."
    }

    fun setFrame(frame: Bitmap) {
        val previous = bitmap
        val dimensionsChanged = previous == null ||
            previous.width != frame.width || previous.height != frame.height
        bitmap = frame
        if (dimensionsChanged) {
            firstPoint = null
            secondPoint = null
            resetZoom()
        }
        invalidate()
    }

    fun setOnCalibrationPoint(listener: (pointNumber: Int, point: PointF) -> Unit) {
        pointListener = listener
    }

    fun clearPoints() {
        firstPoint = null
        secondPoint = null
        invalidate()
    }

    fun getCalibrationPoints(): Pair<PointF, PointF>? {
        val first = firstPoint ?: return null
        val second = secondPoint ?: return null
        return first to second
    }

    fun getFrameSize(): Pair<Int, Int>? {
        val frame = bitmap ?: return null
        return frame.width to frame.height
    }

    fun resetZoom() {
        viewScale = 1f
        offsetX = 0f
        offsetY = 0f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val frame = bitmap ?: run {
            drawHint(canvas, "Сначала запустите захват экрана Telegram")
            return
        }

        val fitScale = min(width.toFloat() / frame.width, height.toFloat() / frame.height)
        val drawWidth = frame.width * fitScale
        val drawHeight = frame.height * fitScale
        val left = (width - drawWidth) / 2f
        val top = (height - drawHeight) / 2f
        baseRect.set(left, top, left + drawWidth, top + drawHeight)

        imageRect.set(
            baseRect.left * viewScale + offsetX,
            baseRect.top * viewScale + offsetY,
            baseRect.right * viewScale + offsetX,
            baseRect.bottom * viewScale + offsetY
        )

        canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.drawBitmap(frame, null, imageRect, imagePaint)

        firstPoint?.let {
            drawMarker(canvas, it, Color.rgb(34, 197, 94), "1")
        }
        secondPoint?.let {
            drawMarker(canvas, it, Color.rgb(250, 204, 21), "2")
        }
        canvas.restore()

        if (firstPoint == null) {
            drawHint(canvas, "Точка 1: верхняя левая ячейка")
        } else if (secondPoint == null) {
            drawHint(canvas, "Точка 2: нижняя правая ячейка")
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                moved = false
                multiTouch = false
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouch = true
                moved = true
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1) {
                    multiTouch = true
                    moved = true
                } else if (viewScale > 1f && !scaleDetector.isInProgress) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    if (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop) {
                        moved = true
                    }
                    if (moved) {
                        offsetX += dx
                        offsetY += dy
                        clampOffsets()
                        invalidate()
                    }
                }
                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!moved && !multiTouch && !scaleDetector.isInProgress) {
                    handleTap(event.x, event.y)
                }
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> return true
        }
        return true
    }

    private fun handleTap(touchX: Float, touchY: Float) {
        val frame = bitmap ?: return
        if (!imageRect.contains(touchX, touchY)) return

        val imageX = ((touchX - imageRect.left) / imageRect.width() * frame.width)
            .coerceIn(0f, frame.width - 1f)
        val imageY = ((touchY - imageRect.top) / imageRect.height() * frame.height)
            .coerceIn(0f, frame.height - 1f)
        val point = PointF(imageX, imageY)

        val number = when {
            firstPoint == null -> {
                firstPoint = point
                1
            }
            secondPoint == null -> {
                secondPoint = point
                2
            }
            else -> {
                firstPoint = point
                secondPoint = null
                1
            }
        }
        pointListener?.invoke(number, point)
        invalidate()
    }

    private fun clampOffsets() {
        if (baseRect.isEmpty) return
        val scaledLeft = baseRect.left * viewScale
        val scaledTop = baseRect.top * viewScale
        val scaledRight = baseRect.right * viewScale
        val scaledBottom = baseRect.bottom * viewScale

        offsetX = if (scaledRight - scaledLeft <= width) {
            (width - (scaledRight - scaledLeft)) / 2f - scaledLeft
        } else {
            offsetX.coerceIn(width - scaledRight, -scaledLeft)
        }
        offsetY = if (scaledBottom - scaledTop <= height) {
            (height - (scaledBottom - scaledTop)) / 2f - scaledTop
        } else {
            offsetY.coerceIn(height - scaledBottom, -scaledTop)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun drawMarker(canvas: Canvas, point: PointF, color: Int, label: String) {
        val x = imageRect.left + point.x / (bitmap?.width ?: 1) * imageRect.width()
        val y = imageRect.top + point.y / (bitmap?.height ?: 1) * imageRect.height()
        markerPaint.color = color
        markerFill.color = color
        val radius = dp(12f)
        canvas.drawCircle(x, y, radius, markerFill)
        markerPaint.color = Color.WHITE
        canvas.drawCircle(x, y, radius, markerPaint)
        markerFill.color = Color.BLACK
        markerFill.textSize = dp(12f)
        markerFill.textAlign = Paint.Align.CENTER
        canvas.drawText(label, x, y + dp(4f), markerFill)
    }

    private fun drawHint(canvas: Canvas, text: String) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(13f)
            textAlign = Paint.Align.CENTER
            setShadowLayer(dp(4f), 0f, 1f, Color.BLACK)
        }
        canvas.drawText(text, width / 2f, height - dp(14f), paint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
