package com.example.mangascanbr

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.widget.TextViewCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var floatingButton: TextView
    private lateinit var translationContainer: FrameLayout
    private lateinit var buttonParams: WindowManager.LayoutParams

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0
    private var currentLang = "ja"
    private var geminiApiKey = ""

    private lateinit var recognizer: TextRecognizer
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var isTranslating = false

    private data class DetectedBlock(val box: Rect, val text: String)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("data", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("data")
        }
        currentLang = intent?.getStringExtra("lang") ?: "ja"
        geminiApiKey = intent?.getStringExtra("apiKey") ?: ""

        if (resultCode != Activity.RESULT_OK || data == null || geminiApiKey.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        setupOcr(currentLang)
        setupScreenCapture(resultCode, data)
        setupOverlayViews()

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "manga_translator_channel"
        val channel = NotificationChannel(
            channelId,
            "MangaScanBR",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("MangaScanBR ativo")
            .setContentText("Toque no botão flutuante para traduzir ou segure para fechar.")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupOcr(lang: String) {
        recognizer = when (lang) {
            "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            "en" -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            else -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        }
    }

    private fun setupScreenCapture(resultCode: Int, data: Intent) {
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MangaCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )
    }

    private fun setupOverlayViews() {
        translationContainer = FrameLayout(this).apply {
            visibility = View.GONE
            setOnClickListener {
                removeAllViews()
                visibility = View.GONE
            }
        }

        val containerParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(translationContainer, containerParams)

        val btnBackground = GradientDrawable().apply {
            setColor(Color.parseColor("#E67C4DFF"))
            cornerRadius = 50f
            setStroke(3, Color.parseColor("#66FFFFFF"))
        }

        floatingButton = TextView(this).apply {
            text = "Traduzir"
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            background = btnBackground
            setPadding(32, 18, 32, 18)
        }

        buttonParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 32
            y = 300
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var longPressTriggered = false
        val longPressHandler = Handler(Looper.getMainLooper())
        val longPressRunnable = Runnable {
            longPressTriggered = true
            Toast.makeText(this, "MangaScanBR encerrado.", Toast.LENGTH_SHORT).show()
            stopSelf()
        }

        floatingButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = buttonParams.x
                    initialY = buttonParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    longPressTriggered = false
                    longPressHandler.postDelayed(longPressRunnable, 900)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.rawX - initialTouchX)
                    val dy = abs(event.rawY - initialTouchY)
                    if (dx > 15 || dy > 15) {
                        longPressHandler.removeCallbacks(longPressRunnable)
                    }
                    buttonParams.x = initialX + (event.rawX - initialTouchX).toInt()
                    buttonParams.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(floatingButton, buttonParams)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    if (!longPressTriggered) {
                        val dx = abs(event.rawX - initialTouchX)
                        val dy = abs(event.rawY - initialTouchY)
                        if (dx < 15 && dy < 15) {
                            if (translationContainer.visibility == View.VISIBLE) {
                                translationContainer.removeAllViews()
                                translationContainer.visibility = View.GONE
                            } else {
                                captureAndTranslate()
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(floatingButton, buttonParams)
    }

    private fun cleanTextForOcr(raw: String): String {
        return when (currentLang) {
            "ja" -> raw.replace("\n", "").replace(" ", "").trim()
            "en" -> {
                var cleaned = raw.replace("-\n", "")
                    .replace("\n", " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                val letters = cleaned.filter { it.isLetter() }
                if (letters.isNotEmpty() && letters.all { it.isUpperCase() }) {
                    cleaned = cleaned.lowercase(Locale.ENGLISH)
                        .replaceFirstChar { it.titlecase(Locale.ENGLISH) }
                }
                cleaned
            }
            else -> raw.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
        }
    }

    private fun translateBatchWithGemini(texts: List<String>): List<String> {
        val cleanKey = geminiApiKey.replace(Regex("\\s+"), "")
        val models = listOf(
            "gemini-4-hydrogen",
            "gemini-2.5-flash",
            "gemini-flash-latest"
        )

        val inputArray = JSONArray()
        texts.forEach { inputArray.put(it) }

        val prompt = """
            Você é um tradutor profissional de mangás (estilo scan/fansub) para português brasileiro (PT-BR).
            Traduza os diálogos abaixo de forma natural, fluida, informal quando combinar com a cena e concisa para caber dentro de balões de mangá.
            Corrija eventuais erros de OCR pelo contexto.
            Retorne EXCLUSIVAMENTE um array JSON de strings com exatamente ${texts.size} elementos na mesma ordem.

            Textos:
            $inputArray
        """.trimIndent()

        val body = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", prompt)
                ))
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.3)
                put("responseMimeType", "application/json")
            })
        }

        var lastError = "Nenhum modelo respondeu."

        for (model in models) {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$cleanKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connectTimeout = 15000
                readTimeout = 25000
                doOutput = true
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }

            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()

            if (status == 404) {
                lastError = "404 no modelo $model"
                continue
            }

            if (status !in 200..299) {
                throw RuntimeException("Erro Gemini ($status em $model):${responseText.take(120)}")
            }

            val json = JSONObject(responseText)
            val rawContent = json.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
                .trim()
                .removePrefix("```json")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()

            val translatedArray = JSONArray(rawContent)
            val result = mutableListOf<String>()
            for (i in 0 until translatedArray.length()) {
                result.add(translatedArray.getString(i))
            }
            return result
        }

        throw RuntimeException("Erro Gemini (404): $lastError")
    }

    private fun captureAndTranslate() {
        if (isTranslating) return
        isTranslating = true
        floatingButton.visibility = View.INVISIBLE
        translationContainer.visibility = View.GONE

        Handler(Looper.getMainLooper()).postDelayed({
            val image = imageReader?.acquireLatestImage()
            floatingButton.visibility = View.VISIBLE

            if (image == null) {
                isTranslating = false
                Toast.makeText(this, "Não foi possível capturar a tela. Tente novamente.", Toast.LENGTH_SHORT).show()
                return@postDelayed
            }

            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            val bitmap = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)
            image.close()

            val croppedBitmap = Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight)
            bitmap.recycle()

            floatingButton.text = "..."
            serviceScope.launch {
                try {
                    val visionText = recognizer.process(InputImage.fromBitmap(croppedBitmap, 0)).await()
                    croppedBitmap.recycle()

                    val blocks = mutableListOf<DetectedBlock>()
                    for (block in visionText.textBlocks) {
                        val box = block.boundingBox ?: continue
                        val cleaned = cleanTextForOcr(block.text)
                        if (cleaned.isEmpty()) continue
                        if (currentLang == "en" && cleaned.length < 2) continue
                        if (cleaned.all { !it.isLetter() }) continue
                        blocks.add(DetectedBlock(box, cleaned))
                    }

                    if (blocks.isEmpty()) {
                        Toast.makeText(this@OverlayService, "Nenhum texto encontrado.", Toast.LENGTH_SHORT).show()
                        return@launch
                    }

                    val translations = withContext(Dispatchers.IO) {
                        translateBatchWithGemini(blocks.map { it.text })
                    }

                    translationContainer.removeAllViews()
                    for (i in blocks.indices) {
                        val box = blocks[i].box
                        val translated = translations.getOrNull(i) ?: blocks[i].text

                        val bubbleBg = GradientDrawable().apply {
                            setColor(Color.parseColor("#FAFFFFFF"))
                            cornerRadius = 14f
                            setStroke(2, Color.parseColor("#22000000"))
                        }

                        val tv = TextView(this@OverlayService).apply {
                            text = translated
                            setTextColor(Color.parseColor("#111111"))
                            background = bubbleBg
                            setPadding(6, 4, 6, 4)
                            gravity = Gravity.CENTER
                            typeface = Typeface.DEFAULT_BOLD
                            includeFontPadding = false
                            setLineSpacing(0f, 0.92f)
                        }

                        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                            tv,
                            7,
                            15,
                            1,
                            TypedValue.COMPLEX_UNIT_SP
                        )

                        val padX = 8
                        val padY = 6
                        val width = (box.width() + padX * 2).coerceAtLeast(48).coerceAtMost(screenWidth - 16)
                        val height = (box.height() + padY * 2).coerceAtLeast(36).coerceAtMost(screenHeight - 16)
                        val left = (box.left - padX).coerceIn(4, (screenWidth - width - 4).coerceAtLeast(4))
                        val top = (box.top - padY).coerceIn(4, (screenHeight - height - 4).coerceAtLeast(4))

                        val lp = FrameLayout.LayoutParams(width, height).apply {
                            leftMargin = left
                            topMargin = top
                        }
                        translationContainer.addView(tv, lp)
                    }

                    translationContainer.visibility = View.VISIBLE
                } catch (e: Exception) {
                    Toast.makeText(this@OverlayService, "Erro: ${e.message}", Toast.LENGTH_LONG).show()
                } finally {
                    floatingButton.text = "Traduzir"
                    isTranslating = false
                }
            }
        }, 150)
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        if (::floatingButton.isInitialized) windowManager.removeView(floatingButton)
        if (::translationContainer.isInitialized) windowManager.removeView(translationContainer)
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        recognizer.close()
    }
}
