package com.ihsantokatli.overlaytranslate.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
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
import com.ihsantokatli.overlaytranslate.overlay.FloatingBubbleManager
import com.ihsantokatli.overlaytranslate.overlay.OverlayManager
import com.ihsantokatli.overlaytranslate.overlay.OverlayStyle
import com.ihsantokatli.overlaytranslate.translation.TranslationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "screen_capture_channel"
        private const val NOTIFICATION_ID = 1001
        private const val FRAME_INTERVAL_MS = 700L
        // Ekran bir süre değişmediyse daha seyrek kare alınır (pil/CPU tasarrufu).
        private const val FRAME_INTERVAL_SLOW_MS = 1200L
        private const val UNCHANGED_FRAMES_BEFORE_SLOW = 3
        // Aynı metni her karede yeniden çevirmemek için sonuç önbelleği.
        private const val MAX_TRANSLATION_CACHE = 500
        // Aynı anda en fazla kaç çeviri isteği (ML Kit istemcisi tek nesne).
        private const val TRANSLATION_CONCURRENCY = 3
        private const val HISTORY_PERSIST_DEBOUNCE_MS = 1000L

        private const val PREVIEW_WIDTH = 64
        private const val PREVIEW_HEIGHT = 36
        private const val CHANGE_THRESHOLD = 10.0f
        private const val CAPTURE_TIMEOUT_MS = 300L
        // Gizleme anından en fazla bu kadar önce üretilmiş kare "eski" sayılır.
        private const val MAX_STALE_FRAME_NANOS = 500_000_000L
        // Değişim algılarken overlay'in gölge/kenar payı için genişletme (piksel).
        private const val OVERLAY_MARGIN_PX = 48

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_PERMISSION_DATA = "permissionData"
        const val EXTRA_SOURCE_LANGUAGE = "sourceLanguage"
        const val EXTRA_TARGET_LANGUAGE = "targetLanguage"

        // Overlay görünüm ayarları (durdur/başlat ile uygulanır)
        const val EXTRA_FONT_SCALE = "fontScale"
        const val EXTRA_OPACITY = "opacity"
        const val EXTRA_BG_COLOR = "bgColor"

        // Baloncuk ve dashboard'dan gelen servis aksiyonları
        const val ACTION_PAUSE = "com.ihsantokatli.overlaytranslate.ACTION_PAUSE"
        const val ACTION_RESUME = "com.ihsantokatli.overlaytranslate.ACTION_RESUME"
        const val ACTION_STOP = "com.ihsantokatli.overlaytranslate.ACTION_STOP"

        // Dashboard ile ortak SharedPreferences anahtarları
        private const val KEY_OVERLAY_FONT_SCALE = "overlayFontScale"
        private const val KEY_OVERLAY_OPACITY = "overlayOpacity"
        private const val KEY_OVERLAY_BG_COLOR = "overlayBgColor"

        // Geçmiş kayıtları: sınırlı sayıda, SharedPreferences'ta JSON olarak
        private const val MAX_HISTORY_ENTRIES = 100
        const val PREFS_NAME = "translator_prefs"
        private const val KEY_HISTORY = "translationHistory"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning

        private val _statusMessage = MutableStateFlow<String?>(null)
        val statusMessage: StateFlow<String?> = _statusMessage

        // Servis canlı ama yakalama duraklatılmış mı? Dashboard "Devam Et"
        // butonunu buna göre gösterir.
        private val _isPaused = MutableStateFlow(false)
        val isPaused: StateFlow<Boolean> = _isPaused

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

    private lateinit var ocrManager: OcrManager

    private lateinit var translationManager: TranslationManager

    private lateinit var overlayManager: OverlayManager

    // Ekran kenarındaki yüzen kontrol baloncuğu. Servis yaşadığı sürece açıktır;
    // duraklatma sırasında da kalır, tam durdurmada kaldırılır.
    private var floatingBubble: FloatingBubbleManager? = null

    @Volatile
    private var paused = false

    @Volatile
    private var isProcessing = false

    private enum class CaptureState { IDLE, CAPTURING, PROCESSING }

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

    // Overlay gizlendikten sonra gelen temiz karenin üretim zamanı bundan büyük
    // olmalı. Gizleme öncesi üretilmiş bir karede overlay hâlâ görünür olduğu
    // için o kare OCR'a verilmez (aksi hâlde overlay kendi yazısını okur).
    @Volatile
    private var hideStartedAtNanos = 0L

    private val captureTimeout = Runnable {
        if (captureState == CaptureState.CAPTURING) {
            Log.d(TAG, "Temiz kare gelmedi; overlay geri gösteriliyor")
            hideStartedAtNanos = 0L
            // overlayRects korunur: gösterilen kutular değişim hesabından
            // dışlanmaya devam eder, böylece gizle/göster döngüsü oluşmaz.
            overlayManager.setVisible(true)
            captureState = CaptureState.IDLE
        }
    }

    private var lastRun = 0L

    private var lastFrameEnd = 0L

    // Üst üste kaç karede değişiklik görülmedi? Kare aralığını uyarlamak için.
    private var unchangedFrameCount = 0

    // Kaynak metin -> çeviri. Erişim sırasına göre tutulur; dolduğunda en eski
    // erişilen kayıt atılır (tümünü temizlemek ani yavaşlamaya yol açıyordu).
    private val translationCache =
        LinkedHashMap<String, String>(MAX_TRANSLATION_CACHE, 0.75f, true)

    // Geçmiş yazımını geciktirmek için kullanılan iş.
    private var historyPersistJob: Job? = null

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

            // Baloncuk yeni ekran sınırları içinde kalsın.
            floatingBubble?.onScreenChanged()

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Duraklat / devam et / durdur aksiyonları izin verisi taşımaz;
        // bu yüzden EXTRA_RESULT_CODE kontrolünden önce ele alınır.
        when (intent?.action) {
            ACTION_PAUSE -> {
                pauseCapture()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                resumeCapture()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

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

        // Geçmiş yalnızca ilk başlatmada diskten okunur.
        loadHistoryIfNeeded(this)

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

        overlayManager = OverlayManager(applicationContext, buildOverlayStyle(intent))

        // Yüzen kontrol baloncuğu: Durdur/Devam Et, Ayarlar, Kapat.
        if (floatingBubble == null) {
            floatingBubble = FloatingBubbleManager(
                context = applicationContext,
                onPause = ::pauseCapture,
                onResume = ::resumeCapture,
                onStop = { stopSelf() }
            ).also { it.attach() }
        }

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
        _isPaused.value = false
        paused = false
        floatingBubble?.setRunning(true)

        startScreenCapture()

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Yakalamayı duraklatır: ekrandaki tüm çeviri kutuları kaldırılır ve
     * yeni kareler işlenmez. MediaProjection ve VirtualDisplay **kapatılmaz**;
     * Android 14+ bir token ile yalnızca bir kez `createVirtualDisplay`
     * çağrılmasına izin verdiği için hat canlı tutulur. Böylece "Devam Et"
     * izin penceresi çıkmadan ve yeni görüntü oturumu açmadan çalışır.
     */
    private fun pauseCapture() {
        if (paused) return
        paused = true
        _isPaused.value = true
        _isRunning.value = false

        // Üretimi tamamen durdur: yüzeyi ayır ve okuyucuyu kapat. VirtualDisplay
        // ve MediaProjection canlı kalır (Android 14+ tek token kuralı).
        virtualDisplay?.let { display ->
            runCatching { display.setSurface(null) }
                .onFailure { Log.w(TAG, "Yakalama yüzeyi ayrılamadı", it) }
        }
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        captureGeneration++
        mainHandler.removeCallbacks(captureTimeout)
        captureState = CaptureState.IDLE
        isProcessing = false
        lastPreview = null
        overlayRects = emptyList()

        if (::overlayManager.isInitialized) {
            // Ekranda kalan çeviri yazıları anında kalksın.
            overlayManager.clear()
        }

        floatingBubble?.setRunning(false)
        updateNotification("Duraklatıldı")
        setStatus("Duraklatıldı")
        Log.i(TAG, "Yakalama duraklatıldı")
    }

    /**
     * Duraklatılmış yakalamayı yeniden başlatır. Ayarlar bu sırada okunur,
     * böylece "durdur → devam et" görünüm değişikliklerini uygular.
     *
     * VirtualDisplay/MediaProjection yeniden oluşturulmaz (Android 14+ bir token
     * ile tek `createVirtualDisplay` çağrısına izin verir); yalnızca yeni bir
     * ImageReader bağlanır ve yüzey ona verilir.
     */
    private fun resumeCapture() {
        if (!paused) return

        val display = virtualDisplay
        val size = pendingCaptureSize ?: getCurrentDisplaySize()
        if (display == null || mediaProjection == null || size == null) {
            openAppForRestart()
            setStatus("Devam etmek için uygulamayı açın", isError = true)
            return
        }

        val reader = try {
            createImageReader(size.width, size.height)
        } catch (exception: Exception) {
            Log.e(TAG, "Devam için okuyucu oluşturulamadı", exception)
            openAppForRestart()
            setStatus("Devam etmek için uygulamayı açın", isError = true)
            return
        }
        Log.i(
            TAG,
            "Devam hazırlanıyor: ${size.width}x${size.height}, " +
                "display=${display != null}, projection=${mediaProjection != null}"
        )

        // İlk kare "değişti" sayılıp hemen işlensin diye kare durumu sıfırlanır.
        paused = false
        _isPaused.value = false
        captureGeneration++
        mainHandler.removeCallbacks(captureTimeout)
        captureState = CaptureState.IDLE
        isProcessing = false
        lastPreview = null
        overlayRects = emptyList()
        lastRun = 0L
        lastFrameEnd = 0L
        unchangedFrameCount = 0

        imageReader = reader
        try {
            display.resize(size.width, size.height, size.densityDpi)
            display.setSurface(reader.surface)
        } catch (exception: Exception) {
            Log.e(TAG, "Yakalama yüzeyi yeniden bağlanamadı", exception)
            paused = true
            _isPaused.value = true
            imageReader = null
            reader.setOnImageAvailableListener(null, null)
            reader.close()
            openAppForRestart()
            setStatus("Devam etmek için uygulamayı açın", isError = true)
            return
        }

        captureWidth = size.width
        captureHeight = size.height
        captureDensityDpi = size.densityDpi
        captureRotation = size.rotation
        pendingCaptureSize = null

        if (::overlayManager.isInitialized) {
            overlayManager.updateStyle(currentStyleFromPrefs())
        }

        _isRunning.value = true
        floatingBubble?.setRunning(true)
        updateNotification("Ekrandaki metinler çevriliyor")
        setStatus("Hazır")
        Log.i(TAG, "Yakalama devam etti: ${size.width}x${size.height}")
    }

    /** Devam edilemeyen durumlarda kullanıcının izni yenileyebilmesi için uygulamayı açar. */
    private fun openAppForRestart() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "Uygulama açılamadı", it) }
    }

    override fun onDestroy() {
        releaseCaptureResources()
        mediaProjection?.let { projection ->
            projection.unregisterCallback(projectionCallback)
            projection.stop()
        }
        mediaProjection = null

        // Bekleyen geçmiş yazımını kaybetmeden son halini yaz.
        historyPersistJob?.cancel()
        if (_history.value.isNotEmpty()) {
            writeHistory(_history.value)
        }

        scope.cancel()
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
        floatingBubble?.detach()
        floatingBubble = null
        if (displayListenerRegistered) {
            displayManager.unregisterDisplayListener(displayListener)
            displayListenerRegistered = false
        }

        paused = false
        _isRunning.value = false
        _isPaused.value = false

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

    private fun createNotification(
        text: String = "Ekrandaki metinler çevriliyor"
    ): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Ekran çevirisi etkin")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    /** Çalışan servisin bildirim metnini günceller (duraklatıldı/etkin). */
    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, createNotification(text))
        }.onFailure { Log.w(TAG, "Bildirim güncellenemedi", it) }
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
        mainHandler.removeCallbacks(captureTimeout)
        captureState = CaptureState.IDLE
        isProcessing = false
        lastPreview = null
        overlayRects = emptyList()
        translationCache.clear()
        lastRun = 0L
        lastFrameEnd = 0L
        unchangedFrameCount = 0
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

        if (paused) {
            image.close()
            return
        }

        when (captureState) {
            CaptureState.PROCESSING -> {
                image.close()
                return
            }
            CaptureState.CAPTURING -> {
                // Gizlemeden önce üretilmiş karede overlay hâlâ görünür. Böyle
                // bir kareyi OCR'a vermek overlay'in kendi yazısını okutur;
                // bu yüzden yalnızca gizleme sonrası üretilen kare kullanılır.
                // Zaman damgası 0 ise veya saat tabanı uyuşmuyorsa (çok eski
                // görünüyorsa) kare yine kabul edilir; aksi hâlde bazı
                // cihazlarda hiç kare işlenmeyebilir.
                val frameNanos = image.timestamp
                val frameAgeNanos = hideStartedAtNanos - frameNanos
                if (frameNanos > 0L && hideStartedAtNanos > 0L &&
                    frameAgeNanos > 0L && frameAgeNanos < MAX_STALE_FRAME_NANOS
                ) {
                    Log.d(
                        TAG,
                        "Gizleme öncesi kare atlandı (" +
                            "${frameAgeNanos / 1_000_000}ms eski)"
                    )
                    image.close()
                    return
                }
                hideStartedAtNanos = 0L
                mainHandler.removeCallbacks(captureTimeout)
                captureState = CaptureState.PROCESSING
                isProcessing = true
                lastRun = SystemClock.elapsedRealtime()

                // Değişim önizlemesi Bitmap'ten değil, doğrudan Image'dan
                // üretilir. Böylece IDLE'daki önizleme ile aynı örnekleme
                // kullanılır; iki farklı küçültme yöntemi statik ekranda
                // "değişti" yanılgısına ve titremeye yol açıyordu.
                val preview = image.toGrayPreview()
                val bitmap = image.toBitmapOrNull() ?: run {
                    // Kare alınamadı; overlay gizli kalmasın.
                    overlayManager.setVisible(true)
                    captureState = CaptureState.IDLE
                    isProcessing = false
                    return
                }
                // Temiz kare alındı. Overlay'i OCR/çeviri bitmeden geri göster:
                // önceden çeviri sonuna kadar gizli kalıyor, metinler uzun süre
                // ekrandan kayboluyordu.
                overlayManager.setVisible(true)
                processFrame(bitmap, preview ?: ByteArray(PREVIEW_WIDTH * PREVIEW_HEIGHT), captureGeneration)
            }
            CaptureState.IDLE -> {
                val now = SystemClock.elapsedRealtime()
                val interval =
                    if (unchangedFrameCount >= UNCHANGED_FRAMES_BEFORE_SLOW) {
                        FRAME_INTERVAL_SLOW_MS
                    } else {
                        FRAME_INTERVAL_MS
                    }
                if (now - lastRun < interval) {
                    image.close()
                    return
                }

                // Değişim kontrolü doğrudan Image'ın Y (parlaklık) düzleminden
                // yapılır. Önceden her karede Bitmap üretilip ölçekleniyordu;
                // artık statik ekranda hiç Bitmap ayrılmıyor.
                val preview = image.toGrayPreview()
                if (preview == null) {
                    image.close()
                    return
                }

                if (!hasChanged(preview)) {
                    unchangedFrameCount++
                    image.close()
                    return
                }

                // Değişim var: overlay gizlenir ve hemen temiz kare beklenir.
                // Araya yapay gecikme konmaz; gizlemenin ürettiği ilk kare
                // kaçırılırsa statik ekranda yeni kare gelmeyip döngü oluşuyordu.
                image.close()
                unchangedFrameCount = 0
                lastRun = now
                overlayManager.setVisible(false)
                hideStartedAtNanos = System.nanoTime()
                captureState = CaptureState.CAPTURING
                mainHandler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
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
            if (generation != captureGeneration) return
            if (redraw != null) {
                overlayManager.showTranslations(redraw)
                // Değişim algılama overlay'in kendi çizimini "değişiklik" sanmasın.
                // Gerçekten çizilen kutular OCR kutusundan büyük olabilir; bu yüzden
                // kutu sınırları bir miktar genişletilir.
                overlayRects = overlayManager.drawnBounds().map { rect ->
                    Rect(rect).apply {
                        inset(-OVERLAY_MARGIN_PX, -OVERLAY_MARGIN_PX)
                    }
                }
                appendHistory(redraw)
            }
            overlayManager.setVisible(true)
            lastPreview = preview
            unchangedFrameCount = 0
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

                val translateStart = SystemClock.elapsedRealtime()
                scope.launch {
                    // Ekrandaki tüm bloklar çevrilip çizilir; önbellekte olanlar
                    // tekrar çevrilmez. Önceki sürümde yalnızca "yeni" bloklar
                    // çizildiği için her karede eski çeviriler kayboluyor,
                    // metinler sabit durmuyordu.
                    val keys = entities.map { it.originalText.trim() }
                    val uniqueKeys = keys.filter { it.isNotEmpty() }.distinct()

                    // Önbellekte olanlar anında çözülür; olmayanlar en fazla
                    // TRANSLATION_CONCURRENCY kadar paralel istekle çevrilir.
                    val resolved = HashMap<String, String?>(uniqueKeys.size)
                    uniqueKeys.forEach { key ->
                        translationCache[key]?.let { resolved[key] = it }
                    }
                    val missing = uniqueKeys.filter {
                        it !in resolved && it.any { c -> c.isLetter() }
                    }

                    if (missing.isNotEmpty()) {
                        val semaphore = Semaphore(TRANSLATION_CONCURRENCY)
                        coroutineScope {
                            missing.map { key ->
                                async {
                                    semaphore.withPermit {
                                        val result = runCatching {
                                            translationManager.translate(key)
                                        }.onFailure { ex ->
                                            Log.e(TAG, "Çeviri hatası", ex)
                                            setStatus("Çeviri hatası", isError = true)
                                        }.getOrNull()
                                        if (result != null && result.isNotBlank()) {
                                            // Önbellek dolduysa tümünü temizlemek yerine
                                            // en eski erişilen kaydı at (ani yavaşlama olmasın).
                                            if (translationCache.size >= MAX_TRANSLATION_CACHE) {
                                                translationCache.keys.firstOrNull()?.let {
                                                    translationCache.remove(it)
                                                }
                                            }
                                            translationCache[key] = result
                                        }
                                        key to result
                                    }
                                }
                            }.awaitAll().forEach { (key, result) ->
                                resolved[key] = result
                            }
                        }
                    }

                    val translated = entities.map { entity ->
                        val key = entity.originalText.trim()
                        val updated = entity.copy(translatedText = resolved[key])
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
     * Dashboard'da kaydedilmiş güncel overlay ayarlarını okur.
     * Duraklatma sonrası "devam et" sırasında uygulanır.
     */
    private fun currentStyleFromPrefs(): OverlayStyle {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val styleIntent = Intent().apply {
            putExtra(
                EXTRA_FONT_SCALE,
                prefs.getFloat(KEY_OVERLAY_FONT_SCALE, 1f)
            )
            putExtra(
                EXTRA_OPACITY,
                prefs.getFloat(
                    KEY_OVERLAY_OPACITY,
                    OverlayStyle.DEFAULT_BACKGROUND_ALPHA
                )
            )
            putExtra(
                EXTRA_BG_COLOR,
                prefs.getString(KEY_OVERLAY_BG_COLOR, "Koyu")
            )
        }
        return buildOverlayStyle(styleIntent)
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
        scheduleHistoryPersist(updated)
    }

    /**
     * Geçmiş yazımını 1 sn geciktirir. Ekran her değiştiğinde JSON kurup
     * diske yazmak yerine son değişiklikten sonra tek yazma yapılır.
     */
    private fun scheduleHistoryPersist(items: List<TranslationHistoryItem>) {
        historyPersistJob?.cancel()
        historyPersistJob = scope.launch {
            delay(HISTORY_PERSIST_DEBOUNCE_MS)
            withContext(Dispatchers.IO) { writeHistory(items) }
        }
    }

    private fun writeHistory(items: List<TranslationHistoryItem>) {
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

    /**
     * Image'ın piksel düzleminden 64x36 gri önizleme üretir.
     * Bitmap oluşturmadan değişim algılamayı mümkün kılar.
     *
     * ImageReader `RGBA_8888` ile açıldığı için piksel başına 4 bayt vardır;
     * okunabilirlik adına R/G/B kanallarından parlaklık hesaplanır.
     */
    private fun Image.toGrayPreview(): ByteArray? {
        val plane = planes.getOrNull(0) ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (width <= 0 || height <= 0 || pixelStride <= 0 || rowStride <= 0) return null

        val gray = ByteArray(PREVIEW_WIDTH * PREVIEW_HEIGHT)
        val stepX = width.toFloat() / PREVIEW_WIDTH
        val stepY = height.toFloat() / PREVIEW_HEIGHT
        for (py in 0 until PREVIEW_HEIGHT) {
            val srcY = (py * stepY).toInt().coerceIn(0, height - 1)
            val rowStart = srcY * rowStride
            for (px in 0 until PREVIEW_WIDTH) {
                val srcX = (px * stepX).toInt().coerceIn(0, width - 1)
                val index = rowStart + srcX * pixelStride
                if (index < 0 || index >= buffer.limit()) continue
                gray[py * PREVIEW_WIDTH + px] = if (pixelStride >= 3 &&
                    index + 2 < buffer.limit()
                ) {
                    val r = buffer.get(index).toInt() and 0xFF
                    val g = buffer.get(index + 1).toInt() and 0xFF
                    val b = buffer.get(index + 2).toInt() and 0xFF
                    ((r * 299 + g * 587 + b * 114) / 1000).toByte()
                } else {
                    buffer.get(index)
                }
            }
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
