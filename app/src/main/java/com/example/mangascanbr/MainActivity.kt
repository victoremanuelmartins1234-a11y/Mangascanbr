package com.example.mangascanbr

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat

class MainActivity : AppCompatActivity() {

    private var selectedLang = "ja"
    private lateinit var apiKeyInput: EditText

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val apiKey = apiKeyInput.text.toString().trim()
            savePrefs(apiKey, selectedLang)

            val serviceIntent = Intent(this, OverlayService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
                putExtra("lang", selectedLang)
                putExtra("apiKey", apiKey)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, "Botão flutuante ativado! Abra o Chrome.", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "Permissão de captura negada.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun savePrefs(apiKey: String, lang: String) {
        getSharedPreferences("mangascan_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("gemini_api_key", apiKey)
            .putString("selected_lang", lang)
            .apply()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(colorHex: String, radiusDp: Int = 14, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        val prefs = getSharedPreferences("mangascan_prefs", Context.MODE_PRIVATE)
        val savedKey = prefs.getString("gemini_api_key", "") ?: ""
        selectedLang = prefs.getString("selected_lang", "ja") ?: "ja"

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F1115"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(36), dp(20), dp(28))
        }

        // Cabeçalho
        val title = TextView(this).apply {
            text = "MangaScanBR"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "Tradutor flutuante com IA para mangás"
            textSize = 13f
            setTextColor(Color.parseColor("#9AA0A6"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(24))
        }

        // Cartão de Configurações
        val configCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1A1D24", 16, "#2A2F3A")
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        val keyLabel = TextView(this).apply {
            text = "Chave da API do Gemini (Google AI Studio)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E8EAED"))
            setPadding(0, 0, 0, dp(8))
        }

        apiKeyInput = EditText(this).apply {
            hint = "Cole sua chave AIza... aqui"
            setHintTextColor(Color.parseColor("#6E7681"))
            setTextColor(Color.WHITE)
            textSize = 14f
            setText(savedKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = roundedBg("#12141A", 10, "#30363D")
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        val langLabel = TextView(this).apply {
            text = "Idioma original do mangá"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E8EAED"))
            setPadding(0, 0, 0, dp(8))
        }

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val rbJa = RadioButton(this).apply {
            text = "Japonês"
            setTextColor(Color.WHITE)
            id = 1
            isChecked = selectedLang == "ja"
            setPadding(0, 0, dp(12), 0)
        }
        val rbEn = RadioButton(this).apply {
            text = "Inglês"
            setTextColor(Color.WHITE)
            id = 2
            isChecked = selectedLang == "en"
            setPadding(0, 0, dp(12), 0)
        }
        val rbKo = RadioButton(this).apply {
            text = "Coreano"
            setTextColor(Color.WHITE)
            id = 3
            isChecked = selectedLang == "ko"
        }

        radioGroup.addView(rbJa)
        radioGroup.addView(rbEn)
        radioGroup.addView(rbKo)

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedLang = when (checkedId) {
                2 -> "en"
                3 -> "ko"
                else -> "ja"
            }
            savePrefs(apiKeyInput.text.toString().trim(), selectedLang)
        }

        configCard.addView(keyLabel)
        configCard.addView(apiKeyInput)
        configCard.addView(langLabel)
        configCard.addView(radioGroup)

        // Botões de Ação
        fun createStyledButton(label: String, bgHex: String, textHex: String = "#FFFFFF"): Button {
            return Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(textHex))
                background = roundedBg(bgHex, 14)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
        }

        val btnOverlay = createStyledButton("1. Permitir Sobreposição", "#2A2F3A").apply {
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } else {
                    Toast.makeText(this@MainActivity, "Sobreposição já está liberada!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val btnStart = createStyledButton("2. Iniciar Tradutor Flutuante", "#7C4DFF").apply {
            setOnClickListener {
                val key = apiKeyInput.text.toString().trim()
                if (key.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Cole sua chave da API do Gemini primeiro.", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "Primeiro libere a sobreposição (botão 1).", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                savePrefs(key, selectedLang)
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        val btnStop = createStyledButton("Parar Tradutor", "#3A2024", "#FF8A80").apply {
            setOnClickListener {
                stopService(Intent(this@MainActivity, OverlayService::class.java))
                Toast.makeText(this@MainActivity, "Tradutor encerrado.", Toast.LENGTH_SHORT).show()
            }
        }

        val tip = TextView(this).apply {
            text = "Dica: no Chrome, toque no botão roxo para traduzir, toque em qualquer lugar para limpar e segure o botão roxo para fechar."
            textSize = 12f
            setTextColor(Color.parseColor("#8B949E"))
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), 0)
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(configCard)
        root.addView(btnOverlay)
        root.addView(btnStart)
        root.addView(btnStop)
        root.addView(tip)

        scroll.addView(root)
        setContentView(scroll)
    }
}
