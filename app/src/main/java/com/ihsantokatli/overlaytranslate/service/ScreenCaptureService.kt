package com.ihsantokatli.overlaytranslate.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import android.app.Activity
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.Color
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
import com.ihsantokatli.overlaytranslate.MainActivity
import com.ihsantokatli.overlaytranslate.model.TextEntity
import com.ihsantokatli.overlaytranslate.model.TranslationHistoryItem
import com.ihsantokatli.overlaytranslate.ocr.OcrManager
import com.ihsantokatli.overlaytranslate.overlay.OverlayManager
import com.ihsantokatli.overlaytranslate.overlay.OverlayStyle
import com.ihsantokatli.overlaytranslate.translation.TranslationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import android.os.Binder
import kotlinx.coroutines.flow.collect

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "screen_capture_channel"
        private const val NOTIFICATION_ID = 1001
        private const val STOPPED_CHANNEL_ID = "screen_capture_alerts"
        private const val STOPPED_NOTIFICATION_ID = 1002
        private const val PROJECTION_STOPPED_MESSAGE =
            "Ekran paylaşımı sistem tarafından sonlandırıldı. Devam etmek için uygulamadan yeniden izin verin."
        private const val FRAME_INTERVAL_MS = 500L
        private const val MAX_SHOWN_ENTRIES = 200
        private const val MAX_TRANSLATION_CACHE = 500

        private const val PREVIEW_WIDTH = 64
        private const val PREVIEW_HEIGHT = 36
        private const val CHANGE_THRESHOLD = 8.0f
        private const val HIDE_DELAY_MS = 120L
        private const val CAPTURE_TIMEOUT_MS = 600L

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_PERMISSION_DATA = "permissionData"
        const val EXTRA_SOURCE_LANGUAGE = "sourceLanguage"
        const val EXTRA_TARGET_LANGUAGE = "targetLanguage"

        // Overlay görünüm ayarları (durdur/başlat ile uygulanır)
        const val EXTRA_FONT_SCALE = "fontScale"
        const val EXTRA_OPACITY = "opacity"
        const val EXTRA_BG_COLOR = "bgColor"

        // Geçmiş kayıtları: sınırlı sayıda, SharedPreferences'ta JSON olarak
        private const val MAX_HISTORY_ENTRIES = 100
        const val PREFS_NAME = "translator_prefs"
        private const val KEY_HISTORY = "translationHistory"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning

        private val _statusMessage = MutableStateFlow<String?>(null)
        val statusMessage: StateFlow<String?> = _statusMessage

        // En yeni kayıt başta olacak şekilde tutulur; UI doğrudan dinler.
        private val _history = MutableStateFlow<List<TranslationHistoryItem>>(emptyList())
        val history: StateFlow<List<TranslationHistoryItem>> = _history

        @Volatile
        private var historyLoaded = false

        /**
         * Kayıtlı geçmişi bir kez diskten okur. Servis başlatıldığında ve
         * Geçmiş ekranı açıldığında çağrılabilir; ikinci çağrı hiçbir şey yapmaz.
         * Okuma başarısız olursa boş listeyle devam edilir.
         */
        fun loadHistoryIfNeeded(context: Context) {
            if (historyLoaded) return
            historyLoaded = true

            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_HISTORY, null) ?: return

            runCatching {
                val array = JSONArray(raw)
                val list = ArrayList<TranslationHistoryItem>(array.length())
                for (i in 0 until array.length()) {
                    val item = array.getJSONObject(i)
                    list.add(
                        TranslationHistoryItem(
                            sourceText = item.getString("sourceText"),
                            translatedText = item.getString("translatedText"),
                            date = item.getString("date")
                        )
                    )
                }
                _history.value = list
            }.onFailure { Log.w(TAG, "Geçmiş okunamadı", it) }
        }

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

    private data class CapturedFrame(val bitmap: Bitmap, val generation: Long)

    private val frameChannel = Channel<CapturedFrame>(
        capacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { frame -> frame.bitmap.recycle() }
    )

    val frames: Flow<Bitmap> = frameChannel.receiveAsFlow().mapNotNull { frame ->
        // Kanal alıcısına teslim edilmiş ama henüz işlenmemiş eski kareleri de ele.
        if (isCurrentFrame(frame.generation)) {
            frame.bitmap
        } else {
            frame.bitmap.recycle()
            null
        }
    }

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
        if (!isShuttingDown && !isCapturePaused && captureState == CaptureState.HIDING) {
            captureState = CaptureState.CAPTURING
            Log.d(TAG, "Gizleme bitti; temiz kare bekleniyor")
            mainHandler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        }
    }

    private val captureTimeout = Runnable {
        if (!isShuttingDown && !isCapturePaused && captureState == CaptureState.CAPTURING) {
            Log.d(TAG, "Temiz kare gelmedi (statik ekran); IDLE'e dönülüyor")
            overlayManager.setVisible(true)
            captureState = CaptureState.IDLE
        }
    }

    private var lastRun = 0L
    private var lastFlowFrameAt = 0L

    private var lastFrameEnd = 0L

    // Kaynak metin -> çeviri. Ekrandaki tüm bloklar her karede çizildiği için
    // aynı metin tekrar çevrilmez; çeviri buradan anında gelir.
    private val translationCache = LinkedHashMap<String, String>()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 0
    private var captureHeight = 0
    private var captureDensityDpi = 0
    private var captureRotation = -1
    private var pendingCaptureSize: CaptureSize? = null

    private var captureGeneration = 0L
    private var isCapturePaused = false
    private var isShuttingDown = false
    private var translationJob: Job? = null
    private var modelStatus = "Çeviri modeli indiriliyor..."

    private val powerManager: PowerManager by lazy {
        getSystemService(PowerManager::class.java)
    }

    private var powerReceiverRegistered = false
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> updateCapturePowerState(isInteractive = false)
                Intent.ACTION_SCREEN_ON -> updateCapturePowerState(isInteractive = true)
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> updateCapturePowerState()
            }
        }
    }

    private val displayManager: DisplayManager by lazy {
        getSystemService(DisplayManager::class.java)
    }

    private var displayListenerRegistered = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (isShuttingDown) return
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
            if (isShuttingDown) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            if (width <= 0 || height <= 0) return

            val rotation = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                ?: captureRotation
            resizeScreenCapture(
                CaptureSize(width, height, resources.displayMetrics.densityDpi, rotation)
            )
        }

        override fun onStop() {
            stopCaptureService(PROJECTION_STOPPED_MESSAGE, projectionAlreadyStopped = true)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        scope.launch {
            frames.collect { bitmap ->
                if (!isShuttingDown && !isCapturePaused && captureState == CaptureState.PROCESSING) {
                    processFrame(bitmap, buildPreview(bitmap), captureGeneration)
                } else {
                    bitmap.recycle()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Aynı izin verisi ikinci kez kullanılamaz; çalışan oturumu yeniden kurma.
        if (isShuttingDown) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (mediaProjection != null) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(
            EXTRA_RESULT_CODE,
            Activity.RESULT_CANCELED
        ) ?: Activity.RESULT_CANCELED

        val permissionData = getProjectionPermissionData(intent)

        if (resultCode != Activity.RESULT_OK || permissionData == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        try {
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
            mediaProjection = checkNotNull(manager.getMediaProjection(resultCode, permissionData))
            mediaProjection?.registerCallback(projectionCallback, mainHandler)

            loadHistoryIfNeeded(this)
            displayManager.registerDisplayListener(displayListener, mainHandler)
            displayListenerRegistered = true

            val sourceLang = intent?.getStringExtra(EXTRA_SOURCE_LANGUAGE)
                ?: TranslateLanguage.ENGLISH
            val targetLang = intent?.getStringExtra(EXTRA_TARGET_LANGUAGE)
                ?: TranslateLanguage.TURKISH

            ocrManager = OcrManager()
            ocrManager.setLanguage(sourceLang)
            overlayManager = OverlayManager(applicationContext, buildOverlayStyle(intent))
            translationManager = TranslationManager(sourceLang, targetLang)

            registerPowerReceiver()
            // Yayınlar sticky değildir; servis tasarruf modunda/ekran kapalıyken de başlayabilir.
            updateCapturePowerState()
            if (isShuttingDown) return START_NOT_STICKY
            startScreenCapture()
            _isRunning.value = true
            getSystemService(NotificationManager::class.java).cancel(STOPPED_NOTIFICATION_ID)

            scope.launch {
                try {
                    translationManager.downloadModelIfNeeded()
                    modelStatus = "Hazır"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    Log.e(TAG, "Çeviri modeli indirilemedi", exception)
                    modelStatus = "Model indirilemedi"
                }
                if (!isShuttingDown && !isCapturePaused) setStatus(modelStatus)
            }
        } catch (exception: Exception) {
            Log.e(TAG, "Ekran yakalama başlatılamadı", exception)
            stopCaptureService("Ekran yakalama başlatılamadı. Uygulamadan yeniden izin verin.")
        }

        return START_NOT_STICKY
    }

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        fun getService(): ScreenCaptureService = this@ScreenCaptureService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        if (!isShuttingDown) setStatus(null)
        cleanUpSession()
        super.onDestroy()
    }

    private fun registerPowerReceiver() {
        if (powerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(powerReceiver, filter)
        }
        powerReceiverRegistered = true
    }

    private fun updateCapturePowerState(isInteractive: Boolean = powerManager.isInteractive) {
        if (isShuttingDown) return
        val powerSave = powerManager.isPowerSaveMode
        val shouldPause = !isInteractive || powerSave
        try {
            if (shouldPause != isCapturePaused) {
                isCapturePaused = shouldPause
                invalidatePendingFrames()
                if (shouldPause) {
                    imageReader?.setOnImageAvailableListener(null, null)
                    // Oturumu/display'i koru: Android 14+ aynı token ile ikinci display'e izin vermez.
                    virtualDisplay?.setSurface(null)
                    imageReader?.acquireLatestImage()?.close()
                    overlayManager.setVisible(false)
                    Log.i(TAG, "Ekran yakalama duraklatıldı")
                } else {
                    val size = pendingCaptureSize ?: if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        getCurrentDisplaySize()
                    } else null
                    pendingCaptureSize = null
                    if (size != null) resizeScreenCapture(size)
                    if (isShuttingDown) return
                    imageReader?.let { reader ->
                        reader.acquireLatestImage()?.close()
                        reader.setOnImageAvailableListener({ onImageAvailable(it) }, mainHandler)
                        virtualDisplay?.setSurface(reader.surface)
                    }
                    if (overlayManager.isOverlayShowing()) {
                        overlayManager.showTranslations(emptyList())
                    }
                    overlayManager.setVisible(true)
                    Log.i(TAG, "Ekran yakalama devam ediyor")
                }
            }
            val message = when {
                !isInteractive -> "Ekran kapalı; çeviri duraklatıldı"
                powerSave -> "Pil tasarrufu açık; çeviri duraklatıldı"
                else -> modelStatus
            }
            setStatus(message)
            getSystemService(NotificationManager::class.java).notify(
                NOTIFICATION_ID,
                createNotification(if (shouldPause) message else "Ekrandaki metinler çevriliyor")
            )
        } catch (exception: Exception) {
            Log.e(TAG, "Yakalama duraklatma/devam işlemi başarısız", exception)
            stopCaptureService("Ekran yakalamaya devam edilemedi. Uygulamadan yeniden izin verin.")
        }
    }

    private fun stopCaptureService(message: String, projectionAlreadyStopped: Boolean = false) {
        if (isShuttingDown) return
        setStatus(message)
        cleanUpSession(projectionAlreadyStopped)
        releaseSafely("Sonlanma bildirimi") { showStoppedNotification(message) }
        stopSelf()
    }

    /** onStop ve onDestroy yarışsa da her kaynak yalnızca bir kez kapatılır. */
    private fun cleanUpSession(projectionAlreadyStopped: Boolean = false) {
        if (isShuttingDown) return
        isShuttingDown = true
        _isRunning.value = false
        invalidatePendingFrames()
        scope.cancel()
        frameChannel.cancel()

        if (powerReceiverRegistered) {
            powerReceiverRegistered = false
            releaseSafely("Güç alıcısı") { unregisterReceiver(powerReceiver) }
        }
        if (displayListenerRegistered) {
            displayListenerRegistered = false
            releaseSafely("Ekran dinleyicisi") { displayManager.unregisterDisplayListener(displayListener) }
        }
        val projection = mediaProjection
        mediaProjection = null
        if (projection != null) {
            releaseSafely("Projection callback") { projection.unregisterCallback(projectionCallback) }
        }
        releaseCaptureResources()
        if (projection != null && !projectionAlreadyStopped) {
            releaseSafely("MediaProjection") { projection.stop() }
        }
        if (::ocrManager.isInitialized) releaseSafely("OCR") { ocrManager.close() }
        if (::translationManager.isInitialized) releaseSafely("Çeviri") { translationManager.close() }
        if (::overlayManager.isInitialized) releaseSafely("Overlay") { overlayManager.hideOverlay() }
        translationCache.clear()
        releaseSafely("Ön plan bildirimi") { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private inline fun releaseSafely(resource: String, release: () -> Unit) {
        try {
            release()
        } catch (exception: Exception) {
            Log.w(TAG, "$resource temizlenemedi", exception)
        }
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
            manager.createNotificationChannel(
                NotificationChannel(
                    STOPPED_CHANNEL_ID,
                    "Ekran paylaşımı uyarıları",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "Ekran paylaşımı beklenmedik şekilde sonlandığında gösterilir" }
            )
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun createNotification(message: String = "Ekrandaki metinler çevriliyor"): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(if (isCapturePaused) "Ekran çevirisi duraklatıldı" else "Ekran çevirisi etkin")
            .setContentText(message)
            .setContentIntent(openAppIntent())
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun showStoppedNotification(message: String) {
        val manager = getSystemService(NotificationManager::class.java)
        // Bildirim izni reddedilmişse uygulamadaki statusMessage uyarısı korunur.
        if (!manager.areNotificationsEnabled()) return
        val notification = NotificationCompat.Builder(this, STOPPED_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Ekran çevirisi durduruldu")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()
        manager.notify(STOPPED_NOTIFICATION_ID, notification)
    }

    private fun startScreenCapture() {
        val projection = checkNotNull(mediaProjection)
        val size = checkNotNull(pendingCaptureSize ?: getCurrentDisplaySize()) {
            "Ekran ölçüsü alınamadı"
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
            if (isCapturePaused) null else reader.surface,
            null,
            Handler(Looper.getMainLooper())
        )

        checkNotNull(virtualDisplay) { "VirtualDisplay oluşturulamadı" }
    }

    private fun createImageReader(width: Int, height: Int): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            if (!isCapturePaused) {
                setOnImageAvailableListener({ reader -> onImageAvailable(reader) }, mainHandler)
            }
        }

    private fun publishFrame(bitmap: Bitmap): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastFlowFrameAt < FRAME_INTERVAL_MS) return false

        val frameCopy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return false
        val result = frameChannel.trySend(CapturedFrame(frameCopy, captureGeneration))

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
        if (isShuttingDown) return
        val width = newSize.width
        val height = newSize.height
        val densityDpi = newSize.densityDpi
        if (width <= 0 || height <= 0 || densityDpi <= 0) return

        val display = virtualDisplay
        val oldReader = imageReader
        if (isCapturePaused || display == null || oldReader == null) {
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
            closeImageReader(replacementReader)
            val rollbackFailure = runCatching {
                display.resize(captureWidth, captureHeight, captureDensityDpi)
                display.setSurface(oldReader.surface)
            }.exceptionOrNull()
            if (rollbackFailure != null) {
                exception.addSuppressed(rollbackFailure)
                stopCaptureService("Ekran yakalama yeniden boyutlandırılamadı. Uygulamadan yeniden izin verin.")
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

        closeImageReader(oldReader)
        Log.i(TAG, "Ekran yakalama yeni boyuta geçirildi: ${width}x${height}")
    }

    private fun resetFrameStateForResize() {
        invalidatePendingFrames()
        translationCache.clear()
        if (::overlayManager.isInitialized && overlayManager.isOverlayShowing()) {
            overlayManager.showTranslations(emptyList())
            overlayManager.setVisible(!isCapturePaused && !isShuttingDown)
        }
    }

    private fun invalidatePendingFrames() {
        captureGeneration++
        mainHandler.removeCallbacks(finishHiding)
        mainHandler.removeCallbacks(captureTimeout)
        translationJob?.cancel()
        translationJob = null
        while (true) {
            val frame = frameChannel.tryReceive().getOrNull() ?: break
            frame.bitmap.recycle()
        }
        captureState = CaptureState.IDLE
        isProcessing = false
        lastPreview = null
        overlayRects = emptyList()
        lastRun = 0L
        lastFlowFrameAt = 0L
        lastFrameEnd = 0L
    }

    private fun onImageAvailable(reader: ImageReader) {
        if (isShuttingDown || isCapturePaused || reader !== imageReader) return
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
                    // Kare alınamadı; overlay gizli kalmasın.
                    overlayManager.setVisible(true)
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
                
                overlayManager.setVisible(true)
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

        fun finishFrame(redraw: List<TextEntity>?) {
            if (!isCurrentFrame(generation)) return
            if (redraw != null) {
                overlayManager.showTranslations(redraw)
                overlayRects = redraw.mapNotNull { it.boundingBox }
                appendHistory(redraw)
            }
            overlayManager.setVisible(true)
            lastPreview = preview
            captureState = CaptureState.IDLE
            isProcessing = false
            lastFrameEnd = SystemClock.elapsedRealtime()
        }

        try {
            ocrManager.recognize(
                bitmap,
                rotation = 0,
                onSuccess = { entities ->
                    // OCR tamamlandı; çeviri artık bitmap'e ihtiyaç duymaz. İptalde de sızıntı olmaz.
                    bitmap.recycle()
                    if (!isCurrentFrame(generation)) return@recognize
                    val ocrMs = SystemClock.elapsedRealtime() - frameStart
                    Log.d("PERF", "OCR süresi=${ocrMs}ms, blok sayısı=${entities.size}")
                    entities.forEach { entity ->
                        Log.d("OCR", "${entity.originalText} -> ${entity.boundingBox}")
                    }

                    val translateStart = SystemClock.elapsedRealtime()
                    translationJob = scope.launch {
                        // Ekrandaki tüm bloklar çevrilip çizilir; önbellekte olanlar
                        // tekrar çevrilmez. Önceki sürümde yalnızca "yeni" bloklar
                        // çizildiği için her karede eski çeviriler kayboluyor,
                        // metinler sabit durmuyordu.
                        val translated = entities.map { entity ->
                            ensureActive()
                            if (!isCurrentFrame(generation)) return@launch
                            val key = entity.originalText.trim()
                            val cached = translationCache[key]
                            val t = cached ?: try {
                                translationManager.translate(entity.originalText)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (ex: Exception) {
                                Log.e(TAG, "Çeviri hatası", ex)
                                if (isCurrentFrame(generation)) setStatus("Çeviri hatası", isError = true)
                                null
                            }
                            ensureActive()
                            if (!isCurrentFrame(generation)) return@launch
                            if (cached == null && t != null && key.isNotEmpty()) {
                                if (translationCache.size >= MAX_TRANSLATION_CACHE) {
                                    translationCache.clear()
                                }
                                translationCache[key] = t
                            }
                            val updated = entity.copy(translatedText = t)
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

                        finishFrame(translated)
                    }
                },
                onFailure = { exception ->
                    bitmap.recycle()
                    if (!isCurrentFrame(generation)) return@recognize
                    Log.e("OCR", "OCR hatası", exception)
                    finishFrame(null)
                }
            )
        } catch (exception: Exception) {
            bitmap.recycle()
            Log.e(TAG, "OCR başlatılamadı", exception)
            finishFrame(null)
        }
    }

    private fun isCurrentFrame(generation: Long): Boolean =
        !isShuttingDown && !isCapturePaused && generation == captureGeneration

    /**
     * Intent ile gelen ayarlardan overlay stilini üretir.
     * "Koyu"/"Mavi"/"Açık" seçenekleri arka plan ve yazı rengini birlikte belirler.
     */
    private fun buildOverlayStyle(intent: Intent?): OverlayStyle {
        val fontScale = intent?.getFloatExtra(EXTRA_FONT_SCALE, 1f) ?: 1f
        val alpha = intent?.getFloatExtra(
            EXTRA_OPACITY,
            OverlayStyle.DEFAULT_BACKGROUND_ALPHA
        ) ?: OverlayStyle.DEFAULT_BACKGROUND_ALPHA
        val colorName = intent?.getStringExtra(EXTRA_BG_COLOR)

        val backgroundColor = when (colorName) {
            "Mavi" -> Color.parseColor("#1E3A5F")
            "Açık" -> Color.parseColor("#F2F2F2")
            else -> OverlayStyle.DEFAULT_BACKGROUND_COLOR
        }
        val textColor = if (colorName == "Açık") Color.parseColor("#1E1E2E") else Color.WHITE

        return OverlayStyle(
            fontScale = fontScale,
            backgroundColor = backgroundColor,
            backgroundAlpha = alpha,
            textColor = textColor
        )
    }

    /**
     * Yeni çeviri çiftlerini geçmişe ekler. Aynı kaynak+çeviri ikilisi
     * tekrar eklenmez; liste en fazla [MAX_HISTORY_ENTRIES] kayıt tutar.
     */
    private fun appendHistory(entities: List<TextEntity>) {
        val additions = entities.mapNotNull { entity ->
            val source = entity.originalText.trim()
            val translated = entity.translatedText?.trim()
            if (source.isEmpty() || translated.isNullOrEmpty()) {
                null
            } else {
                TranslationHistoryItem(source, translated, formatNow())
            }
        }
        if (additions.isEmpty()) return

        val existing = _history.value
        val fresh = additions.filter { candidate ->
            existing.none {
                it.sourceText == candidate.sourceText &&
                    it.translatedText == candidate.translatedText
            }
        }
        if (fresh.isEmpty()) return

        val updated = (fresh + existing).take(MAX_HISTORY_ENTRIES)
        _history.value = updated
        persistHistory(updated)
    }

    private fun persistHistory(items: List<TranslationHistoryItem>) {
        runCatching {
            val array = JSONArray()
            items.forEach { item ->
                array.put(
                    JSONObject().apply {
                        put("sourceText", item.sourceText)
                        put("translatedText", item.translatedText)
                        put("date", item.date)
                    }
                )
            }
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_HISTORY, array.toString())
                .apply()
        }.onFailure { Log.w(TAG, "Geçmiş kaydedilemedi", it) }
    }

    private fun formatNow(): String =
        SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date())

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
        val display = virtualDisplay
        virtualDisplay = null
        if (display != null) releaseSafely("VirtualDisplay") { display.release() }
        val reader = imageReader
        imageReader = null
        if (reader != null) closeImageReader(reader)
        captureWidth = 0
        captureHeight = 0
        captureDensityDpi = 0
        captureRotation = -1
        pendingCaptureSize = null
    }

    private fun closeImageReader(reader: ImageReader) {
        releaseSafely("ImageReader dinleyicisi") { reader.setOnImageAvailableListener(null, null) }
        releaseSafely("ImageReader") { reader.close() }
    }
}
