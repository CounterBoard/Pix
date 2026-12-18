package app.pix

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
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.pix.model.PixelArt
import app.pix.model.PixelArtProcessor
import app.pix.overlay.TemplateOverlayService
import java.io.File
import java.io.FileOutputStream

class MainActivity : ComponentActivity() {
    private var sourceBitmap: Bitmap? = null
    private var pixelArt: PixelArt? = null
    private var savedTemplate: File? = null
    private lateinit var widthInput: EditText
    private lateinit var dimensionsLabel: TextView
    private lateinit var preview: ImageView

    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) loadImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        buildScreen()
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
            text = "Загрузите изображение и задайте ширину сетки. Высота рассчитывается автоматически."
            textSize = 14f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 8, bottom = 16))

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
            ViewGroup.LayoutParams.MATCH_PARENT, dp(280)
        ).apply { topMargin = dp(16) })

        root.addView(actionButton("Показать полупрозрачный шаблон поверх Telegram") {
            showOverlay()
        }, marginParams(top = 16))

        root.addView(actionButton("Остановить отображение шаблона") {
            stopService(Intent(this, TemplateOverlayService::class.java))
        }, marginParams(top = 8))

        root.addView(TextView(this).apply {
            text = "Следующий этап: калибровка карты, распознавание её ячеек и пошаговое размещение. Автоматическая установка пикселей пока не включена."
            textSize = 13f
            setTextColor(0xFF9CA3AF.toInt())
        }, marginParams(top = 18))

        setContentView(scroll)
    }

    private fun applySystemBarInsets(view: View) {
        val baseLeft = dp(20)
        val baseTop = dp(20)
        val baseRight = dp(20)
        val baseBottom = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            target.updatePadding(
                left = baseLeft + bars.left,
                top = baseTop + bars.top,
                right = baseRight + bars.right,
                bottom = baseBottom + bars.bottom
            )
            insets
        }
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
        if (width == null || width !in 1..512) {
            widthInput.error = "Введите число от 1 до 512"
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

    private fun actionButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun marginParams(top: Int = 0, bottom: Int = 0) =
        matchWrap().apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }
}
