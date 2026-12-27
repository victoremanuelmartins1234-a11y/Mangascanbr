package com.example.mangascanbr

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

class ReaderActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var urlInput: EditText
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var apiKey: String = ""
    private var sourceLang: String = "ja"
    private var bubblesHidden: Boolean = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        apiKey = (intent.getStringExtra("apiKey") ?: "").replace(Regex("\\s+"), "")
        sourceLang = intent.getStringExtra("lang") ?: "ja"
        val startUrl = intent.getStringExtra("url") ?: "https://www.google.com"

        // Layout raiz vertical criado em código (dispensa XML)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#FFFDF9"))
        }

        // Barra superior compacta
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 12, 12, 12)
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }

        urlInput = EditText(this).apply {
            hint = "Cole o link do capítulo..."
            setText(startUrl)
            isSingleLine = true
            textSize = 13f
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
            textSize = 12f
            setOnClickListener { loadTypedUrl() }
        }

        val translateBtn = Button(this).apply {
            text = "Traduzir"
            textSize = 12f
            setBackgroundColor(Color.parseColor("#8ECAE6"))
            setTextColor(Color.parseColor("#1E222D"))
            setOnClickListener { triggerPageTranslation() }
        }

        val eyeBtn = Button(this).apply {
            text = "👁"
            textSize = 13f
            setOnClickListener {
                bubblesHidden = !bubblesHidden
                val display = if (bubblesHidden) "none" else "block"
                webView.evaluateJavascript(
                    "document.querySelectorAll('.msbr-layer').forEach(el => el.style.display = '$display');",
                    null
                )
            }
        }

        topBar.addView(urlInput)
        topBar.addView(goBtn)
        topBar.addView(translateBtn)
        topBar.addView(eyeBtn)

        // WebView com zoom nativo e suporte a JS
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
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = settings.userAgentString.replace("; wv", "")

            addJavascriptInterface(MangaBridge(), "MangaBridge")

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    urlInput.setText(url)
                }
            }
        }

        root.addView(topBar)
        root.addView(webView)
        setContentView(root)

        webView.loadUrl(startUrl)
    }

    private fun loadTypedUrl() {
        var url = urlInput.text.toString().trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://$url"
        }
        webView.loadUrl(url)
    }

    private fun triggerPageTranslation() {
        if (apiKey.isEmpty()) {
            Toast.makeText(this, "Chave da API do Gemini não configurada.", Toast.LENGTH_LONG).show()
            return
        }

        Toast.makeText(this, "Buscando páginas para traduzir...", Toast.LENGTH_SHORT).show()

        val js = """
            (function() {
                if (!window.__msbrMap) window.__msbrMap = new Map();
                const imgs = Array.from(document.querySelectorAll('img')).filter(img => {
                    const src = img.currentSrc || img.src || '';
                    if (!src || src.startsWith('data:')) return false;
                    if (img.dataset.msbrDone === '1') return false;
                    const r = img.getBoundingClientRect();
                    return (img.naturalWidth >= 320 || r.width >= 260) &&
                           (img.naturalHeight >= 320 || r.height >= 260);
                });

                if (imgs.length === 0) {
                    MangaBridge.showToast('Nenhuma imagem nova de mangá encontrada.');
                    return;
                }

                imgs.forEach((img, idx) => {
                    const id = 'msbr_' + Date.now() + '_' + idx;
                    img.dataset.msbrId = id;
                    img.dataset.msbrDone = '1';
                    window.__msbrMap.set(id, img);
                    const src = img.currentSrc || img.src;
                    let base64 = '';
                    try {
                        const maxSide = 1400;
                        let w = img.naturalWidth || 800;
                        let h = img.naturalHeight || 1200;
                        if (w > maxSide || h > maxSide) {
                            const s = maxSide / Math.max(w, h);
                            w = Math.round(w * s);
                            h = Math.round(h * s);
                        }
                        const c = document.createElement('canvas');
                        c.width = w;
                        c.height = h;
                        c.getContext('2d').drawImage(img, 0, 0, w, h);
                        base64 = c.toDataURL('image/jpeg', 0.85).split(',')[1] || '';
                    } catch (e) {
                        base64 = '';
                    }
                    MangaBridge.translateImage(id, src, base64);
                });

                window.__msbrRender = function(id, bubblesJson) {
                    const img = window.__msbrMap.get(id);
                    if (!img) return;
                    let bubbles = [];
                    try { bubbles = JSON.parse(bubblesJson); } catch (e) { return; }

                    let wrapper = img.parentElement;
                    if (!wrapper || !wrapper.classList.contains('msbr-wrap')) {
                        wrapper = document.createElement('div');
                        wrapper.className = 'msbr-wrap';
                        wrapper.style.position = 'relative';
                        wrapper.style.display = 'inline-block';
                        wrapper.style.width = '100%';
                        wrapper.style.maxWidth = '100%';
                        wrapper.style.lineHeight = '0';
                        img.parentNode.insertBefore(wrapper, img);
                        wrapper.appendChild(img);
                        img.style.width = '100%';
                    }

                    const old = wrapper.querySelector('.msbr-layer');
                    if (old) old.remove();

                    const layer = document.createElement('div');
                    layer.className = 'msbr-layer';
                    layer.style.position = 'absolute';
                    layer.style.inset = '0';
                    layer.style.pointerEvents = 'none';
                    layer.style.overflow = 'hidden';

                    bubbles.forEach(b => {
                        if (!b.text_pt || !Array.isArray(b.box_2d) || b.box_2d.length !== 4) return;
                        const [ymin, xmin, ymax, xmax] = b.box_2d;
                        const top = Math.max(0, Math.min(100, ymin / 10));
                        const left = Math.max(0, Math.min(100, xmin / 10));
                        const height = Math.max(2.5, Math.min(100 - top, (ymax - ymin) / 10));
                        const width = Math.max(4, Math.min(100 - left, (xmax - xmin) / 10));

                        const div = document.createElement('div');
                        div.textContent = b.text_pt;
                        div.style.position = 'absolute';
                        div.style.top = top + '%';
                        div.style.left = left + '%';
                        div.style.width = width + '%';
                        div.style.height = height + '%';
                        div.style.background = 'rgba(255, 253, 249, 0.96)';
                        div.style.color = '#1E222D';
                        div.style.border = '1px solid rgba(58, 61, 77, 0.35)';
                        div.style.borderRadius = '8px';
                        div.style.padding = '2px 4px';
                        div.style.boxSizing = 'border-box';
                        div.style.display = 'flex';
                        div.style.alignItems = 'center';
                        div.style.justifyContent = 'center';
                        div.style.textAlign = 'center';
                        div.style.fontWeight = 'bold';
                        div.style.fontSize = 'clamp(9px, 2.2vw, 15px)';
                        div.style.lineHeight = '1.12';
                        div.style.overflow = 'hidden';
                        layer.appendChild(div);
                    });

                    wrapper.appendChild(layer);
                };
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
    }

    inner class MangaBridge {
        @JavascriptInterface
        fun showToast(msg: String) {
            runOnUiThread {
                Toast.makeText(this@ReaderActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun translateImage(id: String, imageUrl: String, base64FromCanvas: String) {
            scope.launch {
                try {
                    val bubblesJson = withContext(Dispatchers.IO) {
                        callGeminiVision(imageUrl, base64FromCanvas)
                    }
                    val escaped = JSONObject.quote(bubblesJson)
                    webView.evaluateJavascript("window.__msbrRender && window.__msbrRender('$id', $escaped);", null)
                } catch (e: Exception) {
                    Toast.makeText(this@ReaderActivity, "Erro: ${e.message?.take(60)}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun callGeminiVision(imageUrl: String, base64FromCanvas: String): String {
        val base64Data = if (base64FromCanvas.isNotEmpty()) {
            base64FromCanvas
        } else {
            val conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "Mozilla/5.0")
                connectTimeout = 10000
                readTimeout = 15000
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            Base64.getEncoder().encodeToString(bytes)
        }

        val langLabel = when (sourceLang) {
            "ja" -> "japonês"
            "ko" -> "coreano"
            else -> "inglês"
        }

        val prompt = """
            Você é um tradutor de mangás para português do Brasil (PT-BR).
            Encontre todos os balões de fala e narração nesta imagem em $langLabel.
            Retorne APENAS um JSON válido no formato:
            {"bubbles":[{"text_pt":"...","box_2d":[ymin,xmin,ymax,xmax]}]}
            onde box_2d usa escala 0 a 1000. Se não houver texto, retorne {"bubbles":[]}.
        """.trimIndent()

        val body = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray()
                    .put(JSONObject().put("text", prompt))
                    .put(JSONObject().put("inline_data", JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", base64Data)
                    ))
                )
            ))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            })
        }

        val models = listOf("gemini-3.5-flash-lite", "gemini-2.5-flash-lite", "gemini-2.5-flash")
        var lastError = "Modelos indisponíveis"

        for (model in models) {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connectTimeout = 10000
                readTimeout = 20000
                doOutput = true
            }

            val status: Int
            val respText: String
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            } finally {
                conn.disconnect()
            }

            if (status == 404 || status == 429 || status == 503) {
                lastError = "HTTP $status em $model"
                continue
            }
            if (status !in 200..299) {
                throw RuntimeException("HTTP $status")
            }

            val root = JSONObject(respText)
            val raw = root.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .optString("text", "{\"bubbles\":[]}")
                .trim()
                .replace(Regex("^```(?:json)?\\s*"), "")
                .replace(Regex("\\s*```$"), "")
                .trim()

            return JSONObject(raw).optJSONArray("bubbles")?.toString() ?: "[]"
        }

        throw RuntimeException(lastError)
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        webView.destroy()
    }
}
