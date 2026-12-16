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
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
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

    private lateinit var recognizer: TextRecognizer
    private lateinit var translator: Translator
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var isTranslating = false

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
        val lang = intent?.getStringExtra("lang") ?: "ja"

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        setupMlKit(lang)
        setupScreenCapture(resultCode, data)
        setupOverlayViews()

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "manga_translator_channel"
        val channel = NotificationChannel(
            channelId,
            "Manga Scan Translator",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Manga Scan Translator ativo")
            .setContentText("Toque no botão flutuante para traduzir a tela.")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun setupMlKit(lang: String) {
        recognizer = when (lang) {
            "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            "en" -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            else -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        }

        val sourceLang = when (lang) {
            "ko" -> TranslateLanguage.KOREAN
            "en" -> TranslateLanguage.ENGLISH
            else -> TranslateLanguage.JAPANESE
        }

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceLang)
            .setTargetLanguage(TranslateLanguage.PORTUGUESE)
            .build()
        translator = Translation.getClient(options)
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

        floatingButton = TextView(this).apply {
            text = "Traduzir"
            setTextColor(Color.WHITE)
            textSize = 14f
            setBackgroundColor(Color.parseColor("#CC6200EE"))
            setPadding(28, 18, 28, 18)
        }

        buttonParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 300
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        floatingButton.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = buttonParams.x
                    initialY = buttonParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    buttonParams.x = initialX + (event.rawX - initialTouchX).toInt()
                    buttonParams.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(floatingButton, buttonParams)
                    true
                }
                MotionEvent.ACTION_UP -> {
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
                    true
                }
                else -> false
            }
        }

        windowManager.addView(floatingButton, buttonParams)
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
                    translator.downloadModelIfNeeded().await()
                    val visionText = recognizer.process(InputImage.fromBitmap(croppedBitmap, 0)).await()
                    croppedBitmap.recycle()

                    translationContainer.removeAllViews()
                    for (block in visionText.textBlocks) {
                        val box = block.boundingBox ?: continue
                        val originalText = block.text.replace("\n", " ").trim()
                        if (originalText.isEmpty()) continue

                        val translated = withContext(Dispatchers.IO) {
                            translator.translate(originalText).await()
                        }

                        val tv = TextView(this@OverlayService).apply {
                            text = translated
                            setTextColor(Color.BLACK)
                            setBackgroundColor(Color.parseColor("#F2FFFFFF"))
                            textSize = 12f
                            setPadding(6, 4, 6, 4)
                            gravity = Gravity.CENTER
                        }

                        val lp = FrameLayout.LayoutParams(
                            box.width().coerceAtLeast(120),
                            box.height().coerceAtLeast(60)
                        ).apply {
                            leftMargin = box.left
                            topMargin = box.top
                        }
                        translationContainer.addView(tv, lp)
                    }

                    if (translationContainer.childCount > 0) {
                        translationContainer.visibility = View.VISIBLE
                    } else {
                        Toast.makeText(this@OverlayService, "Nenhum texto encontrado.", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@OverlayService, "Erro: ${e.message}", Toast.LENGTH_SHORT).show()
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
        translator.close()
    }
}
