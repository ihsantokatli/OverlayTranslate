package com.ihsantokatli.overlaytranslate.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import android.app.Activity
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.util.Log
import android.view.Display
import android.view.Surface
import com.google.mlkit.nl.translate.TranslateLanguage
import com.ihsantokatli.overlaytranslate.ocr.OcrManager
import com.ihsantokatli.overlaytranslate.overlay.OverlayManager
import com.ihsantokatli.overlaytranslate.translation.TranslationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlin.math.abs
import android.os.Binder
import kotlinx.coroutines.flow.collect

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "screen_capture_channel"
        private const val NOTIFICATION_ID = 1001
        private const val FRAME_INTERVAL_MS = 500L
        private const val MAX_SHOWN_ENTRIES = 200

        private const val PREVIEW_WIDTH = 64
        private const val PREVIEW_HEIGHT = 36
        private const val CHANGE_THRESHOLD = 8.0f
        private const val HIDE_DELAY_MS = 120L
        private const val CAPTURE_TIMEOUT_MS = 1500L

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_PERMISSION_DATA = "permissionData"
        const val EXTRA_SOURCE_LANGUAGE = "sourceLanguage"
        const val EXTRA_TARGET_LANGUAGE = "targetLanguage"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning

        private val _statusMessage = MutableStateFlow<String?>(null)
        val statusMessage: StateFlow<String?> = _statusMessage

        private const val RATE_LIMIT_MS = 5000L
        private var lastErrorShownAt = 0L

        private fun setStatus(message: String?, isError: Boolean = false) {
            if (!isError) {
                _statusMessage.value = message
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastErrorShownAt >= RATE_LIMIT_MS) {
                lastErrorShownAt = now
                _statusMessage.value = message
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val frameChannel = Channel<Bitmap>(
        capacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { bitmap -> bitmap.recycle() }
    )

    val frames: Flow<Bitmap> = frameChannel.receiveAsFlow()

    private lateinit var ocrManager: OcrManager

    private lateinit var translationManager: TranslationManager

    private lateinit var overlayManager: OverlayManager

    @Volatile
    private var isProcessing = false

    private enum class CaptureState { IDLE, HIDING, CAPTURING, PROCESSING }

    private data class CaptureSize(
        val width: Int,
        val height: Int,
        val densityDpi: Int,
        val rotation: Int
    )

    @Volatile
    private var captureState = CaptureState.IDLE

    private var lastPreview: ByteArray? = null

    private var overlayRects: List<Rect> = emptyList()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val finishHiding = Runnable {
        if (captureState == CaptureState.HIDING) {
            captureState = CaptureState.CAPTURING
            Log.d(TAG, "Gizleme bitti; temiz kare bekleniyor")
            mainHandler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        }
    }

    private val captureTimeout = Runnable {
        if (captureState == CaptureState.CAPTURING) {
            Log.d(TAG, "Temiz kare gelmedi (statik ekran); IDLE'e dönülüyor")
            overlayManager.setVisible(true)
            captureState = CaptureState.IDLE
        }
    }

    private var lastRun = 0L
    private var lastFlowFrameAt = 0L

    private var lastFrameEnd = 0L

    private val shownTranslations = mutableSetOf<String>()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0
    private var captureDensityDpi = 0
    private var captureRotation = -1
    private var pendingCaptureSize: CaptureSize? = null

    private var captureGeneration = 0L

    private val displayManager: DisplayManager by lazy {
        getSystemService(DisplayManager::class.java)
    }

    private var displayListenerRegistered = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val newSize = getCurrentDisplaySize() ?: return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                if (newSize.rotation != captureRotation) {
                    captureRotation = newSize.rotation
                    resetFrameStateForResize()
                    Log.i(TAG, "Ekran yönü değişti: rotation=${newSize.rotation}")
                }
            } else {
                resizeScreenCapture(newSize)
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onCapturedContentResize(width: Int, height: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            if (width <= 0 || height <= 0) return

            val rotation = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                ?: captureRotation
            resizeScreenCapture(
                CaptureSize(width, height, resources.displayMetrics.densityDpi, rotation)
            )
        }

        override fun onStop() {
            releaseCaptureResources()
            mediaProjection = null
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        scope.launch {
            frames.collect { bitmap ->
                if (captureState == CaptureState.PROCESSING) {
                    processFrame(bitmap, buildPreview(bitmap), captureGeneration)
                } else {
                    bitmap.recycle()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(
            EXTRA_RESULT_CODE,
            Activity.RESULT_CANCELED
        ) ?: Activity.RESULT_CANCELED

        val permissionData = getProjectionPermissionData(intent)

        if (resultCode != Activity.RESULT_OK || permissionData == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                createNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification())
        }

        val manager = getSystemService(MediaProjectionManager::class.java)
        mediaProjection = manager.getMediaProjection(resultCode, permissionData)
        mediaProjection?.registerCallback(
            projectionCallback,
            Handler(Looper.getMainLooper())
        )

        if (!displayListenerRegistered) {
            displayManager.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true
        }

        val sourceLang = intent?.getStringExtra(EXTRA_SOURCE_LANGUAGE)
            ?: TranslateLanguage.ENGLISH
        val targetLang = intent?.getStringExtra(EXTRA_TARGET_LANGUAGE)
            ?: TranslateLanguage.TURKISH

        ocrManager = OcrManager()
        ocrManager.setLanguage(sourceLang)

        overlayManager = OverlayManager(applicationContext)

        translationManager = TranslationManager(sourceLang, targetLang)

        setStatus("Çeviri modeli indiriliyor...")
        scope.launch {
            runCatching { translationManager.downloadModelIfNeeded() }
                .onSuccess { setStatus("Hazır") }
                .onFailure { e ->
                    Log.e(TAG, "Çeviri modeli indirilemedi", e)
                    setStatus("Model indirilemedi", isError = true)
                }
        }

        _isRunning.value = true

        startScreenCapture()

        return START_NOT_STICKY
    }

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): ScreenCaptureService = this@ScreenCaptureService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        releaseCaptureResources()
        mediaProjection?.let { projection ->
            projection.unregisterCallback(projectionCallback)
            projection.stop()
        }
        mediaProjection = null

        frameChannel.close()
        frameChannel.tryReceive().getOrNull()?.recycle()
        scope.cancel()
        mainHandler.removeCallbacks(finishHiding)
        mainHandler.removeCallbacks(captureTimeout)
        captureState = CaptureState.IDLE
        if (::ocrManager.isInitialized) {
            ocrManager.close()
        }
        if (::translationManager.isInitialized) {
            translationManager.close()
        }
        if (::overlayManager.isInitialized) {
            overlayManager.hideOverlay()
        }
        if (displayListenerRegistered) {
            displayManager.unregisterDisplayListener(displayListener)
            displayListenerRegistered = false
        }

        _isRunning.value = false

        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun getProjectionPermissionData(serviceIntent: Intent?): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            serviceIntent?.getParcelableExtra(
                EXTRA_PERMISSION_DATA,
                Intent::class.java
            )
        } else {
            serviceIntent?.getParcelableExtra(EXTRA_PERMISSION_DATA)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ekran çevirisi",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ekran çevirisi çalışırken gösterilir"
            }

            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Ekran çevirisi etkin")
            .setContentText("Ekrandaki metinler çevriliyor")
            .setOngoing(true)
            .build()
    }

    private fun startScreenCapture() {
        val projection = mediaProjection ?: return
        val size = pendingCaptureSize ?: getCurrentDisplaySize() ?: run {
            Log.e(TAG, "Ekran ölçüsü alınamadı; yakalama başlatılamıyor")
            stopSelf()
            return
        }
        pendingCaptureSize = null

        val reader = createImageReader(size.width, size.height)
        imageReader = reader
        captureWidth = size.width
        captureHeight = size.height
        captureDensityDpi = size.densityDpi
        captureRotation = size.rotation
        virtualDisplay = projection.createVirtualDisplay(
            "OverlayTranslateScreenCapture",
            size.width,
            size.height,
            size.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            Handler(Looper.getMainLooper())
        )

        if (virtualDisplay == null) {
            reader.setOnImageAvailableListener(null, null)
            reader.close()
            imageReader = null
            captureWidth = 0
            captureHeight = 0
            captureDensityDpi = 0
            Log.e(TAG, "VirtualDisplay oluşturulamadı")
            stopSelf()
        }
    }

    private fun createImageReader(width: Int, height: Int): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader -> onImageAvailable(reader) }, mainHandler)
        }

    private fun publishFrame(bitmap: Bitmap): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFlowFrameAt < FRAME_INTERVAL_MS) return false

        val frameCopy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return false
        val result = frameChannel.trySend(frameCopy)

        if (result.isSuccess) {
            lastFlowFrameAt = now
            return true
        }

        frameCopy.recycle()
        return false
    }

    @Suppress("DEPRECATION")
    private fun getCurrentDisplaySize(): CaptureSize? {
        val metrics = resources.displayMetrics
        val point = Point()
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            display.getRealSize(point)
        }

        val width = point.x.takeIf { it > 0 } ?: metrics.widthPixels
        val height = point.y.takeIf { it > 0 } ?: metrics.heightPixels
        if (width <= 0 || height <= 0 || metrics.densityDpi <= 0) return null
        return CaptureSize(
            width = width,
            height = height,
            densityDpi = metrics.densityDpi,
            rotation = display?.rotation ?: Surface.ROTATION_0
        )
    }

    private fun resizeScreenCapture(newSize: CaptureSize) {
        val width = newSize.width
        val height = newSize.height
        val densityDpi = newSize.densityDpi
        if (width <= 0 || height <= 0 || densityDpi <= 0) return

        val display = virtualDisplay
        val oldReader = imageReader
        if (display == null || oldReader == null) {
            pendingCaptureSize = newSize
            return
        }
        val dimensionsChanged = width != captureWidth || height != captureHeight ||
            densityDpi != captureDensityDpi
        val rotationChanged = newSize.rotation != captureRotation
        if (!dimensionsChanged && !rotationChanged) {
            return
        }

        if (!dimensionsChanged) {
            captureRotation = newSize.rotation
            resetFrameStateForResize()
            Log.i(TAG, "Ekran yönü değişti: rotation=${newSize.rotation}")
            return
        }

        val replacementReader = try {
            createImageReader(width, height)
        } catch (exception: Exception) {
            Log.e(TAG, "Yeni ekran ölçüleri için ImageReader oluşturulamadı", exception)
            return
        }

        try {
            display.resize(width, height, densityDpi)
            display.setSurface(replacementReader.surface)
        } catch (exception: Exception) {
            replacementReader.setOnImageAvailableListener(null, null)
            replacementReader.close()
            val rollbackFailure = runCatching {
                display.resize(captureWidth, captureHeight, captureDensityDpi)
                display.setSurface(oldReader.surface)
            }.exceptionOrNull()
            if (rollbackFailure != null) {
                exception.addSuppressed(rollbackFailure)
            }
            Log.e(TAG, "Ekran yakalama yeniden boyutlandırılamadı", exception)
            return
        }

        imageReader = replacementReader
        captureWidth = width
        captureHeight = height
        captureDensityDpi = densityDpi
        captureRotation = newSize.rotation
        resetFrameStateForResize()

        oldReader.setOnImageAvailableListener(null, null)
        oldReader.close()
        Log.i(TAG, "Ekran yakalama yeni boyuta geçirildi: ${width}x${height}")
    }

    private fun resetFrameStateForResize() {
        captureGeneration++
        mainHandler.removeCallbacks(finishHiding)
        mainHandler.removeCallbacks(captureTimeout)
        captureState = CaptureState.IDLE
        isProcessing = false
        lastPreview = null
        overlayRects = emptyList()
        shownTranslations.clear()
        lastRun = 0L
        lastFrameEnd = 0L
        if (::overlayManager.isInitialized && overlayManager.isOverlayShowing()) {
            overlayManager.showTranslations(emptyList())
            overlayManager.setVisible(true)
        }
    }

    private fun onImageAvailable(reader: ImageReader) {
        if (reader !== imageReader) return
        val image = try {
            reader.acquireLatestImage()
        } catch (exception: IllegalStateException) {
            Log.w(TAG, "Eski ImageReader karesi yok sayıldı", exception)
            null
        } ?: return

        when (captureState) {
            CaptureState.HIDING, CaptureState.PROCESSING -> {
                image.close()
                return
            }
            CaptureState.CAPTURING -> {
                mainHandler.removeCallbacks(captureTimeout)
                captureState = CaptureState.PROCESSING
                isProcessing = true
                lastRun = SystemClock.elapsedRealtime()

                val bitmap = image.toBitmapOrNull() ?: run {
                    captureState = CaptureState.IDLE
                    isProcessing = false
                    return
                }
                if (!publishFrame(bitmap)) {
                    bitmap.recycle()
                    captureState = CaptureState.IDLE
                    isProcessing = false
                    overlayManager.setVisible(true)
                    return
                }

                bitmap.recycle()
            }
            CaptureState.IDLE -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastRun < FRAME_INTERVAL_MS) {
                    image.close()
                    return
                }

                val bitmap = image.toBitmapOrNull() ?: return

                val preview = buildPreview(bitmap)
                val changed = hasChanged(preview)

                if (!changed) {
                    bitmap.recycle()
                    return
                }

                bitmap.recycle()
                lastRun = now
                overlayRects = emptyList()
                overlayManager.setVisible(false)
                captureState = CaptureState.HIDING
                mainHandler.postDelayed(finishHiding, HIDE_DELAY_MS)
            }
        }
    }

    private fun processFrame(bitmap: Bitmap, preview: ByteArray, generation: Long) {
        val frameStart = SystemClock.elapsedRealtime()
        val convertMs = frameStart - lastFrameEnd
        Log.d(
            "PERF",
            "Kare: ${bitmap.width}x${bitmap.height}, " +
                "kareler arası bekleme=${convertMs}ms"
        )

        fun finishFrame(redraw: List<com.ihsantokatli.overlaytranslate.model.TextEntity>?) {
            if (generation != captureGeneration) return
            if (redraw != null) {
                overlayManager.showTranslations(redraw)
                overlayRects = redraw.mapNotNull { it.boundingBox }
            }
            overlayManager.setVisible(true)
            lastPreview = preview
            captureState = CaptureState.IDLE
            isProcessing = false
            lastFrameEnd = SystemClock.elapsedRealtime()
        }

        ocrManager.recognize(
            bitmap,
            rotation = 0,
            onSuccess = { entities ->
                if (generation != captureGeneration) {
                    bitmap.recycle()
                    return@recognize
                }
                val ocrMs = SystemClock.elapsedRealtime() - frameStart
                Log.d("PERF", "OCR süresi=${ocrMs}ms, blok sayısı=${entities.size}")
                entities.forEach { entity ->
                    Log.d("OCR", "${entity.originalText} -> ${entity.boundingBox}")
                }

                val fresh = entities.filter {
                    it.originalText.trim() !in shownTranslations
                }

                if (fresh.isEmpty()) {
                    bitmap.recycle()
                    finishFrame(null)
                    return@recognize
                }

                val translateStart = SystemClock.elapsedRealtime()
                scope.launch {
                    val translated = fresh.map { e ->
                        val t = runCatching {
                            translationManager.translate(e.originalText)
                        }.onFailure { ex ->
                            Log.e(TAG, "Çeviri hatası", ex)
                            setStatus("Çeviri hatası", isError = true)
                        }.getOrNull()
                        val updated = e.copy(translatedText = t)
                        Log.d("TR", "${updated.originalText} -> ${updated.translatedText}")
                        updated
                    }

                    val translateMs = SystemClock.elapsedRealtime() - translateStart
                    val totalMs = SystemClock.elapsedRealtime() - frameStart
                    Log.d(
                        "PERF",
                        "Çeviri süresi=${translateMs}ms, " +
                            "toplam kare süresi=${totalMs}ms"
                    )

                    translated.forEach { e ->
                        e.translatedText?.trim()?.let { shownTranslations.add(it) }
                    }
                    if (shownTranslations.size > MAX_SHOWN_ENTRIES) {
                        shownTranslations.clear()
                    }

                    bitmap.recycle()
                    if (generation != captureGeneration) return@launch
                    finishFrame(translated)
                }
            },
            onFailure = { exception ->
                Log.e("OCR", "OCR hatası", exception)
                bitmap.recycle()
                finishFrame(null)
            }
        )
    }

    private fun Image.toBitmapOrNull(): Bitmap? {
        val convertStart = SystemClock.elapsedRealtime()
        return try {
            toBitmap()
        } catch (e: Exception) {
            Log.e(TAG, "Kare Bitmap'e çevrilemedi", e)
            null
        } finally {
            close()
            Log.d(
                "PERF",
                "Image->Bitmap dönüşüm süresi=${SystemClock.elapsedRealtime() - convertStart}ms"
            )
        }
    }

    private fun buildPreview(bitmap: Bitmap): ByteArray {
        val scaled = Bitmap.createScaledBitmap(
            bitmap, PREVIEW_WIDTH, PREVIEW_HEIGHT, true
        )
        val pixels = IntArray(PREVIEW_WIDTH * PREVIEW_HEIGHT)
        scaled.getPixels(pixels, 0, PREVIEW_WIDTH, 0, 0, PREVIEW_WIDTH, PREVIEW_HEIGHT)
        if (scaled !== bitmap) scaled.recycle()

        val gray = ByteArray(PREVIEW_WIDTH * PREVIEW_HEIGHT)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            gray[i] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
        }
        return gray
    }

    private fun hasChanged(preview: ByteArray): Boolean {
        val previous = lastPreview ?: return true

        val scaleX = PREVIEW_WIDTH.toFloat() / (imageReader?.width ?: 1)
        val scaleY = PREVIEW_HEIGHT.toFloat() / (imageReader?.height ?: 1)
        val excluded = BooleanArray(PREVIEW_WIDTH * PREVIEW_HEIGHT)
        overlayRects.forEach { rect ->
            val left = (rect.left * scaleX).toInt().coerceIn(0, PREVIEW_WIDTH - 1)
            val top = (rect.top * scaleY).toInt().coerceIn(0, PREVIEW_HEIGHT - 1)
            val right = (rect.right * scaleX).toInt().coerceIn(0, PREVIEW_WIDTH - 1)
            val bottom = (rect.bottom * scaleY).toInt().coerceIn(0, PREVIEW_HEIGHT - 1)
            for (y in top..bottom) {
                for (x in left..right) {
                    excluded[y * PREVIEW_WIDTH + x] = true
                }
            }
        }

        var totalDiff = 0L
        var compared = 0
        for (i in preview.indices) {
            if (excluded[i]) continue
            val a = preview[i].toInt() and 0xFF
            val b = previous[i].toInt() and 0xFF
            totalDiff += abs(a - b)
            compared++
        }
        if (compared == 0) return false

        val avgDiff = totalDiff.toFloat() / compared
        Log.d(TAG, "Değişim ortalaması=$avgDiff (eşik=$CHANGE_THRESHOLD)")
        return avgDiff >= CHANGE_THRESHOLD
    }

    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width

        val padded = Bitmap.createBitmap(
            width + rowPadding / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        padded.copyPixelsFromBuffer(buffer)

        return Bitmap.createBitmap(padded, 0, 0, width, height).also {
            if (it !== padded) padded.recycle()
        }
    }

    private fun releaseCaptureResources() {
        captureGeneration++
        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
        captureWidth = 0
        captureHeight = 0
        captureDensityDpi = 0
        captureRotation = -1
        pendingCaptureSize = null
    }
}
