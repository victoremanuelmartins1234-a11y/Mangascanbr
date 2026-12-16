package com.example.mangascanbr

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat

class MainActivity : AppCompatActivity() {

    private var selectedLang = "ja"
    private var autoMode = true
    private lateinit var apiKeyInput: EditText

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val apiKey = apiKeyInput.text.toString().trim()
            if (apiKey.isEmpty()) {
                Toast.makeText(this, "Insira a chave da API do Gemini.", Toast.LENGTH_SHORT).show()
                return@registerForActivityResult
            }
            savePrefs(selectedLang, autoMode, apiKey)

            val serviceIntent = Intent(this, OverlayService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
                putExtra("lang", selectedLang)
                putExtra("autoMode", autoMode)
                putExtra("apiKey", apiKey)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            Toast.makeText(this, "Mascote flutuante ativado! Abra o Moe Browser.", Toast.LENGTH_LONG).show()
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "Permissão de captura negada.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun savePrefs(lang: String, auto: Boolean, apiKey: String) {
        getSharedPreferences("mangascan_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("selected_lang", lang)
            .putBoolean("auto_mode", auto)
            .putString("gemini_api_key", apiKey)
            .apply()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun roundedBg(
        colorHex: String,
        radiusDp: Int = 16,
        strokeHex: String? = null,
        strokeWidthDp: Int = 2
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) {
                setStroke(dp(strokeWidthDp), Color.parseColor(strokeHex))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        val prefs = getSharedPreferences("mangascan_prefs", Context.MODE_PRIVATE)
        selectedLang = prefs.getString("selected_lang", "ja") ?: "ja"
        autoMode = prefs.getBoolean("auto_mode", true)
        val savedKey = prefs.getString("gemini_api_key", "") ?: ""

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#FFFDF9"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(32), dp(22), dp(28))
        }

        val avatarRing = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EAF4FB"))
                setStroke(dp(3), Color.parseColor("#8ECAE6"))
            }
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(dp(116), dp(116)).apply {
                bottomMargin = dp(14)
            }
        }

        val mascotView = ImageView(this).apply {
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
        avatarRing.addView(mascotView)

        val title = TextView(this).apply {
            text = "MangaScanBR"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3A3D4D"))
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "Tradutor flutuante com Gemini 3.5 Flash Lite"
            textSize = 13f
            setTextColor(Color.parseColor("#6B7080"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(22))
        }

        val configCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#EAF4FB", 18, "#8ECAE6", 2)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        val keyLabel = TextView(this).apply {
            text = "Chave da API (Gemini)"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3A3D4D"))
            setPadding(0, 0, 0, dp(6))
        }

        apiKeyInput = EditText(this).apply {
            setText(savedKey)
            hint = "Cole sua chave API aqui"
            textSize = 13f
            setTextColor(Color.parseColor("#3A3D4D"))
            setHintTextColor(Color.parseColor("#8B949E"))
            isSingleLine = true
            background = roundedBg("#FFFDF9", 12, "#8ECAE6", 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val langLabel = TextView(this).apply {
            text = "Idioma original do mangá"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3A3D4D"))
            setPadding(0, 0, 0, dp(10))
        }

        val radioTint = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_checked)
            ),
            intArrayOf(
                Color.parseColor("#E63946"),
                Color.parseColor("#3A3D4D")
            )
        )

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun createRadio(label: String, idVal: Int, checked: Boolean): RadioButton {
            return RadioButton(this).apply {
                text = label
                id = idVal
                isChecked = checked
                setTextColor(Color.parseColor("#3A3D4D"))
                typeface = Typeface.DEFAULT_BOLD
                buttonTintList = radioTint
                setPadding(0, 0, dp(12), 0)
            }
        }

        radioGroup.addView(createRadio("Japonês", 1, selectedLang == "ja"))
        radioGroup.addView(createRadio("Inglês", 2, selectedLang == "en"))
        radioGroup.addView(createRadio("Coreano", 3, selectedLang == "ko"))

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedLang = when (checkedId) {
                2 -> "en"
                3 -> "ko"
                else -> "ja"
            }
            savePrefs(selectedLang, autoMode, apiKeyInput.text.toString().trim())
        }

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#448ECAE6"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(14)
                bottomMargin = dp(12)
            }
        }

        val autoSwitch = Switch(this).apply {
            text = "Traduzir automático ao passar página"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3A3D4D"))
            isChecked = autoMode
            setOnCheckedChangeListener { _, isChecked ->
                autoMode = isChecked
                savePrefs(selectedLang, autoMode, apiKeyInput.text.toString().trim())
            }
        }

        configCard.addView(keyLabel)
        configCard.addView(apiKeyInput)
        configCard.addView(langLabel)
        configCard.addView(radioGroup)
        configCard.addView(divider)
        configCard.addView(autoSwitch)

        fun createStyledButton(
            label: String,
            bgHex: String,
            textHex: String = "#3A3D4D",
            strokeHex: String = "#3A3D4D"
        ): Button {
            return Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(textHex))
                background = roundedBg(bgHex, 16, strokeHex, 2)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                stateListAnimator = null
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
        }

        val btnOverlay = createStyledButton(
            "1. Permitir Sobreposição",
            "#B5EAD7",
            "#3A3D4D",
            "#3A3D4D"
        ).apply {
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

        val btnStart = createStyledButton(
            "2. Iniciar Tradutor Flutuante",
            "#8ECAE6",
            "#3A3D4D",
            "#3A3D4D"
        ).apply {
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "Primeiro libere a sobreposição (botão 1).", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val apiKey = apiKeyInput.text.toString().trim()
                if (apiKey.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Insira a chave da API.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                savePrefs(selectedLang, autoMode, apiKey)
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
            }
        }

        val btnStop = createStyledButton(
            "Parar Tradutor",
            "#E63946",
            "#FFFDF9",
            "#3A3D4D"
        ).apply {
            setOnClickListener {
                stopService(Intent(this@MainActivity, OverlayService::class.java))
                Toast.makeText(this@MainActivity, "Tradutor encerrado.", Toast.LENGTH_SHORT).show()
            }
        }

        val tipCard = TextView(this).apply {
            text = "Dica: toque normalmente para passar de página. Toque no mascote para traduzir/limpar e segure para fechar."
            textSize = 12f
            setTextColor(Color.parseColor("#3A3D4D"))
            background = roundedBg("#FFDAC1", 14, "#3A3D4D", 1)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        root.addView(avatarRing)
        root.addView(title)
        root.addView(subtitle)
        root.addView(configCard)
        root.addView(btnOverlay)
        root.addView(btnStart)
        root.addView(btnStop)
        root.addView(tipCard)

        scroll.addView(root)
        setContentView(scroll)
    }
}
