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

    private val desktopUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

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
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = desktopUserAgent

            addJavascriptInterface(MangaBridge(), "MangaBridge")

            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    urlInput.setText(url)
                    scrollModeActive = false
                    totalQueued.set(0)
                    totalFinished.set(0)
                    updateButtonsUi()
                }
            }
        }

        root.addView(topBar)
        root.addView(webView)
        setContentView(root)

        webView.loadUrl(startUrl)
    }

    private fun updateButtonsUi() {
        runOnUiThread {
            scrollModeBtn.text = if (scrollModeActive) "Rolagem ON" else "Rolagem"
            scrollModeBtn.setBackgroundColor(
                Color.parseColor(if (scrollModeActive) "#B5EAD7" else "#E2E8F0")
            )

            val total = totalQueued.get()
            val done = totalFinished.get()
            if (total == 0) {
                translateBtn.text = "Traduzir"
                translateBtn.setBackgroundColor(Color.parseColor("#8ECAE6"))
            } else if (done < total) {
                translateBtn.text = "$done/$total..."
                translateBtn.setBackgroundColor(Color.parseColor("#FFDAC1"))
            } else {
                translateBtn.text = "✓ $done/$total"
                translateBtn.setBackgroundColor(Color.parseColor("#B5EAD7"))
            }
        }
    }

    private fun loadTypedUrl() {
        var url = urlInput.text.toString().trim()
        if (url.isEmpty()) return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://$url"
        }
        webView.loadUrl(url)
    }

    private val promoteHiResJs = """
        function __msbrPromoteHiRes() {
            document.querySelectorAll('img').forEach(function(img) {
                var hiRes = img.getAttribute('data-full-src') ||
                            img.getAttribute('data-original') ||
                            img.getAttribute('data-src') ||
                            img.getAttribute('data-lazy-src') ||
                            img.getAttribute('data-url');
                if (hiRes && hiRes.indexOf('http') === 0 && img.src !== hiRes) {
                    img.src = hiRes;
                    return;
                }
                var srcset = img.getAttribute('srcset');
                if (srcset) {
                    var bestUrl = '';
                    var bestScore = 0;
                    srcset.split(',').forEach(function(part) {
                        var tokens = part.trim().split(/\s+/);
                        if (tokens.length >= 1) {
                            var score = tokens[1] ? parseFloat(tokens[1]) : 1;
                            if (score >= bestScore) {
                                bestScore = score;
                                bestUrl = tokens[0];
                            }
                        }
                    });
                    if (bestUrl && bestUrl.indexOf('http') === 0 && img.src !== bestUrl) {
                        img.src = bestUrl;
                    }
                }
            });
        }
    """.trimIndent()

    private fun toggleScrollReaderMode() {
        val js = """
            (function() {
                if (window.__msbrScrollMode) {
                    var moved = window.__msbrMovedNodes || [];
                    moved.forEach(function(item) {
                        if (item.placeholder && item.placeholder.parentNode) {
                            item.placeholder.parentNode.insertBefore(item.node, item.placeholder);
                            item.placeholder.remove();
                        }
                        if (item.node && item.node.style) {
                            item.node.style.cssText = item.origCss || '';
                        }
                    });
                    window.__msbrMovedNodes = [];

                    var strip = document.getElementById('msbr-reader-strip');
                    if (strip) strip.remove();

                    var hidden = window.__msbrHiddenBodyChildren || [];
                    hidden.forEach(function(item) {
                        if (item.el) item.el.style.display = item.origDisplay;
                    });
                    window.__msbrHiddenBodyChildren = [];

                    document.body.style.background = window.__msbrOrigBodyBg || '';
                    document.body.style.margin = window.__msbrOrigBodyMargin || '';
                    window.__msbrScrollMode = false;
                    MangaBridge.onScrollModeChanged(false);
                    return;
                }

                $promoteHiResJs
                __msbrPromoteHiRes();

                var imgs = Array.from(document.querySelectorAll('img')).filter(function(img) {
                    var src = img.currentSrc || img.src || '';
                    if (!src || src.startsWith('data:')) return false;
                    if (img.closest('header, footer, nav, aside, a[href]')) return false;
                    var w = img.naturalWidth || 0;
                    var h = img.naturalHeight || 0;
                    return w >= 480 && h >= 550;
                });

                if (imgs.length === 0) {
                    MangaBridge.showToast('Nenhuma página grande de mangá encontrada. Abra um capítulo primeiro.');
                    return;
                }

                var targets = [];
                imgs.forEach(function(img) {
                    var node = (img.parentElement && img.parentElement.classList.contains('msbr-wrap'))
                        ? img.parentElement
                        : img;
                    if (targets.indexOf(node) === -1) targets.push(node);
                });

                window.__msbrOrigBodyBg = document.body.style.background;
                window.__msbrOrigBodyMargin = document.body.style.margin;

                var strip = document.createElement('div');
                strip.id = 'msbr-reader-strip';
                strip.style.position = 'relative';
                strip.style.width = '100%';
                strip.style.maxWidth = '1000px';
                strip.style.margin = '0 auto';
                strip.style.padding = '0';
                strip.style.background = '#121212';
                strip.style.display = 'flex';
                strip.style.flexDirection = 'column';
                strip.style.alignItems = 'center';

                window.__msbrMovedNodes = [];
                targets.forEach(function(node) {
                    var placeholder = document.createElement('span');
                    placeholder.style.display = 'none';
                    if (node.parentNode) {
                        node.parentNode.insertBefore(placeholder, node);
                    }
                    window.__msbrMovedNodes.push({
                        node: node,
                        placeholder: placeholder,
                        origCss: node.style.cssText
                    });

                    node.style.display = 'block';
                    node.style.width = 'auto';
                    node.style.maxWidth = '100%';
                    node.style.height = 'auto';
                    node.style.margin = '0 auto';
                    node.style.padding = '0';
                    node.style.imageRendering = 'high-quality';

                    if (node.classList && node.classList.contains('msbr-wrap')) {
                        var innerImg = node.querySelector('img');
                        if (innerImg) {
                            innerImg.style.width = 'auto';
                            innerImg.style.maxWidth = '100%';
                            innerImg.style.height = 'auto';
                            innerImg.style.display = 'block';
                            innerImg.style.imageRendering = 'high-quality';
                        }
                    }
                    strip.appendChild(node);
                });

                window.__msbrHiddenBodyChildren = [];
                Array.from(document.body.children).forEach(function(child) {
                    if (child === strip) return;
                    window.__msbrHiddenBodyChildren.push({
                        el: child,
                        origDisplay: child.style.display
                    });
                    child.style.display = 'none';
                });

                document.body.style.background = '#121212';
                document.body.style.margin = '0';
                document.body.appendChild(strip);
                window.scrollTo(0, 0);

                setTimeout(function() {
                    if (window.__msbrFitAll) window.__msbrFitAll();
                }, 150);

                window.__msbrScrollMode = true;
                MangaBridge.onScrollModeChanged(true);
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
    }

    private fun triggerPageTranslation() {
        if (apiKey.isEmpty()) {
            Toast.makeText(this, "Chave da API do Gemini não configurada.", Toast.LENGTH_LONG).show()
            return
        }

        val currentPageUrl = webView.url ?: ""

        val js = """
            (function() {
                if (!window.__msbrMap) window.__msbrMap = new Map();

                $promoteHiResJs
                __msbrPromoteHiRes();

                window.__msbrFitBubble = function(div) {
                    var h = div.clientHeight || 24;
                    var size = Math.min(18, Math.max(9, Math.round(h * 0.36)));
                    div.style.height = div.dataset.origH || '';
                    div.style.fontSize = size + 'px';
                    while (size > 7.5 && (div.scrollHeight > div.clientHeight + 2 || div.scrollWidth > div.clientWidth + 2)) {
                        size -= 0.5;
                        div.style.fontSize = size + 'px';
                    }
                    if (div.scrollHeight > div.clientHeight + 2) {
                        div.style.height = 'auto';
                        div.style.minHeight = div.dataset.origH || 'auto';
                        div.style.zIndex = '5';
                    }
                };

                window.__msbrFitAll = function() {
                    document.querySelectorAll('.msbr-bubble').forEach(function(div) {
                        window.__msbrFitBubble(div);
                    });
                };

                if (!window.__msbrResizeBound) {
                    window.__msbrResizeBound = true;
                    window.addEventListener('resize', function() {
                        setTimeout(function() {
                            if (window.__msbrFitAll) window.__msbrFitAll();
                        }, 180);
                    });
                }

                window.__msbrRender = function(id, bubblesJson) {
                    var img = window.__msbrMap.get(id);
                    if (!img) return;
                    img.dataset.msbrPending = '0';
                    img.dataset.msbrDone = '1';

                    var bubbles = [];
                    try { bubbles = JSON.parse(bubblesJson); } catch (e) { return; }

                    var wrapper = img.parentElement;
                    if (!wrapper || !wrapper.classList.contains('msbr-wrap')) {
                        wrapper = document.createElement('div');
                        wrapper.className = 'msbr-wrap';
                        wrapper.style.position = 'relative';
                        wrapper.style.display = 'inline-block';
                        wrapper.style.width = 'auto';
                        wrapper.style.maxWidth = '100%';
                        wrapper.style.lineHeight = '0';
                        img.parentNode.insertBefore(wrapper, img);
                        wrapper.appendChild(img);
                        img.style.width = 'auto';
                        img.style.maxWidth = '100%';
                        img.style.height = 'auto';
                        img.style.display = 'block';
                    }

                    var old = wrapper.querySelector('.msbr-layer');
                    if (old) old.remove();

                    var layer = document.createElement('div');
                    layer.className = 'msbr-layer';
                    layer.style.position = 'absolute';
                    layer.style.inset = '0';
                    layer.style.pointerEvents = 'none';
                    layer.style.overflow = 'visible';

                    var created = [];
                    bubbles.forEach(function(b) {
                        if (!b.text_pt || !Array.isArray(b.box_2d) || b.box_2d.length !== 4) return;
                        var ymin = b.box_2d[0], xmin = b.box_2d[1], ymax = b.box_2d[2], xmax = b.box_2d[3];

                        var top = Math.max(0, Math.min(98, (ymin / 10) - 0.6));
                        var left = Math.max(0, Math.min(96, (xmin / 10) - 0.6));
                        var height = Math.max(3, Math.min(100 - top, ((ymax - ymin) / 10) + 1.2));
                        var width = Math.max(5, Math.min(100 - left, ((xmax - xmin) / 10) + 1.2));

                        var div = document.createElement('div');
                        div.className = 'msbr-bubble';
                        div.textContent = b.text_pt;
                        div.dataset.origH = height + '%';
                        div.style.position = 'absolute';
                        div.style.top = top + '%';
                        div.style.left = left + '%';
                        div.style.width = width + '%';
                        div.style.height = height + '%';
                        div.style.background = 'rgba(255, 253, 249, 0.96)';
                        div.style.color = '#1E222D';
                        div.style.border = '1px solid rgba(58, 61, 77, 0.35)';
                        div.style.borderRadius = '8px';
                        div.style.padding = '3px 5px';
                        div.style.boxSizing = 'border-box';
                        div.style.display = 'flex';
                        div.style.alignItems = 'center';
                        div.style.justifyContent = 'center';
                        div.style.textAlign = 'center';
                        div.style.fontFamily = 'system-ui, -apple-system, sans-serif';
                        div.style.fontWeight = '700';
                        div.style.lineHeight = '1.15';
                        div.style.wordBreak = 'break-word';
                        div.style.overflowWrap = 'break-word';
                        layer.appendChild(div);
                        created.push(div);
                    });

                    wrapper.appendChild(layer);
                    requestAnimationFrame(function() {
                        created.forEach(function(d) { window.__msbrFitBubble(d); });
                    });
                };

                window.__msbrMarkFailed = function(id) {
                    var img = window.__msbrMap.get(id);
                    if (img) {
                        img.dataset.msbrPending = '0';
                        delete img.dataset.msbrDone;
                    }
                };

                var imgs = Array.from(document.querySelectorAll('img')).filter(function(img) {
                    var src = img.currentSrc || img.src || '';
                    if (!src || src.startsWith('data:')) return false;
                    if (img.dataset.msbrDone === '1' || img.dataset.msbrPending === '1') return false;
                    if (img.closest('header, footer, nav, aside, a[href]')) return false;
                    var w = img.naturalWidth || 0;
                    var h = img.naturalHeight || 0;
                    return w >= 480 && h >= 550;
                });

                imgs.sort(function(a, b) {
                    return a.getBoundingClientRect().top - b.getBoundingClientRect().top;
                });

                if (imgs.length === 0) {
                    MangaBridge.showToast('Nenhuma página nova para traduzir.');
                    return;
                }

                imgs.forEach(function(img, idx) {
                    var id = 'msbr_' + Date.now() + '_' + idx;
                    img.dataset.msbrId = id;
                    img.dataset.msbrPending = '1';
                    window.__msbrMap.set(id, img);
                    var src = img.currentSrc || img.src;
                    var base64 = '';
                    try {
                        if (img.complete && img.naturalWidth > 0) {
                            var maxSide = 1600;
                            var w = img.naturalWidth;
                            var h = img.naturalHeight;
                            if (w > maxSide || h > maxSide) {
                                var s = maxSide / Math.max(w, h);
                                w = Math.round(w * s);
                                h = Math.round(h * s);
                            }
                            var c = document.createElement('canvas');
                            c.width = w;
                            c.height = h;
                            c.getContext('2d').drawImage(img, 0, 0, w, h);
                            base64 = c.toDataURL('image/jpeg', 0.9).split(',')[1] || '';
                        }
                    } catch (e) {
                        base64 = '';
                    }
                    MangaBridge.translateImage(id, src, base64, '$currentPageUrl');
                });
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
        fun onScrollModeChanged(active: Boolean) {
            scrollModeActive = active
            updateButtonsUi()
        }

        @JavascriptInterface
        fun translateImage(id: String, imageUrl: String, base64FromCanvas: String, refererUrl: String) {
            totalQueued.incrementAndGet()
            updateButtonsUi()

            scope.launch {
                requestSemaphore.withPermit {
                    try {
                        val bubblesJson = withContext(Dispatchers.IO) {
                            callGeminiVision(imageUrl, base64FromCanvas, refererUrl)
                        }
                        val escaped = JSONObject.quote(bubblesJson)
                        webView.evaluateJavascript(
                            "window.__msbrRender && window.__msbrRender('$id', $escaped);",
                            null
                        )
                    } catch (e: Exception) {
                        webView.evaluateJavascript(
                            "window.__msbrMarkFailed && window.__msbrMarkFailed('$id');",
                            null
                        )
                        Toast.makeText(
                            this@ReaderActivity,
                            "Falha: ${e.message?.take(80)}",
                            Toast.LENGTH_SHORT
                        ).show()
                    } finally {
                        totalFinished.incrementAndGet()
                        updateButtonsUi()
                    }
                }
            }
        }
    }

    private suspend fun callGeminiVision(
        imageUrl: String,
        base64FromCanvas: String,
        refererUrl: String
    ): String {
        val base64Data = if (base64FromCanvas.isNotEmpty()) {
            base64FromCanvas
        } else {
            val cookies = CookieManager.getInstance().getCookie(imageUrl) ?: ""
            val conn = (URL(imageUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", desktopUserAgent)
                if (refererUrl.isNotEmpty()) setRequestProperty("Referer", refererUrl)
                if (cookies.isNotEmpty()) setRequestProperty("Cookie", cookies)
                connectTimeout = 12000
                readTimeout = 20000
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
            Você é um tradutor profissional de mangás para português do Brasil (PT-BR).
            Encontre todos os balões de fala, pensamentos e caixas de narração nesta imagem em $langLabel.
            Traduza de forma natural, concisa e fluida para caber no balão.
            Retorne APENAS um JSON válido no formato:
            {"bubbles":[{"text_pt":"...","box_2d":[ymin,xmin,ymax,xmax]}]}
            onde box_2d usa escala 0 a 1000. Se não houver texto legível, retorne {"bubbles":[]}.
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

        val models = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash")
        val errors = mutableListOf<String>()

        for (model in models) {
            for (attempt in 1..2) {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    connectTimeout = 12000
                    readTimeout = 25000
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

                if (status == 429 || status == 503) {
                    errors.add("$model: HTTP $status")
                    if (attempt == 1) {
                        delay(2500)
                        continue
                    } else {
                        break
                    }
                }
                if (status == 404) {
                    errors.add("$model: HTTP 404")
                    break
                }
                if (status !in 200..299) {
                    throw RuntimeException("$model: HTTP $status")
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
        }

        throw RuntimeException(errors.joinToString(" | ").ifEmpty { "Modelos indisponíveis" })
    }

    override fun onBackPressed() {
        if (scrollModeActive) {
            toggleScrollReaderMode()
        } else if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        webView.destroy()
    }
}
