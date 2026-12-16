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
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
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
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var floatingButton: FrameLayout
    private lateinit var statusBadge: TextView
    private lateinit var translationContainer: FrameLayout
    private lateinit var buttonParams: WindowManager.LayoutParams

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0
    private var currentLang = "ja"
    private var autoMode = true
    private var geminiApiKey = ""

    private lateinit var recognizer: TextRecognizer
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val translationCache = ConcurrentHashMap<String, String>()
    private var isTranslating = false
    private var lastFrameSample: IntArray? = null

    private data class DetectedBlock(val box: Rect, val text: String)
    private data class MutableBlock(val box: Rect, val parts: MutableList<DetectedBlock>)

    private val autoCheckRunnable = object : Runnable {
        override fun run() {
            if (autoMode && !isTranslating) {
                val image = imageReader?.acquireLatestImage()
                if (image != null) {
                    val sample = sampleFrameLuma(image)
                    image.close()

                    if (lastFrameSample == null) {
                        lastFrameSample = sample
                    } else if (hasScreenChanged(lastFrameSample, sample)) {
                        lastFrameSample = null
                        translationContainer.removeAllViews()
                        translationContainer.visibility = View.GONE
                        captureAndTranslate(delayMs = 250L, silentEmpty = true)
                    }
                }
            }
            if (autoMode) {
                mainHandler.postDelayed(this, 400L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
        autoMode = intent?.getBooleanExtra("autoMode", true) ?: true
        geminiApiKey = intent?.getStringExtra("apiKey") ?: ""

        if (resultCode != Activity.RESULT_OK || data == null || geminiApiKey.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        setupOcr(currentLang)
        setupScreenCapture(resultCode, data)
        setupOverlayViews()

        if (autoMode) {
            mainHandler.postDelayed(autoCheckRunnable, 900L)
        }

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
            .setContentText("Toque no mascote para traduzir ou segure para fechar.")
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
        }, mainHandler)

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
        }

        val containerParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(translationContainer, containerParams)

        val buttonSize = dp(60)
        floatingButton = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FFFDF9"))
                setStroke(dp(3), Color.parseColor("#8ECAE6"))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            elevation = dp(6).toFloat()
        }

        val mascotIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_mascote)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        statusBadge = TextView(this).apply {
            text = "..."
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FFFDF9"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E63946"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(6), dp(1), dp(6), dp(1))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        }

        floatingButton.addView(mascotIcon)
        floatingButton.addView(statusBadge)

        buttonParams = WindowManager.LayoutParams(
            buttonSize,
            buttonSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(160)
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var longPressTriggered = false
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
                    mainHandler.postDelayed(longPressRunnable, 900)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.rawX - initialTouchX)
                    val dy = abs(event.rawY - initialTouchY)
                    if (dx > 15 || dy > 15) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    buttonParams.x = initialX + (event.rawX - initialTouchX).toInt()
                    buttonParams.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(floatingButton, buttonParams)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressTriggered) {
                        val dx = abs(event.rawX - initialTouchX)
                        val dy = abs(event.rawY - initialTouchY)
                        if (dx < 15 && dy < 15) {
                            if (translationContainer.visibility == View.VISIBLE) {
                                translationContainer.removeAllViews()
                                translationContainer.visibility = View.GONE
                                scheduleBaselineCapture()
                            } else {
                                captureAndTranslate(delayMs = 80L, silentEmpty = false)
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

    private fun sampleFrameLuma(image: Image): IntArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val cols = 20
        val rows = 30
        val sample = IntArray(cols * rows)
        val stepX = (screenWidth / cols).coerceAtLeast(1)
        val stepY = (screenHeight / rows).coerceAtLeast(1)
        var idx = 0
        for (r in 0 until rows) {
            val y = (r * stepY).coerceAtMost(screenHeight - 1)
            val rowOffset = y * rowStride
            for (c in 0 until cols) {
                val x = (c * stepX).coerceAtMost(screenWidth - 1)
                val pos = rowOffset + x * pixelStride
                if (pos + 2 < buffer.limit()) {
                    val red = buffer.get(pos).toInt() and 0xFF
                    val green = buffer.get(pos + 1).toInt() and 0xFF
                    val blue = buffer.get(pos + 2).toInt() and 0xFF
                    sample[idx] = (red + green + blue) / 3
                }
                idx++
            }
        }
        return sample
    }

    private fun hasScreenChanged(prev: IntArray?, curr: IntArray): Boolean {
        if (prev == null || prev.size != curr.size) return false
        var changed = 0
        for (i in curr.indices) {
            if (abs(curr[i] - prev[i]) > 25) {
                changed++
            }
        }
        return changed.toFloat() / curr.size > 0.14f
    }

    private fun scheduleBaselineCapture() {
        if (!autoMode) return
        mainHandler.postDelayed({
            if (!isTranslating) {
                val img = imageReader?.acquireLatestImage()
                if (img != null) {
                    lastFrameSample = sampleFrameLuma(img)
                    img.close()
                }
            }
        }, 200L)
    }

    private fun cleanTextForOcr(raw: String): String {
        return when (currentLang) {
            "ja" -> raw.replace("\n", "").replace(" ", "").trim()
            "en" -> {
                var cleaned = raw
                    .replace(Regex("-\\s*\\n\\s*"), "- ")
                    .replace("\n", " ")
                    .replace("|", "I")
                    .replace(Regex("([.!?…])([A-Za-z])"), "$1 $2")
                    .replace(Regex("\\s+"), " ")
                    .trim()

                val letters = cleaned.filter { it.isLetter() }
                val upperCount = letters.count { it.isUpperCase() }
                if (letters.isNotEmpty() && upperCount.toFloat() / letters.length >= 0.7f) {
                    cleaned = cleaned.lowercase(Locale.ENGLISH)
                        .replaceFirstChar { it.titlecase(Locale.ENGLISH) }
                }

                cleaned.replace(Regex("\\bl\\b"), "I")
                    .replace(Regex("\\bl'"), "I'")
                    .replace(Regex("([.!?]\\s+)([a-z])")) { m ->
                        m.groupValues[1] + m.groupValues[2].uppercase(Locale.ENGLISH)
                    }
            }
            else -> raw.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
        }
    }

    private fun shouldMerge(a: Rect, b: Rect): Boolean {
        if (Rect.intersects(a, b)) return true

        val overlapX = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val overlapY = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        val minW = minOf(a.width(), b.width()).coerceAtLeast(1)
        val minH = minOf(a.height(), b.height()).coerceAtLeast(1)

        val gapX = maxOf(0, maxOf(a.left - b.right, b.left - a.right))
        val gapY = maxOf(0, maxOf(a.top - b.bottom, b.top - a.bottom))

        return if (currentLang == "ja") {
            (overlapY >= minH * 0.35f && gapX <= dp(14)) ||
                (overlapX >= minW * 0.45f && gapY <= dp(12))
        } else {
            val maxVertGap = dp(18)
            val maxHorizGap = dp(12)
            (overlapX >= minW * 0.35f && gapY <= maxVertGap) ||
                (overlapY >= minH * 0.55f && gapX <= maxHorizGap)
        }
    }

    private fun mergeNearbyBlocks(rawBlocks: List<DetectedBlock>): List<DetectedBlock> {
        if (rawBlocks.size <= 1) return rawBlocks

        val items = rawBlocks.map { MutableBlock(Rect(it.box), mutableListOf(it)) }.toMutableList()
        var mergedAny = true

        while (mergedAny) {
            mergedAny = false
            outer@ for (i in items.indices) {
                for (j in i + 1 until items.size) {
                    if (shouldMerge(items[i].box, items[j].box)) {
                        items[i].box.union(items[j].box)
                        items[i].parts.addAll(items[j].parts)
                        items.removeAt(j)
                        mergedAny = true
                        break@outer
                    }
                }
            }
        }

        return items.map { group ->
            val sortedParts = if (currentLang == "ja") {
                group.parts.sortedWith(
                    compareByDescending<DetectedBlock> { it.box.centerX() }.thenBy { it.box.top }
                )
            } else {
                group.parts.sortedWith(
                    compareBy<DetectedBlock> { it.box.top }.thenBy { it.box.left }
                )
            }
            val joiner = if (currentLang == "ja") "" else " "
            val combined = sortedParts.joinToString(joiner) { it.text }
                .replace(Regex("\\s+"), " ")
                .trim()
            DetectedBlock(group.box, combined)
        }
    }

    private fun translateWithFlashLite(text: String, sourceLang: String): String {
        val cacheKey = "flash35lite|$sourceLang|$text"
        translationCache[cacheKey]?.let { return it }

        val cleanKey = geminiApiKey.replace(Regex("\\s+"), "")
        val models = listOf(
            "gemini-3.5-flash-lite",
            "gemini-2.5-flash-lite"
        )

        val prompt = """
            Traduza para português do Brasil (PT-BR) natural e curto, ideal para balão de mangá ($sourceLang -> pt-BR).
            Responda somente com a tradução final, sem aspas nem explicações:
            $text
        """.trimIndent()

        val body = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", prompt)
                ))
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
            })
        }

        for (model in models) {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$cleanKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connectTimeout = 7000
                readTimeout = 10000
                doOutput = true
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()

            if (status == 404 || status == 503 || status == 429) {
                continue
            }
            if (status !in 200..299) {
                throw RuntimeException("Erro Gemini ($status)")
            }

            val json = JSONObject(responseText)
            val translated = json.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
                .trim()

            if (translated.isNotEmpty()) {
                translationCache[cacheKey] = translated
            }
            return translated
        }

        throw RuntimeException("Modelo indisponível no momento")
    }

    private fun captureAndTranslate(delayMs: Long = 80L, silentEmpty: Boolean = false) {
        if (isTranslating) return
        isTranslating = true
        floatingButton.visibility = View.INVISIBLE
        translationContainer.visibility = View.GONE

        mainHandler.postDelayed({
            val image = imageReader?.acquireLatestImage()
            floatingButton.visibility = View.VISIBLE

            if (image == null) {
                isTranslating = false
                if (!silentEmpty) {
                    Toast.makeText(this, "Não foi possível capturar a tela. Tente novamente.", Toast.LENGTH_SHORT).show()
                }
                scheduleBaselineCapture()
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

            statusBadge.visibility = View.VISIBLE
            serviceScope.launch {
                try {
                    val visionText = recognizer.process(InputImage.fromBitmap(croppedBitmap, 0)).await()
                    croppedBitmap.recycle()

                    val rawBlocks = mutableListOf<DetectedBlock>()
                    for (block in visionText.textBlocks) {
                        val box = block.boundingBox ?: continue
                        val rawJoined = block.lines.joinToString("\n") { it.text }
                        val cleaned = cleanTextForOcr(rawJoined)
                        if (cleaned.isEmpty()) continue
                        if (currentLang == "en" && cleaned.length < 2) continue
                        if (cleaned.all { !it.isLetter() }) continue
                        rawBlocks.add(DetectedBlock(box, cleaned))
                    }

                    val blocks = mergeNearbyBlocks(rawBlocks)

                    if (blocks.isEmpty()) {
                        if (!silentEmpty) {
                            Toast.makeText(this@OverlayService, "Nenhum texto encontrado.", Toast.LENGTH_SHORT).show()
                        }
                        return@launch
                    }

                    val translations = coroutineScope {
                        blocks.map { block ->
                            async(Dispatchers.IO) {
                                try {
                                    translateWithFlashLite(block.text, currentLang)
                                } catch (_: Exception) {
                                    block.text
                                }
                            }
                        }.awaitAll()
                    }

                    translationContainer.removeAllViews()
                    for (i in blocks.indices) {
                        val box = blocks[i].box
                        val translated = translations[i]

                        val bubbleBg = GradientDrawable().apply {
                            setColor(Color.parseColor("#FAFFFDF9"))
                            cornerRadius = 14f
                            setStroke(2, Color.parseColor("#553A3D4D"))
                        }

                        val tv = TextView(this@OverlayService).apply {
                            text = translated
                            setTextColor(Color.parseColor("#3A3D4D"))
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

                        val padX = 4
                        val padY = 3
                        val width = (box.width() + padX * 2).coerceAtLeast(44).coerceAtMost(screenWidth - 12)
                        val height = (box.height() + padY * 2).coerceAtLeast(32).coerceAtMost(screenHeight - 12)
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
                    if (!silentEmpty) {
                        Toast.makeText(this@OverlayService, "Erro: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    statusBadge.visibility = View.GONE
                    isTranslating = false
                    scheduleBaselineCapture()
                }
            }
        }, delayMs)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        if (::floatingButton.isInitialized) windowManager.removeView(floatingButton)
        if (::translationContainer.isInitialized) windowManager.removeView(translationContainer)
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        recognizer.close()
    }
}
