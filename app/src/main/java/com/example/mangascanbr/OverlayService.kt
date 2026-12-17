package com.example.mangascanbr

import android.annotation.SuppressLint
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
import android.os.SystemClock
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
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class OverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var floatingButton: FrameLayout? = null
    private var statusBadge: TextView? = null
    private var translationContainer: FrameLayout? = null
    private var buttonParams: WindowManager.LayoutParams? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var recognizer: TextRecognizer? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0
    private var currentLang = "ja"
    private var autoMode = true
    private var useAi = true
    private var geminiApiKey = ""

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val translationCache = ConcurrentHashMap<String, String>()

    private data class DetectedBlock(val box: Rect, val text: String)
    private data class MutableBlock(val box: Rect, val parts: MutableList<DetectedBlock>)
    private data class ActiveBubble(
        val view: TextView,
        val box: Rect,
        val normalizedSource: String
    )

    private val activeBubbles = mutableListOf<ActiveBubble>()

    private var isTranslating = false
    private var lastSample: IntArray? = null
    private var lastMoveTimeMs = 0L
    private var hasPendingScroll = false

    // Acompanha rolagem/zoom mantendo balões existentes, removendo os que saem em cima e traduzindo só o que surge embaixo
    private val autoCheckRunnable = object : Runnable {
        override fun run() {
            if (!autoMode) return

            if (!isTranslating) {
                val curr = acquireSampleSafely()
                if (curr != null) {
                    val prev = lastSample
                    val now = SystemClock.elapsedRealtime()

                    if (prev == null) {
                        lastSample = curr
                    } else {
                        val shiftPx = estimateVerticalShiftPx(prev, curr)
                        val changedRatio = diffRatio(prev, curr)

                        if (abs(shiftPx) >= dp(14) || changedRatio > 0.06f) {
                            if (abs(shiftPx) >= dp(8)) {
                                shiftAndPruneBubbles(shiftPx)
                            }
                            lastSample = curr
                            lastMoveTimeMs = now
                            hasPendingScroll = true
                        } else if (hasPendingScroll && (now - lastMoveTimeMs) >= 220L) {
                            lastSample = curr
                            hasPendingScroll = false
                            val bottomOnly = activeBubbles.isNotEmpty() && shiftPx <= 0
                            captureAndTranslate(silentEmpty = true, bottomOnly = bottomOnly)
                        }
                    }
                }
            }

            mainHandler.postDelayed(this, 130L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    @SuppressLint("DiscouragedApi")
    private fun loadMascotIcon(imageView: ImageView) {
        val drawableId = resources.getIdentifier("ic_mascote", "drawable", packageName)
        val resId = if (drawableId != 0) {
            drawableId
        } else {
            resources.getIdentifier("ic_mascote", "mipmap", packageName)
        }
        if (resId != 0) {
            imageView.setImageResource(resId)
        } else {
            imageView.setImageResource(android.R.drawable.ic_menu_search)
        }
    }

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
        useAi = intent?.getBooleanExtra("useAi", true) ?: true
        geminiApiKey = (intent?.getStringExtra("apiKey") ?: "").replace(Regex("\\s+"), "")

        if (resultCode != Activity.RESULT_OK || data == null || (useAi && geminiApiKey.isEmpty())) {
            stopSelf()
            return START_NOT_STICKY
        }

        cleanupActiveSession()
        setupOcr(currentLang)
        setupScreenCapture(resultCode, data)
        setupOverlayViews()

        if (autoMode) {
            mainHandler.postDelayed(autoCheckRunnable, 600L)
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "manga_translator_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "MangaScanBR",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("MangaScanBR ativo")
            .setContentText("Role ou dê zoom: balões seguem e o que sai em cima some.")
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
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            screenWidth = bounds.width()
            screenHeight = bounds.height()
            screenDensity = resources.displayMetrics.densityDpi
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
            screenDensity = metrics.densityDpi
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data)
        mediaProjection = projection

        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (mediaProjection === projection) {
                    stopSelf()
                }
            }
        }, mainHandler)

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 3)
        imageReader = reader

        virtualDisplay = projection?.createVirtualDisplay(
            "MangaCapture",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupOverlayViews() {
        val wm = windowManager ?: return

        val container = FrameLayout(this).apply {
            visibility = View.GONE
        }
        translationContainer = container

        val containerParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(container, containerParams)

        val buttonSize = dp(60)
        val btn = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FFFDF9"))
                setStroke(dp(3), Color.parseColor("#8ECAE6"))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            elevation = dp(6).toFloat()
        }
        floatingButton = btn

        val mascotIcon = ImageView(this).apply {
            loadMascotIcon(this)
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

        val badge = TextView(this).apply {
            text = if (useAi) "IA" else "..."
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
        statusBadge = badge

        btn.addView(mascotIcon)
        btn.addView(badge)

        val params = WindowManager.LayoutParams(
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
        buttonParams = params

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

        btn.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    longPressTriggered = false
                    mainHandler.postDelayed(longPressRunnable, 950)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(event.rawX - initialTouchX)
                    val dy = abs(event.rawY - initialTouchY)
                    if (dx > 15 || dy > 15) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    wm.updateViewLayout(btn, params)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!longPressTriggered) {
                        val dx = abs(event.rawX - initialTouchX)
                        val dy = abs(event.rawY - initialTouchY)
                        if (dx < 15 && dy < 15) {
                            if (activeBubbles.isNotEmpty()) {
                                clearAllBubbles()
                                lastSample = acquireSampleSafely()
                                hasPendingScroll = false
                            } else {
                                captureAndTranslate(silentEmpty = false, bottomOnly = false)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        wm.addView(btn, params)
    }

    private fun clearAllBubbles() {
        activeBubbles.clear()
        translationContainer?.removeAllViews()
        translationContainer?.visibility = View.GONE
    }

    // Desloca balões na direção do movimento e remove os que saem pela borda superior ou inferior
    private fun shiftAndPruneBubbles(deltaY: Int) {
        val container = translationContainer ?: return
        if (activeBubbles.isEmpty()) return

        val topCutoff = dp(36)
        val bottomCutoff = screenHeight - dp(24)
        val iterator = activeBubbles.iterator()

        while (iterator.hasNext()) {
            val item = iterator.next()
            item.box.offset(0, deltaY)
            if (item.box.bottom <= topCutoff || item.box.top >= bottomCutoff) {
                container.removeView(item.view)
                iterator.remove()
            } else {
                val lp = item.view.layoutParams as? FrameLayout.LayoutParams
                if (lp != null) {
                    val padX = 4
                    val padY = 3
                    val width = (item.box.width() + padX * 2).coerceAtLeast(44).coerceAtMost(screenWidth - 12)
                    val height = (item.box.height() + padY * 2).coerceAtLeast(32).coerceAtMost(screenHeight - 12)
                    val left = (item.box.left - padX).coerceIn(4, (screenWidth - width - 4).coerceAtLeast(4))
                    val top = (item.box.top - padY).coerceIn(4, (screenHeight - height - 4).coerceAtLeast(4))
                    lp.width = width
                    lp.height = height
                    lp.leftMargin = left
                    lp.topMargin = top
                    item.view.layoutParams = lp
                }
            }
        }

        if (activeBubbles.isEmpty()) {
            container.visibility = View.GONE
        }
    }

    private fun acquireSampleSafely(): IntArray? {
        val image = try {
            imageReader?.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            sampleFrameLuma(image)
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun sampleFrameLuma(image: Image): IntArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val imgW = image.width
        val imgH = image.height

        val startX = (imgW * 0.06f).toInt()
        val endX = (imgW * 0.94f).toInt()
        val startY = (imgH * 0.08f).toInt()
        val endY = (imgH * 0.90f).toInt()

        val cols = 16
        val rows = 28
        val sample = IntArray(cols * rows)
        val stepX = ((endX - startX) / cols).coerceAtLeast(1)
        val stepY = ((endY - startY) / rows).coerceAtLeast(1)

        var idx = 0
        for (r in 0 until rows) {
            val y = (startY + r * stepY).coerceAtMost(imgH - 1)
            val rowOffset = y * rowStride
            for (c in 0 until cols) {
                val x = (startX + c * stepX).coerceAtMost(imgW - 1)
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

    private fun diffRatio(prev: IntArray, curr: IntArray): Float {
        if (prev.size != curr.size || curr.isEmpty()) return 0f
        var changed = 0
        for (i in curr.indices) {
            if (abs(curr[i] - prev[i]) > 22) {
                changed++
            }
        }
        return changed.toFloat() / curr.size
    }

    // Estima deslocamento vertical em pixels de tela (negativo = rolou para baixo, conteúdo subiu)
    private fun estimateVerticalShiftPx(prev: IntArray, curr: IntArray): Int {
        val cols = 16
        val rows = 28
        if (prev.size != cols * rows || curr.size != cols * rows) return 0

        val stepY = (screenHeight * 0.82f) / rows
        var bestShiftRows = 0
        var bestScore = Float.MAX_VALUE

        for (shift in -8..8) {
            if (shift == 0) continue
            var sum = 0f
            var count = 0
            for (r in 0 until rows) {
                val targetR = r + shift
                if (targetR !in 0 until rows) continue
                for (c in 0 until cols) {
                    val a = prev[r * cols + c]
                    val b = curr[targetR * cols + c]
                    sum += abs(a - b)
                    count++
                }
            }
            if (count > 0) {
                val avg = sum / count
                if (avg < bestScore) {
                    bestScore = avg
                    bestShiftRows = shift
                }
            }
        }

        return if (bestScore < 28f) (bestShiftRows * stepY).toInt() else 0
    }

    private fun normalizeText(text: String): String {
        return text.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), "")
    }

    private fun normalizeCacheKey(sourceLang: String, text: String, prefix: String): String {
        return "$prefix|$sourceLang|${normalizeText(text)}"
    }

    private fun copyImageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val imgW = image.width
        val imgH = image.height
        val rowPadding = (rowStride - pixelStride * imgW).coerceAtLeast(0)
        val paddedWidth = imgW + rowPadding / pixelStride

        val fullBitmap = Bitmap.createBitmap(paddedWidth, imgH, Bitmap.Config.ARGB_8888)
        fullBitmap.copyPixelsFromBuffer(buffer)

        return if (paddedWidth == imgW) {
            fullBitmap
        } else {
            val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, imgW, imgH)
            fullBitmap.recycle()
            cropped
        }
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
            (overlapX >= minW * 0.35f && gapY <= dp(18)) ||
                (overlapY >= minH * 0.55f && gapX <= dp(12))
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

    private fun translateBatchWithGemini(texts: List<String>, sourceLang: String): List<String> {
        val result = MutableList(texts.size) { "" }
        val missingIndices = mutableListOf<Int>()
        val missingTexts = mutableListOf<String>()

        for (i in texts.indices) {
            val key = normalizeCacheKey(sourceLang, texts[i], "ai")
            val cached = translationCache[key]
            if (cached != null) {
                result[i] = cached
            } else {
                missingIndices.add(i)
                missingTexts.add(texts[i])
            }
        }

        if (missingTexts.isEmpty()) return result

        val langName = when (sourceLang) {
            "ja" -> "japonês"
            "ko" -> "coreano"
            else -> "inglês"
        }

        val inputJson = JSONArray()
        for (item in missingTexts) {
            inputJson.put(item)
        }

        val prompt = """
            Você é um tradutor de mangás para português do Brasil (PT-BR).
            Traduza cada fala do array JSON abaixo de $langName para PT-BR natural, coloquial e conciso (próprio para balão de mangá).
            Mantenha EXATAMENTE ${missingTexts.size} itens na mesma ordem.
            Retorne APENAS um JSON válido no formato {"translations":["..."]}.
            Falas:
            $inputJson
        """.trimIndent()

        val safetySettings = JSONArray().apply {
            val categories = listOf(
                "HARM_CATEGORY_HARASSMENT",
                "HARM_CATEGORY_HATE_SPEECH",
                "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                "HARM_CATEGORY_DANGEROUS_CONTENT"
            )
            for (cat in categories) {
                put(JSONObject().apply {
                    put("category", cat)
                    put("threshold", "BLOCK_NONE")
                })
            }
        }

        val body = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(
                    JSONObject().put("text", prompt)
                ))
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            })
            put("safetySettings", safetySettings)
        }

        val models = listOf(
            "gemini-3.5-flash-lite",
            "gemini-2.5-flash-lite",
            "gemini-2.5-flash"
        )

        var lastError = "Modelos Gemini indisponíveis"

        for (model in models) {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$geminiApiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connectTimeout = 8000
                readTimeout = 13000
                doOutput = true
            }

            val status: Int
            val responseText: String
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            } finally {
                conn.disconnect()
            }

            if (status == 404 || status == 503 || status == 429) {
                lastError = "HTTP $status em $model"
                continue
            }

            if (status !in 200..299) {
                val apiMsg = try {
                    JSONObject(responseText).optJSONObject("error")?.optString("message", "") ?: ""
                } catch (_: Exception) {
                    ""
                }
                throw RuntimeException("Erro Gemini ($status): ${apiMsg.take(90)}")
            }

            val parsedList = parseGeminiTranslations(responseText, missingTexts.size)
            for (idx in missingIndices.indices) {
                val originalIndex = missingIndices[idx]
                val translated = parsedList.getOrNull(idx)?.trim().orEmpty()
                val finalVal = if (translated.isNotEmpty()) translated else texts[originalIndex]
                result[originalIndex] = finalVal
                if (translated.isNotEmpty()) {
                    translationCache[normalizeCacheKey(sourceLang, texts[originalIndex], "ai")] = translated
                }
            }
            return result
        }

        throw RuntimeException(lastError)
    }

    private fun parseGeminiTranslations(responseText: String, expectedSize: Int): List<String> {
        val root = JSONObject(responseText)
        val candidates = root.optJSONArray("candidates")
            ?: throw RuntimeException("Resposta vazia da IA")
        if (candidates.length() == 0) {
            throw RuntimeException("IA não retornou candidatos")
        }

        val content = candidates.getJSONObject(0).optJSONObject("content")
            ?: throw RuntimeException("Conteúdo bloqueado ou vazio na IA")
        val parts = content.optJSONArray("parts")
            ?: throw RuntimeException("Partes ausentes na resposta da IA")

        val rawTextBuilder = StringBuilder()
        for (i in 0 until parts.length()) {
            rawTextBuilder.append(parts.getJSONObject(i).optString("text", ""))
        }

        val cleaned = rawTextBuilder.toString()
            .trim()
            .replace(Regex("^```(?:json)?\\s*"), "")
            .replace(Regex("\\s*```$"), "")
            .trim()

        val jsonArray: JSONArray = if (cleaned.startsWith("[")) {
            JSONArray(cleaned)
        } else {
            val obj = JSONObject(cleaned)
            obj.optJSONArray("translations")
                ?: obj.optJSONArray("traducoes")
                ?: run {
                    var found: JSONArray? = null
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val arr = obj.optJSONArray(keys.next())
                        if (arr != null) {
                            found = arr
                            break
                        }
                    }
                    found ?: throw RuntimeException("Formato JSON inesperado da IA")
                }
        }

        val out = mutableListOf<String>()
        for (i in 0 until expectedSize) {
            out.add(if (i < jsonArray.length()) jsonArray.optString(i, "") else "")
        }
        return out
    }

    private fun translateWithGoogleOnline(text: String, sourceLang: String): String {
        val key = normalizeCacheKey(sourceLang, text, "gt")
        translationCache[key]?.let { return it }

        val encoded = URLEncoder.encode(text, "UTF-8")
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sourceLang&tl=pt&dt=t&q=$encoded")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("User-Agent", "Mozilla/5.0")
            connectTimeout = 7000
            readTimeout = 7000
        }

        val status: Int
        val responseText: String
        try {
            status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } finally {
            conn.disconnect()
        }

        if (status !in 200..299) {
            throw RuntimeException("Erro Google Tradutor ($status)")
        }

        val sentencesArray = JSONArray(responseText).getJSONArray(0)
        val result = StringBuilder()
        for (i in 0 until sentencesArray.length()) {
            result.append(sentencesArray.getJSONArray(i).optString(0, ""))
        }
        val finalText = result.toString().trim()
        if (finalText.isNotEmpty()) {
            translationCache[key] = finalText
        }
        return finalText
    }

    private fun flashDoneBadge() {
        val badge = statusBadge ?: return
        badge.text = "OK"
        badge.visibility = View.VISIBLE
        mainHandler.postDelayed({
            if (!isTranslating) {
                badge.text = if (useAi) "IA" else "..."
                badge.visibility = View.GONE
            }
        }, 550L)
    }

    private fun isAlreadyCovered(block: DetectedBlock): Boolean {
        val norm = normalizeText(block.text)
        for (existing in activeBubbles) {
            if (existing.normalizedSource == norm && norm.isNotEmpty()) return true
            val overlapX = minOf(existing.box.right, block.box.right) - maxOf(existing.box.left, block.box.left)
            val overlapY = minOf(existing.box.bottom, block.box.bottom) - maxOf(existing.box.top, block.box.top)
            if (overlapX > 0 && overlapY > 0) {
                val area = overlapX * overlapY
                val blockArea = (block.box.width() * block.box.height()).coerceAtLeast(1)
                if (area.toFloat() / blockArea > 0.35f) return true
            }
        }
        return false
    }

    private fun captureAndTranslate(silentEmpty: Boolean, bottomOnly: Boolean) {
        val btn = floatingButton ?: return
        val container = translationContainer ?: return
        val ocr = recognizer ?: return
        if (isTranslating) return

        isTranslating = true
        btn.visibility = View.INVISIBLE
        container.visibility = View.INVISIBLE

        try {
            imageReader?.acquireLatestImage()?.close()
        } catch (_: Exception) {
        }

        mainHandler.postDelayed({
            val bitmap: Bitmap? = try {
                val image = imageReader?.acquireLatestImage()
                if (image != null) {
                    try {
                        copyImageToBitmap(image)
                    } finally {
                        image.close()
                    }
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }

            btn.visibility = View.VISIBLE
            if (activeBubbles.isNotEmpty()) {
                container.visibility = View.VISIBLE
            }

            if (bitmap == null) {
                isTranslating = false
                if (!silentEmpty) {
                    Toast.makeText(this, "Não foi possível capturar a tela. Tente novamente.", Toast.LENGTH_SHORT).show()
                }
                lastSample = acquireSampleSafely()
                return@postDelayed
            }

            statusBadge?.text = if (useAi) "IA" else "..."
            statusBadge?.visibility = View.VISIBLE

            serviceScope.launch {
                try {
                    val visionText = try {
                        ocr.process(InputImage.fromBitmap(bitmap, 0)).await()
                    } finally {
                        bitmap.recycle()
                    }

                    val rawBlocks = mutableListOf<DetectedBlock>()
                    val minBottomForScroll = if (bottomOnly) (screenHeight * 0.45f).toInt() else 0

                    for (block in visionText.textBlocks) {
                        val box = block.boundingBox ?: continue
                        if (bottomOnly && box.centerY() < minBottomForScroll) continue
                        val rawJoined = block.lines.joinToString("\n") { it.text }
                        val cleaned = cleanTextForOcr(rawJoined)
                        if (cleaned.isEmpty()) continue
                        if (currentLang == "en" && cleaned.length < 2) continue
                        if (cleaned.all { !it.isLetter() }) continue
                        rawBlocks.add(DetectedBlock(box, cleaned))
                    }

                    val merged = mergeNearbyBlocks(rawBlocks)
                    val newBlocks = if (bottomOnly) {
                        merged.filter { !isAlreadyCovered(it) }
                    } else {
                        merged
                    }

                    if (newBlocks.isEmpty()) {
                        statusBadge?.visibility = View.GONE
                        if (!silentEmpty && activeBubbles.isEmpty()) {
                            Toast.makeText(this@OverlayService, "Nenhum texto encontrado.", Toast.LENGTH_SHORT).show()
                        }
                        return@launch
                    }

                    val translations: List<String> = if (useAi) {
                        withContext(Dispatchers.IO) {
                            translateBatchWithGemini(newBlocks.map { it.text }, currentLang)
                        }
                    } else {
                        coroutineScope {
                            newBlocks.map { block ->
                                async(Dispatchers.IO) {
                                    try {
                                        translateWithGoogleOnline(block.text, currentLang)
                                    } catch (_: Exception) {
                                        block.text
                                    }
                                }
                            }.awaitAll()
                        }
                    }

                    appendBubbles(container, newBlocks, translations, replaceExisting = !bottomOnly)
                    flashDoneBadge()
                } catch (e: Exception) {
                    statusBadge?.visibility = View.GONE
                    Toast.makeText(
                        this@OverlayService,
                        e.message ?: "Erro ao traduzir",
                        Toast.LENGTH_LONG
                    ).show()
                } finally {
                    isTranslating = false
                    lastSample = acquireSampleSafely()
                }
            }
        }, 70L)
    }

    private fun appendBubbles(
        container: FrameLayout,
        blocks: List<DetectedBlock>,
        translations: List<String>,
        replaceExisting: Boolean
    ) {
        if (replaceExisting) {
            activeBubbles.clear()
            container.removeAllViews()
        }

        for (i in blocks.indices) {
            val box = Rect(blocks[i].box)
            val translated = translations.getOrElse(i) { blocks[i].text }

            val tv = TextView(this).apply {
                text = translated
                setTextColor(Color.parseColor("#3A3D4D"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#FAFFFDF9"))
                    cornerRadius = 14f
                    setStroke(2, Color.parseColor("#553A3D4D"))
                }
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
            container.addView(tv, lp)
            activeBubbles.add(ActiveBubble(tv, box, normalizeText(blocks[i].text)))
        }

        container.visibility = View.VISIBLE
    }

    private fun cleanupActiveSession() {
        mainHandler.removeCallbacksAndMessages(null)
        isTranslating = false
        lastSample = null
        lastMoveTimeMs = 0L
        hasPendingScroll = false
        activeBubbles.clear()

        val wm = windowManager
        floatingButton?.let {
            try {
                wm?.removeView(it)
            } catch (_: Exception) {
            }
        }
        translationContainer?.let {
            try {
                wm?.removeView(it)
            } catch (_: Exception) {
            }
        }
        floatingButton = null
        statusBadge = null
        translationContainer = null

        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.close()
        imageReader = null

        val oldProjection = mediaProjection
        mediaProjection = null
        oldProjection?.stop()

        recognizer?.close()
        recognizer = null
    }

    override fun onDestroy() {
        super.onDestroy()
        cleanupActiveSession()
        serviceScope.cancel()
    }
}
