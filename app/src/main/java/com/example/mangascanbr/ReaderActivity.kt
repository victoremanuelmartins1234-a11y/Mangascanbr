package com.example.mangascanbr

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class ReaderActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private lateinit var translateBtn: Button
    private lateinit var scrollModeBtn: Button

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val requestSemaphore = Semaphore(1) // 1 página por vez (evita erro 429)

    private var apiKey: String = ""
    private var sourceLang: String = "ja"
    private var bubblesHidden: Boolean = false
    private var scrollModeActive: Boolean = false

    private val totalQueued = AtomicInteger(0)
    private val totalFinished = AtomicInteger(0)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        apiKey = (intent.getStringExtra("apiKey") ?: "").replace(Regex("\\s+"), "")
        sourceLang = intent.getStringExtra("lang") ?: "ja"
        val startUrl = intent.getStringExtra("url") ?: "https://www.google.com"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#FFFDF9"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 8, 8, 8)
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }

        urlInput = EditText(this).apply {
            hint = "Link do capítulo..."
            setText(startUrl)
            isSingleLine = true
            textSize = 12f
            imeOptions = EditorInfo.IME_ACTION_GO
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    loadTypedUrl()
                    true
                } else false
            }
        }

        val goBtn = Button(this).apply {
            text = "Ir"
            textSize = 11f
            minWidth = 0
            minimumWidth = 0
            setPadding(18, 8, 18, 8)
            setOnClickListener { loadTypedUrl() }
        }

        scrollModeBtn = Button(this).apply {
            text = "Rolagem"
            textSize = 11f
            minWidth = 0
            minimumWidth = 0
            setPadding(16, 8, 16, 8)
            setBackgroundColor(Color.parseColor("#E2E8F0"))
            setTextColor(Color.parseColor("#1E222D"))
            setOnClickListener { toggleScrollReaderMode() }
        }

        translateBtn = Button(this).apply {
            text = "Traduzir"
            textSize = 11f
            minWidth = 0
            minimumWidth = 0
            setPadding(18, 8, 18, 8)
            setBackgroundColor(Color.parseColor("#8ECAE6"))
            setTextColor(Color.parseColor("#1E222D"))
            setOnClickListener { triggerPageTranslation() }
        }

        val eyeBtn = Button(this).apply {
            text = "👁"
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
            setPadding(16, 8, 16, 8)
            setOnClickListener {
                bubblesHidden = !bubblesHidden
                val display = if (bubblesHidden) "none" else "block"
                webView.evaluateJavascript(
                    "document.querySelectorAll('.msbr-layer').forEach(function(el){ el.style.display = '$display'; });",
                    null
                )
            }
        }

        topBar.addView(urlInput)
        topBar.addView(goBtn)
        topBar.addView(scrollModeBtn)
        topBar.addView(translateBtn)
        topBar.addView(eyeBtn)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.mixedContentMode = WebSettings.
