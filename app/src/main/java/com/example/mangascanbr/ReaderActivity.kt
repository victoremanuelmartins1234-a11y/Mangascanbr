package com.example.mangascanbr

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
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
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class ReaderActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var translationOverlay: FrameLayout
    private lateinit var statusBadge: TextView

    private lateinit var recognizer: TextRecognizer
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())

    private var currentLang = "en"
    private var autoMode = true
    private var isTranslating = false

    private val textCache = ConcurrentHashMap<String, String>()
    private val pageCache = ConcurrentHashMap<String, List<TranslatedBubble>>()

    private data class DetectedBlock(val box: Rect, val text: String)
    private data class MutableBlock(val box: Rect, val parts: MutableList<DetectedBlock>)
    private data class TranslatedBubble(val box: Rect, val text: String)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(colorHex: String, radiusDp: Int = 12, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        currentLang = intent.getStringExtra("lang") ?: "en"
        autoMode = intent.getBooleanExtra("autoMode", true)

        recognizer = when (currentLang) {
            "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }

        val prefs = getSharedPreferences("mangascan_prefs", MODE_PRIVATE)
        val lastUrl = prefs.getString("last_url", "https://www.google.com") ?: "https://www.google.com"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FFFDF9"))
        }

        // Barra superior do navegador
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#EAF4FB"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val btnBack = Button(this).apply {
            text = "◀"
            textSize = 14f
            setTextColor(Color.parseColor("#3A3D4D"))
            background = roundedBg("#FFFDF9", 10, "#8ECAE6")
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(6) }
            setOnClickListener { if (webView.canGoBack()) webView.goBack() }
        }

        urlInput = EditText(this).apply {
            setText(lastUrl)
            hint = "Cole o link do mangá..."
            textSize = 13f
            setTextColor(Color.parseColor("#3A3D4D"))
            setHintTextColor(Color.parseColor("#8B949E"))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            background = roundedBg("#FFFDF9", 10, "#8ECAE6")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(6) }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    loadFormattedUrl(text.toString())
                    true
                } else false
            }
        }

        val btnGo = Button(this).apply {
            text = "Ir"
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3A3D4D"))
            background = roundedBg("#8ECAE6", 10, "#3A3D4D")
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(40))
            setOnClickListener { loadFormattedUrl(urlInput.text.toString()) }
        }

        topBar.addView(btnBack)
        topBar.addView(urlInput)
        topBar.addView(btnGo)

        // Área do WebView + Camada de tradução + Botão do mascote
        val contentArea = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrEmpty()) {
                        urlInput.setText(url)
                        prefs.edit().putString("last_url", url).apply()
                    }
                    translationOverlay.removeAllViews()
                    translationOverlay.visibility = View.GONE

                    val cached = url?.let { pageCache[it] }
                    if (cached != null) {
                        renderBubbles(cached)
                    } else if (autoMode) {
                        handler.removeCallbacksAndMessages(null)
                        handler.postDelayed({ translateCurrentView(silentEmpty = true) }, 700L)
                    }
                }
            }
        }

        // Camada transparente para os balões (não bloqueia toques no WebView)
        translationOverlay = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Botão flutuante do mascote no canto inferior direito
        val mascotBtn = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FFFDF9"))
                setStroke(dp(3), Color.parseColor("#8ECAE6"))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            elevation = dp(6).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(58), dp(58), Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(16)
                bottomMargin = dp(20)
            }
            setOnClickListener {
                if (translationOverlay.visibility == View.VISIBLE) {
                    translationOverlay.removeAllViews()
                    translationOverlay.visibility = View.GONE
                } else {
                    translateCurrentView(silentEmpty = false)
                }
            }
            setOnLongClickListener {
                webView.url?.let { pageCache.remove(it) }
                translateCurrentView(silentEmpty = false)
                Toast.makeText(this@ReaderActivity, "Retraduzindo página...", Toast.LENGTH_SHORT).show()
                true
            }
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
            background = roundedBg("#E63946", 10)
            setPadding(dp(6), dp(1), dp(6), dp(1))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        }

        mascotBtn.addView(mascotIcon)
        mascotBtn.addView(statusBadge)

        contentArea.addView(webView)
        contentArea.addView(translationOverlay)
        contentArea.addView(mascotBtn)

        root.addView(topBar)
        root.addView(contentArea)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        loadFormattedUrl(lastUrl)
    }

    private fun loadFormattedUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return
        val finalUrl = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        webView.loadUrl(finalUrl)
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
                group.parts.sortedWith(compareByDescending<DetectedBlock> { it.box.centerX() }.thenBy { it.box.top })
            } else {
                group.parts.sortedWith(compareBy<DetectedBlock> { it.box.top }.thenBy { it.box.left })
            }
            val joiner = if (currentLang == "ja") "" else " "
            val combined = sortedParts.joinToString(joiner) { it.text }.replace(Regex("\\s+"), " ").trim()
            DetectedBlock(group.box, combined)
        }
    }

    private fun translateWithGoogleOnline(text: String, sourceLang: String): String {
        val cacheKey = "$sourceLang|$text"
        textCache[cacheKey]?.let { return it }

        val encoded = URLEncoder.encode(text, "UTF-8")
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sourceLang&tl=pt&dt=t&q=$encoded")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("User-Agent", "Mozilla/5.0")
            connectTimeout = 7000
            readTimeout = 7000
        }

        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        conn.disconnect()

        if (status !in 200..299) throw RuntimeException("Erro ($status)")

        val sentencesArray = JSONArray(responseText).getJSONArray(0)
        val result = StringBuilder()
        for (i in 0 until sentencesArray.length()) {
            result.append(sentencesArray.getJSONArray(i).optString(0, ""))
        }
        val finalText = result.toString().trim()
        if (finalText.isNotEmpty()) textCache[cacheKey] = finalText
        return finalText
    }

    private fun translateCurrentView(silentEmpty: Boolean) {
        if (isTranslating || webView.width <= 0 || webView.height <= 0) return
        isTranslating = true
        statusBadge.visibility = View.VISIBLE

        val currentUrl = webView.url
        val bitmap = Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        webView.draw(canvas)

        scope.launch {
            try {
                val visionText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
                bitmap.recycle()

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
                        Toast.makeText(this@ReaderActivity, "Nenhum texto encontrado.", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val translations = coroutineScope {
                    blocks.map { block ->
                        async(Dispatchers.IO) {
                            try {
                                translateWithGoogleOnline(block.text, currentLang)
                            } catch (_: Exception) {
                                block.text
                            }
                        }
                    }.awaitAll()
                }

                val bubbles = blocks.indices.map { i ->
                    TranslatedBubble(blocks[i].box, translations[i])
                }
                if (!currentUrl.isNullOrEmpty()) {
                    pageCache[currentUrl] = bubbles
                }
                renderBubbles(bubbles)
            } catch (e: Exception) {
                if (!silentEmpty) {
                    Toast.makeText(this@ReaderActivity, "Erro: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                statusBadge.visibility = View.GONE
                isTranslating = false
            }
        }
    }

    private fun renderBubbles(bubbles: List<TranslatedBubble>) {
        translationOverlay.removeAllViews()
        val maxW = webView.width
        val maxH = webView.height

        for (bubble in bubbles) {
            val box = bubble.box
            val tv = TextView(this).apply {
                text = bubble.text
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
                tv, 7, 15, 1, TypedValue.COMPLEX_UNIT_SP
            )

            val padX = 4
            val padY = 3
            val width = (box.width() + padX * 2).coerceAtLeast(44).coerceAtMost(maxW - 12)
            val height = (box.height() + padY * 2).coerceAtLeast(32).coerceAtMost(maxH - 12)
            val left = (box.left - padX).coerceIn(4, (maxW - width - 4).coerceAtLeast(4))
            val top = (box.top - padY).coerceIn(4, (maxH - height - 4).coerceAtLeast(4))

            val lp = FrameLayout.LayoutParams(width, height).apply {
                leftMargin = left
                topMargin = top
            }
            translationOverlay.addView(tv, lp)
        }
        translationOverlay.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        recognizer.close()
    }
}
