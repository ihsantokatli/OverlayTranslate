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
import com.ihsantokatli.overlaytranslate.R
import com.ihsantokatli.overlaytranslate.model.TextEntity
import com.ihsantokatli.overlaytranslate.model.TranslatedEntity
import com.ihsantokatli.overlaytranslate.model.toTranslatedEntity
import com.ihsantokatli.overlaytranslate.model.TranslationHistoryItem
import com.ihsantokatli.overlaytranslate.ocr.OcrManager
import com.ihsantokatli.overlaytranslate.overlay.FloatingBubbleManager
import com.ihsantokatli.overlaytranslate.overlay.OverlayManager
import com.ihsantokatli.overlaytranslate.overlay.OverlayStyle
import com.ihsantokatli.overlaytranslate.translation.TranslationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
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
import kotlinx.coroutines.withTimeout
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
        // Kaydırma başladığında eski çeviriler ekranda kalmasın diye sık örnekle.
        private const val FRAME_INTERVAL_MS = 120L
        // Ekran bir süre değişmediyse daha seyrek kare alınır (pil/CPU tasarrufu).
        private const val FRAME_INTERVAL_SLOW_MS = 400L
        private const val UNCHANGED_FRAMES_BEFORE_SLOW = 4
        // Aynı metni her karede yeniden çevirmemek için sonuç önbelleği.
        private const val MAX_TRANSLATION_CACHE = 500
        // Aynı anda en fazla kaç çeviri isteği (ML Kit istemcisi tek nesne).
        private const val TRANSLATION_CONCURRENCY = 3
        // OCR/çeviri hattı bu sürede sonuç üretmezse PROCESSING durumunu bırak.
        private const val PROCESSING_TIMEOUT_MS = 20_000L
        // Tek bir çeviri isteği bu süreyi aşarsa atlanır; awaitAll takılmaz.
        private const val TRANSLATION_TIMEOUT_MS = 5_000L
        // OCR başarısızsa bir sonraki denemeden önce beklenecek süre.
        private const val OCR_RETRY_DELAY_MS = 1_000L
        private const val HISTORY_PERSIST_DEBOUNCE_MS = 1000L

        private const val PREVIEW_WIDTH = 64
        private const val PREVIEW_HEIGHT = 36
        private const val CHANGE_THRESHOLD = 10.0f
        // Ekranın "durdu" sayılması için ardışık kareler arası ortalama fark eşiği.
        private const val SETTLE_THRESHOLD = 2.5f
        // Overlay kutuları içindeki fark bunun altındaysa kare hâlâ overlay'i
        // gösteriyor demektir (gizleme ekrana yansımamış).
        private const val OVERLAY_VISIBLE_MAX_DIFF = 1.0f
        // Ekran hiç durmuyorsa (video) bu süre sonunda en yeni kare işlenir.
        private const val SETTLE_MAX_WAIT_MS = 600L
        // Sonucun eskidiğini anlamak için metin kutularına eklenen pay (piksel).
        private const val STALE_MARGIN_PX = 24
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

        // Bilal'den veya çeviri motorundan akan canlı çeviri akışı (Flow<List<TranslatedEntity>>)
        private val _translatedEntities = MutableStateFlow<List<TranslatedEntity>>(emptyList())
        val translatedEntities: StateFlow<List<TranslatedEntity>> = _translatedEntities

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

    // Çeviri modeli hazır olmadan yakalama başlatılmaz; ilk karenin
    // çevirisi model indirmesiyle yarışmasın.
    @Volatile
    private var modelReady = false

    @Volatile
    private var isProcessing = false

    private enum class CaptureState { IDLE, SETTLING, PROCESSING }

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

    // Overlay gizlendikten sonra gelen karenin üretim zamanı bundan büyük
    // olmalı. Gizleme öncesi üretilmiş karede overlay hâlâ görünür olduğu
    // için o kare OCR'a verilmez (aksi hâlde overlay kendi çevirisini okur).
    @Volatile
    private var hideStartedAtNanos = 0L

    // Kaydırma sırasında ekran sabit değildir; böyle bir kareyi OCR'a vermek
    // yarım/bulanık metin ve anlamsız çeviri üretir. Değişimden sonra iki
    // ardışık kare birbirine yakın olana kadar beklenir.
    private var settlePreview: ByteArray? = null
    private var settleStart = 0L

    // Overlay gizlenirken alınan kare (overlay hâlâ görünür olabilir) ve
    // gizlemenin gerçekten ekrana yansıdığını doğrulayan bayrak. Zaman damgası
    // güvenilmez cihazlarda da overlay'in kendi yazısının OCR edilmesini önler.
    private var preHidePreview: ByteArray? = null
    private var cleanFrameConfirmed = false

    // Henüz işlenmemiş en yeni kare. PROCESSING sırasında da güncel tutulur;
    // çeviri bitince ekran değişmişse eski sonuç çizilmez, bu kare işlenir.
    private var pendingImage: Image? = null
    private var pendingPreview: ByteArray? = null

    // OCR'a verilen karenin önizlemesi. Sonucun hâlâ geçerli olup olmadığını
    // anlamak için en yeni kare önizlemesiyle karşılaştırılır.
    private var processingPreview: ByteArray? = null

    // OCR/çeviri bir nedenle tamamlanmazsa PROCESSING sonsuza kadar açık kalır
    // ve overlay gizli kalır. Bu zamanlayıcı hattı serbest bırakır.
    private val processingTimeout = Runnable {
        if (captureState != CaptureState.PROCESSING) return@Runnable
        val generation = processingGeneration ?: return@Runnable
        if (generation != captureGeneration) return@Runnable
        Log.w(TAG, "OCR/çeviri zaman aşımı; kare atlanıyor")
        setStatus("Çeviri gecikti, yeniden deneniyor")
        // Geç gelen OCR/çeviri sonuçlarının çizilmesini engelle.
        captureGeneration++
        closePendingImage()
        pendingPreview = null
        processingPreview = null
        processingGeneration = null
        lastPreview = null
        lastRun = 0L
        lastFrameEnd = SystemClock.elapsedRealtime()
        captureState = CaptureState.IDLE
        isProcessing = false
        // Eski çevirileri geri göster; bir sonraki kare yeni çeviriyi getirir.
        if (::overlayManager.isInitialized) {
            overlayManager.setVisible(true)
        }
    }

    // Zaman aşımının hangi kareye ait olduğunu tutar (eski kareler geçersiz).
    @Volatile
    private var processingGeneration: Long? = null

    private val settleTimeout = Runnable {
        if (captureState == CaptureState.SETTLING) {
            val image = pendingImage
            val preview = pendingPreview
            if (image != null && preview != null) {
                Log.d(TAG, "Ekran sürekli değişiyor; en yeni kare işleniyor")
                pendingImage = null
                pendingPreview = null
                settlePreview = null
                hideStartedAtNanos = 0L
                startProcessing(image, preview, captureGeneration)
            } else {
                Log.d(TAG, "Kararlı kare gelmedi; IDLE'a dönülüyor")
                // Temiz kare hiç gelmedi; eski çevirileri geri göster ki ekran
                // boş kalmasın. overlayRects korunur, gizle/göster döngüsü olmaz.
                if (::overlayManager.isInitialized) {
                    overlayManager.setVisible(true)
                }
                preHidePreview = null
                cleanFrameConfirmed = false
                captureState = CaptureState.IDLE
            }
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

        overlayManager = OverlayManager(applicationContext, buildOverlayStyle(intent)).apply {
            onPermissionRevoked = {
                Log.w(TAG, "SYSTEM_ALERT_WINDOW izni çalışma anında kapatıldı; servis durduruluyor.")
                setStatus("Ekran çizim izni kapatıldı", isError = true)
                stopSelf()
            }
        }
        // Canlı Flow<List<TranslatedEntity>> akışını dinlemeye başla
        overlayManager.observeTranslations(_translatedEntities, scope)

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
        updateNotification("Çeviri modeli indiriliyor...")

        _isRunning.value = true
        _isPaused.value = false
        paused = false
        floatingBubble?.setRunning(true)

        startCaptureWhenModelReady()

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
        mainHandler.removeCallbacks(settleTimeout)
        mainHandler.removeCallbacks(processingTimeout)
        closePendingImage()
        settlePreview = null
        processingPreview = null
        preHidePreview = null
        cleanFrameConfirmed = false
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

        // Model indirmesi sürerken veya indirme bitmiş ama yakalama henüz
        // başlamamışken "Devam Et"e basılabilir. VirtualDisplay yoksa normal
        // devam yolu uygulanamaz; model hazırsa yakalamayı burada başlat.
        if (virtualDisplay == null) {
            if (mediaProjection == null) {
                openAppForRestart()
                setStatus("Devam etmek için uygulamayı açın", isError = true)
                return
            }

            paused = false
            _isPaused.value = false
            _isRunning.value = true
            floatingBubble?.setRunning(true)
            if (modelReady) {
                setStatus("Hazır")
                updateNotification("Ekrandaki metinler çevriliyor")
                startScreenCapture()
            } else {
                setStatus("Çeviri modeli indiriliyor...")
                updateNotification("Çeviri modeli indiriliyor...")
            }
            return
        }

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
                "projection=${mediaProjection != null}"
        )

        // İlk kare "değişti" sayılıp hemen işlensin diye kare durumu sıfırlanır.
        paused = false
        _isPaused.value = false
        captureGeneration++
        mainHandler.removeCallbacks(settleTimeout)
        mainHandler.removeCallbacks(processingTimeout)
        closePendingImage()
        settlePreview = null
        processingPreview = null
        preHidePreview = null
        cleanFrameConfirmed = false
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
        mainHandler.removeCallbacks(settleTimeout)
        mainHandler.removeCallbacks(processingTimeout)
        closePendingImage()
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
            .setSmallIcon(R.drawable.ic_stat_translate)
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

    /**
     * Çeviri modeli hazır olduktan sonra yakalamayı başlatır. Model
     * indirilirken yakalama açılırsa ilk kare çevrilemez; bu yüzden sıra
     * garanti edilir. İndirme sürerken kullanıcı duraklattıysa yakalama
     * başlatılmaz, "Devam Et" beklenir.
     */
    private fun startCaptureWhenModelReady() {
        scope.launch {
            val ready = try {
                translationManager.downloadModelIfNeeded()
                true
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                Log.e(TAG, "Çeviri modeli indirilemedi", exception)
                false
            }

            modelReady = ready
            if (!ready) {
                setStatus(
                    "Model indirilemedi. İnterneti kontrol edip yeniden deneyin.",
                    isError = true
                )
                updateNotification("Çeviri modeli indirilemedi")
                stopSelf()
                return@launch
            }

            if (paused) return@launch

            setStatus("Hazır")
            updateNotification("Ekrandaki metinler çevriliyor")
            startScreenCapture()
        }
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
        mainHandler.removeCallbacks(settleTimeout)
        mainHandler.removeCallbacks(processingTimeout)
        closePendingImage()
        settlePreview = null
        processingPreview = null
        preHidePreview = null
        cleanFrameConfirmed = false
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

        // Güvenlik Kontrolü: SYSTEM_ALERT_WINDOW izni kapatılmışsa çökmeyi engelle ve durdur
        if (!overlayManager.canDrawOverlays()) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW izni kapatıldı; servis güvenli şekilde durduruluyor.")
            setStatus("Ekran çizim izni kapatıldı", isError = true)
            image.close()
            overlayManager.hideOverlay()
            stopSelf()
            return
        }

        if (paused) {
            image.close()
            return
        }

        when (captureState) {
            CaptureState.PROCESSING -> {
                // Sonuç beklenirken ekran değişebilir (kaydırma). En yeni kareyi
                // tut; çeviri bitince sonucun hâlâ geçerli olup olmadığını
                // bununla kontrol edeceğiz.
                pendingImage?.close()
                pendingImage = image
                pendingPreview = image.toGrayPreview()
                return
            }
            CaptureState.SETTLING -> {
                // Gizlemeden önce üretilmiş karede overlay hâlâ görünür; kullanma.
                val frameNanos = image.timestamp
                val frameAgeNanos = hideStartedAtNanos - frameNanos
                if (frameNanos > 0L && hideStartedAtNanos > 0L &&
                    frameAgeNanos > 0L && frameAgeNanos < MAX_STALE_FRAME_NANOS
                ) {
                    image.close()
                    return
                }

                val preview = image.toGrayPreview()
                if (preview == null) {
                    image.close()
                    return
                }

                // Overlay gizlemesi bu kareye yansıdı mı? Yansımadıysa kare
                // overlay'in kendi çevirisini içeriyor olabilir; sonrakini bekle.
                // Bu kontrol zaman damgasına güvenmeyen cihazlar için de çalışır.
                if (!cleanFrameConfirmed) {
                    val pre = preHidePreview
                    val overlayDiff = if (pre != null) {
                        overlayAreaDiff(pre, preview)
                    } else {
                        null
                    }
                    val stillShowsOverlay = overlayDiff != null &&
                        overlayDiff < OVERLAY_VISIBLE_MAX_DIFF
                    if (stillShowsOverlay) {
                        image.close()
                        return
                    }
                    cleanFrameConfirmed = true
                    preHidePreview = null
                }

                // Kaydırma sürüyorsa ardışık kareler birbirinden çok farklıdır.
                // İki kare birbirine yakınlaşınca ekran durmuş demektir.
                // Overlay kutuları hariç tutulur: overlay'in gizlenmesi tek
                // başına "hareket" sayılıp gereksiz beklemeye yol açmasın.
                val base = settlePreview
                val stable = base != null &&
                    averageDiffIgnoringOverlay(base, preview) < SETTLE_THRESHOLD
                val timedOut =
                    SystemClock.elapsedRealtime() - settleStart >= SETTLE_MAX_WAIT_MS

                if (!stable && !timedOut) {
                    settlePreview = preview
                    pendingImage?.close()
                    pendingImage = image
                    pendingPreview = preview
                    return
                }

                // Kararlı kare: doğrudan işle.
                closePendingImage()
                settlePreview = null
                preHidePreview = null
                cleanFrameConfirmed = false
                hideStartedAtNanos = 0L
                mainHandler.removeCallbacks(settleTimeout)
                mainHandler.removeCallbacks(processingTimeout)
                startProcessing(image, preview, captureGeneration)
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

                // Değişim kontrolü doğrudan Image'ın parlaklık düzleminden
                // yapılır; statik ekranda hiç Bitmap ayrılmıyor.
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

                // Değişim var: overlay gizlenir ve ekranın oturması beklenir.
                // Kaydırma sırasında OCR yapılırsa yarım/bulanık metin okunur
                // ve anlamsız çeviriler ekrana yazılır.
                unchangedFrameCount = 0
                lastRun = now
                val overlayWasVisible = overlayManager.isVisible()
                overlayManager.setVisible(false)
                hideStartedAtNanos = System.nanoTime()
                settlePreview = preview
                settleStart = now
                closePendingImage()
                if (overlayWasVisible) {
                    // Gizlemenin ekrana yansıdığı ilk kareyi doğrula.
                    image.close()
                    cleanFrameConfirmed = false
                    preHidePreview = preview
                } else {
                    // Gizlenecek çizim yoktu; bu kare zaten temiz. Yeni kare
                    // gelmezse timeout'ta bu kare işlenir (ör. "Devam Et"
                    // sonrası tek kare üretilen durumlar).
                    pendingImage = image
                    pendingPreview = preview
                    cleanFrameConfirmed = true
                    preHidePreview = null
                    overlayRects = emptyList()
                }
                captureState = CaptureState.SETTLING
                mainHandler.postDelayed(settleTimeout, SETTLE_MAX_WAIT_MS)
            }
        }
    }

    /**
     * Verilen temiz kareyi OCR/çeviri hattına verir. Kare işlenirken en yeni
     * kare [pendingImage] içinde tutulur; ekran değişirse eski sonuç çizilmez.
     */
    private fun startProcessing(image: Image, preview: ByteArray, generation: Long) {
        mainHandler.removeCallbacks(settleTimeout)
        mainHandler.removeCallbacks(processingTimeout)
        mainHandler.postDelayed(processingTimeout, PROCESSING_TIMEOUT_MS)
        processingGeneration = generation
        captureState = CaptureState.PROCESSING
        isProcessing = true
        processingPreview = preview
        lastRun = SystemClock.elapsedRealtime()

        val bitmap = image.toBitmapOrNull() ?: run {
            Log.w(TAG, "Temiz kare Bitmap'e çevrilemedi")
            mainHandler.removeCallbacks(processingTimeout)
            processingGeneration = null
            processingPreview = null
            pendingPreview = null
            closePendingImage()
            // Ekran yazısız kalmasın: mevcut kutular geçici olarak geri gösterilir.
            // lastPreview sıfırlandığı için bir sonraki kare yeni çeviriyi dener.
            if (::overlayManager.isInitialized) {
                overlayManager.setVisible(true)
            }
            hideStartedAtNanos = 0L
            lastPreview = null
            lastRun = 0L
            captureState = CaptureState.IDLE
            isProcessing = false
            return
        }
        processFrame(bitmap, preview, generation)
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
            mainHandler.removeCallbacks(processingTimeout)
            processingGeneration = null
            if (generation != captureGeneration) {
                closePendingImage()
                return
            }

            // Bilal'den akan Flow<List<TranslatedEntity>> icin akisi guncelle
            val translatedList = redraw?.map { it.toTranslatedEntity() } ?: emptyList()
            _translatedEntities.value = translatedList

            // Ceviri surerken ekran kaydiysa (veya icerik degistiyse) kutular
            // yeni icerikle hizasiz olur; boyle bir sonucu cizmek "karismis"
            // yazilar uretir. En yeni kareyi yeniden islemeyi tercih et.
            val latest = pendingPreview
            val processed = processingPreview
            val textBoxes = redraw?.mapNotNull { it.boundingBox }.orEmpty()
            val textAreaDiff = if (textBoxes.isNotEmpty() &&
                latest != null && processed != null
            ) {
                averageDiffInRects(processed, latest, textBoxes)
            } else {
                null
            }
            val stale = textAreaDiff != null && textAreaDiff >= SETTLE_THRESHOLD

            if (stale) {
                Log.d(TAG, "Kare islenirken ekran degisti; eski sonuc cizilmedi")
                val heldImage = pendingImage
                val heldPreview = latest
                pendingImage = null
                pendingPreview = null
                processingPreview = null
                captureState = CaptureState.IDLE
                isProcessing = false
                if (heldImage != null && heldPreview != null) {
                    startProcessing(heldImage, heldPreview, generation)
                } else {
                    heldImage?.close()
                    lastPreview = null
                    lastRun = 0L
                }
                return
            }

            closePendingImage()
            processingPreview = null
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
                overlayManager.setVisible(true)
            } else {
                // OCR başarısız: eski çeviriler yeni içerikle hizasız olabilir.
                // Yanlış yazı göstermek yerine gizli bırak.
                overlayRects = emptyList()
            }
            // OCR hatasında son kare sıfırlanmazsa statik ekranda değişim
            // algılanmaz ve overlay sonsuza kadar gizli kalır. Son kare
            // sıfırlanıp kısa bir bekleme ile yeniden deneme sağlanır.
            val ocrFailed = redraw == null
            lastPreview = if (ocrFailed) null else preview
            if (ocrFailed) {
                lastRun = SystemClock.elapsedRealtime() + OCR_RETRY_DELAY_MS
            }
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
                    val translated = try {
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
                                            val result = try {
                                                withTimeout(TRANSLATION_TIMEOUT_MS) {
                                                    translationManager.translate(key)
                                                }
                                            } catch (timeout: TimeoutCancellationException) {
                                                Log.w(TAG, "Çeviri zaman aşımı: $key")
                                                null
                                            } catch (cancellation: CancellationException) {
                                                throw cancellation
                                            } catch (exception: Exception) {
                                                Log.e(TAG, "Çeviri hatası", exception)
                                                setStatus("Çeviri hatası", isError = true)
                                                null
                                            }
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

                        val translateMs = SystemClock.elapsedRealtime() - translateStart
                        val totalMs = SystemClock.elapsedRealtime() - frameStart
                        Log.d(
                            "PERF",
                            "Çeviri süresi=${translateMs}ms, " +
                                "toplam kare süresi=${totalMs}ms"
                        )

                        entities.map { entity ->
                            val key = entity.originalText.trim()
                            val updated = entity.copy(translatedText = resolved[key])
                            Log.d("TR", "${updated.originalText} -> ${updated.translatedText}")
                            updated
                        }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (exception: Exception) {
                        Log.e(TAG, "Çeviri hattı hatası", exception)
                        setStatus("Çeviri hatası", isError = true)
                        null
                    } finally {
                        // Hata ve iptal yollarında da Bitmap serbest bırakılır.
                        bitmap.recycle()
                    }

                    if (generation != captureGeneration) return@launch
                    finishFrame(translated)
                }
            },
            onFailure = { exception ->
                Log.e("OCR", "OCR hatası", exception)
                try {
                    finishFrame(null)
                } finally {
                    bitmap.recycle()
                }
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

    /**
     * Yalnızca verilen metin kutuları içindeki ortalama fark (0-255).
     * Kutular yakalama pikselinden önizleme ölçeğine indirilir ve
     * [STALE_MARGIN_PX] kadar genişletilir. Maskelenen hücre yoksa null döner.
     */
    private fun averageDiffInRects(
        a: ByteArray,
        b: ByteArray,
        rects: List<Rect>
    ): Float? {
        if (a.size != b.size || a.isEmpty() || rects.isEmpty()) return null
        val captureWidth = imageReader?.width ?: 1
        val captureHeight = imageReader?.height ?: 1
        if (captureWidth <= 0 || captureHeight <= 0) return null

        val scaleX = PREVIEW_WIDTH.toFloat() / captureWidth
        val scaleY = PREVIEW_HEIGHT.toFloat() / captureHeight
        val mask = BooleanArray(PREVIEW_WIDTH * PREVIEW_HEIGHT)
        var masked = 0
        rects.forEach { rect ->
            val left = ((rect.left - STALE_MARGIN_PX) * scaleX)
                .toInt().coerceIn(0, PREVIEW_WIDTH - 1)
            val top = ((rect.top - STALE_MARGIN_PX) * scaleY)
                .toInt().coerceIn(0, PREVIEW_HEIGHT - 1)
            val right = ((rect.right + STALE_MARGIN_PX) * scaleX)
                .toInt().coerceIn(0, PREVIEW_WIDTH - 1)
            val bottom = ((rect.bottom + STALE_MARGIN_PX) * scaleY)
                .toInt().coerceIn(0, PREVIEW_HEIGHT - 1)
            for (y in top..bottom) {
                for (x in left..right) {
                    val index = y * PREVIEW_WIDTH + x
                    if (!mask[index]) {
                        mask[index] = true
                        masked++
                    }
                }
            }
        }
        if (masked == 0) return null

        var total = 0L
        for (i in a.indices) {
            if (!mask[i]) continue
            total += abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
        }
        return total.toFloat() / masked
    }

    /** Bekletilen en yeni kareyi kapatır. */
    private fun closePendingImage() {
        pendingImage?.close()
        pendingImage = null
        pendingPreview = null
    }

    /** Overlay'in çizdiği kutuların önizleme üzerindeki maskesi. */
    private fun overlayMask(): BooleanArray {
        val excluded = BooleanArray(PREVIEW_WIDTH * PREVIEW_HEIGHT)
        if (overlayRects.isEmpty()) return excluded

        val scaleX = PREVIEW_WIDTH.toFloat() / (imageReader?.width ?: 1)
        val scaleY = PREVIEW_HEIGHT.toFloat() / (imageReader?.height ?: 1)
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
        return excluded
    }

    /**
     * Overlay kutularını hariç tutarak iki önizleme arasındaki ortalama fark.
     * Gizleme/gösterme sırasında overlay'in kendi değişimi "hareket" sayılmasın.
     */
    private fun averageDiffIgnoringOverlay(a: ByteArray, b: ByteArray): Float {
        if (a.size != b.size || a.isEmpty()) return 255f
        val excluded = overlayMask()
        var total = 0L
        var compared = 0
        for (i in a.indices) {
            if (i < excluded.size && excluded[i]) continue
            total += abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
            compared++
        }
        if (compared == 0) return 0f
        return total.toFloat() / compared
    }

    /**
     * Yalnızca overlay kutuları içindeki ortalama fark. Maske boşsa null döner.
     * Gizlemenin ekrana yansıyıp yansımadığını anlamak için kullanılır.
     */
    private fun overlayAreaDiff(a: ByteArray, b: ByteArray): Float? {
        if (a.size != b.size || a.isEmpty()) return null
        val mask = overlayMask()
        var total = 0L
        var compared = 0
        for (i in a.indices) {
            if (!mask[i]) continue
            total += abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
            compared++
        }
        if (compared == 0) return null
        return total.toFloat() / compared
    }

    private fun hasChanged(preview: ByteArray): Boolean {
        val previous = lastPreview ?: return true

        val excluded = overlayMask()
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
        closePendingImage()
        mainHandler.removeCallbacks(settleTimeout)
        mainHandler.removeCallbacks(processingTimeout)
        settlePreview = null
        processingPreview = null
        preHidePreview = null
        cleanFrameConfirmed = false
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
