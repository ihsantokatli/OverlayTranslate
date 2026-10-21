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
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.util.Log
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
import kotlinx.coroutines.launch
import kotlin.math.abs

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "screen_capture_channel"
        private const val NOTIFICATION_ID = 1001
        private const val FRAME_INTERVAL_MS = 1000L
        // shownTranslations kümesinin üst sınırı; aşılırsa komple temizlenir.
        private const val MAX_SHOWN_ENTRIES = 200

        // --- Tur 2: Değişim algılama + temiz yakalama ---
        // Kareleri hızlı kıyaslamak için küçültülmüş gri tonlamalı önizleme boyutu.
        private const val PREVIEW_WIDTH = 64
        private const val PREVIEW_HEIGHT = 36
        // Değişim eşiği: önizlemede ortalama mutlak fark (0-255). Küçük tutulursa
        // her kare "değişti" sayılır ve OCR sürekli çalışır; büyük tutulursa küçük
        // sayfa değişimleri kaçar. Kolay ayarlanabilir diye sabit.
        private const val CHANGE_THRESHOLD = 8.0f
        // Overlay gizlendikten sonra temiz kareyi beklerken geçen süre. Gizleme
        // çizim döngüsünde geç etkili olduğundan bu süre boyunca gelen kareler atılır.
        private const val HIDE_DELAY_MS = 120L
        // CAPTURING durumunda kare gelmezse (statik ekranda VirtualDisplay kare
        // üretmeyebilir) overlay'i geri açıp IDLE'e dönmek için beklenen süre.
        private const val CAPTURE_TIMEOUT_MS = 1500L

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_PERMISSION_DATA = "permissionData"
        // Dil extra anahtarları (Dashboard'dan gelir)
        const val EXTRA_SOURCE_LANGUAGE = "sourceLanguage"
        const val EXTRA_TARGET_LANGUAGE = "targetLanguage"

        // Servisin çalışıp çalışmadığını UI ile paylaşır. Sistem MediaProjection'ı
        // durdurduğunda (Callback.onStop -> stopSelf) bu akış false olur ve buton
        // otomatik olarak "Çeviriyi Başlat"a döner. Companion'da tutulur çünkü
        // ViewModel/DI kullanılmıyor.
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning

        // Kullanıcıya gösterilecek kısa durum mesajı (model indirme, hata vb.).
        // null ise mesaj yok demektir.
        private val _statusMessage = MutableStateFlow<String?>(null)
        val statusMessage: StateFlow<String?> = _statusMessage

        // Aynı hata mesajının spam olmasını engeller (en fazla RATE_LIMIT_MS'de bir).
        private const val RATE_LIMIT_MS = 5000L
        private var lastErrorShownAt = 0L

        /**
         * Durum mesajını ayarlar. Hata mesajları RATE_LIMIT_MS içinde tekrar
         * gösterilmez (arka planda sık sık çeviri hatası alınabilir).
         */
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

    // Servis ömrü boyunca yaşayan coroutine kapsamı (hata izolasyonu için SupervisorJob)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Ekran karesi üzerindeki metinleri tanıyan ML Kit yöneticisi
    private lateinit var ocrManager: OcrManager

    // Metinleri çeviren ML Kit yöneticisi (İngilizce -> Türkçe varsayılan)
    private lateinit var translationManager: TranslationManager

    // Çevirileri ekranın üzerine çizen overlay yöneticisi
    private lateinit var overlayManager: OverlayManager

    // Bir kare işlenirken true olur; yeni karelerin üst üste işlenmesini engeller
    @Volatile
    private var isProcessing = false

    // --- Tur 2: Geri besleme döngüsü + gereksiz OCR için durum makinesi ---
    // IDLE      : normal bekleme; kare gelince değişim algılanır.
    // HIDING    : değişiklik algılandı, overlay INVISIBLE yapıldı, ~HIDE_DELAY_MS
    //             bekleniyor; bu sırada gelen kareler atılır (gizleme geç etkili).
    // CAPTURING : gizlemeden sonra gelen ilk temiz kare OCR'a verilir.
    // PROCESSING: OCR + çeviri sürüyor; yeni kareler atılır.
    private enum class CaptureState { IDLE, HIDING, CAPTURING, PROCESSING }

    @Volatile
    private var captureState = CaptureState.IDLE

    // Son onaylanan karenin küçük gri tonlamalı önizlemesi (değişim kıyası için).
    private var lastPreview: ByteArray? = null

    // Ekranda şu an çizili olan çeviri kutuları; önizleme karşılaştırmasında
    // bu bölgeler dışarıda bırakılır ki overlay'in kendisi "değişiklik" sayılmasın.
    private var overlayRects: List<Rect> = emptyList()

    // Gizleme->yakalama geçişini planlamak için (HIDING durumunda HIDE_DELAY_MS sonra)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val finishHiding = Runnable {
        if (captureState == CaptureState.HIDING) {
            captureState = CaptureState.CAPTURING
            Log.d(TAG, "Gizleme bitti; temiz kare bekleniyor")
            // Statik ekranda VirtualDisplay kare üretmeyebilir; bu durumda
            // CAPTURE_TIMEOUT_MS sonra overlay'i geri aç ve IDLE'e dön.
            mainHandler.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        }
    }

    // CAPTURING'de kare hiç gelmezse devreye girer: overlay'i geri açar, IDLE'e döner.
    private val captureTimeout = Runnable {
        if (captureState == CaptureState.CAPTURING) {
            Log.d(TAG, "Temiz kare gelmedi (statik ekran); IDLE'e dönülüyor")
            overlayManager.setVisible(true)
            captureState = CaptureState.IDLE
        }
    }

    // Son işlemenin yapıldığı an (throttle için)
    private var lastRun = 0L

    // Son karenin işlenmesinin bittiği an; PERF loglarında kareler arası bekleme
    // ve dönüşüm süresi ölçmek için kullanılır.
    private var lastFrameEnd = 0L

    // Geri besleme döngüsünü kesmek için: ekrana bastığımız çeviri metinleri.
    // MediaProjection overlay'i de yakaladığı için aynı metni sonraki karede OCR
    // tekrar okur ve sonsuz çeviri döngüsüne girer. Okunan originalText bu kümede
    // varsa o entity ele alınır, çevrilmez.
    //
    // Bu çözümün sınırları:
    //  - Sadece birebir aynı metni yakalar; ekran kaydığında (kaydırma vb.) eski
    //    çeviriler kalabilir ve içerik değişiminde overlay tazelenmeyebilir.
    //  - Küme sınırsız büyüyebilir, bu yüzden MAX_SHOWN_ENTRIES aşılırsa komple temizlenir
    //    (temizlik sonrası ilk karede döngü kısa süre geri gelebilir).
    // TODO (daha sağlam çözüm): Yakalamadan önce overlay view'ı kısa süre INVISIBLE
    // yapıp kare alındıktan sonra geri açmak. Bu sayede OCR kendi yazısını hiç görmez.
    private val shownTranslations = mutableSetOf<String>()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val projectionCallback = object : MediaProjection.Callback() {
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

        // Intent'ten gelen dilleri oku (yoksa İngilizce -> Türkçe)
        val sourceLang = intent?.getStringExtra(EXTRA_SOURCE_LANGUAGE)
            ?: TranslateLanguage.ENGLISH
        val targetLang = intent?.getStringExtra(EXTRA_TARGET_LANGUAGE)
            ?: TranslateLanguage.TURKISH

        // OCR yöneticisini hazırla ve kaynak alfabeye göre doğru recognizer'ı seç
        // (Korece -> Kore, Japonca -> Japonca, aksi halde Latin)
        ocrManager = OcrManager()
        ocrManager.setLanguage(sourceLang)

        // Overlay çizim yöneticisini hazırla (applicationContext ile, sızıntı olmasın)
        overlayManager = OverlayManager(applicationContext)

        // Çeviri yöneticisini aynı yönle kur
        translationManager = TranslationManager(sourceLang, targetLang)

        // Çeviri modelini arka planda indir; hazır olana kadar çevrilemez.
        setStatus("Çeviri modeli indiriliyor...")
        scope.launch {
            runCatching { translationManager.downloadModelIfNeeded() }
                .onSuccess { setStatus("Hazır") }
                .onFailure { e ->
                    Log.e(TAG, "Çeviri modeli indirilemedi", e)
                    setStatus("Model indirilemedi", isError = true)
                }
        }

        // Yakalama başarıyla kuruldu; UI'a haber ver
        _isRunning.value = true

        startScreenCapture()

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseCaptureResources()
        mediaProjection?.let { projection ->
            projection.unregisterCallback(projectionCallback)
            projection.stop()
        }
        mediaProjection = null

        // Coroutine kapsamını ve OCR/çeviri/overlay kaynaklarını serbest bırak
        scope.cancel()
        // Durum makinesi zamanlayıcılarını iptal et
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

        // Servis durdu; UI'ı bilgilendir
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
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val densityDpi = metrics.densityDpi

        val reader = ImageReader.newInstance(
            width,
            height,
            PixelFormat.RGBA_8888,
            2
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener

                // Durum makinesi: gizleme/OCR sürüyorsa kareyi at (overlay titremesini
                // ve üst üste OCR'ı önler).
                when (captureState) {
                    CaptureState.HIDING, CaptureState.PROCESSING -> {
                        image.close()
                        return@setOnImageAvailableListener
                    }
                    CaptureState.CAPTURING -> {
                        // Gizleme sonrası gelen ilk temiz kareyi OCR'a ver.
                        mainHandler.removeCallbacks(captureTimeout)
                        captureState = CaptureState.PROCESSING
                        isProcessing = true
                        lastRun = SystemClock.elapsedRealtime()

                        val bitmap = image.toBitmapOrNull() ?: run {
                            captureState = CaptureState.IDLE
                            isProcessing = false
                            return@setOnImageAvailableListener
                        }
                        // Temiz kare: bunun önizlemesi yeni kıyas tabanı olacak.
                        processFrame(bitmap, buildPreview(bitmap))
                    }
                    CaptureState.IDLE -> {
                        // Throttle: çok erken bir kare ise boşver.
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastRun < FRAME_INTERVAL_MS) {
                            image.close()
                            return@setOnImageAvailableListener
                        }

                        val bitmap = image.toBitmapOrNull() ?: return@setOnImageAvailableListener

                        // Değişim algılama: overlay'i gizlemeden önce küçük gri
                        // tonlamalı önizlemeyle bir önceki kareyi kıyasla.
                        val preview = buildPreview(bitmap)
                        val changed = hasChanged(preview)

                        if (!changed) {
                            // Ekran değişmemiş; OCR çalıştırma, kareyi at.
                            bitmap.recycle()
                            return@setOnImageAvailableListener
                        }

                        // Değişiklik var: overlay'i gizle ve temiz kareyi bekle.
                        // Bu kare gizlemeden önce geldiği için atılır (OCR'a gitmez).
                        bitmap.recycle()
                        lastRun = now
                        overlayRects = emptyList()  // gizlenen kutular artık yok
                        overlayManager.setVisible(false)
                        captureState = CaptureState.HIDING
                        mainHandler.postDelayed(finishHiding, HIDE_DELAY_MS)
                    }
                }
            }, Handler(Looper.getMainLooper()))
        }

        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "OverlayTranslateScreenCapture",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            Handler(Looper.getMainLooper())
        )
    }

    /**
     * Temiz (overlaysiz) kare üzerinde OCR çalıştırır, sonuçları çevirir, çizer ve
     * loglar. İş bitiminde overlay'i geri açar ve durum makinesini IDLE'e alır.
     */
    private fun processFrame(bitmap: Bitmap, preview: ByteArray) {
        val frameStart = SystemClock.elapsedRealtime()
        val convertMs = frameStart - lastFrameEnd
        Log.d(
            "PERF",
            "Kare: ${bitmap.width}x${bitmap.height}, " +
                "kareler arası bekleme=${convertMs}ms"
        )

        // İş bitiminde durumu toparla: overlay'i geri aç, IDLE'e dön, tabanı güncelle.
        fun finishFrame(redraw: List<com.ihsantokatli.overlaytranslate.model.TextEntity>?) {
            if (redraw != null) {
                overlayManager.showTranslations(redraw)
                // Çizilen kutuları sakla; bir sonraki değişim kıyasında bu bölgeler
                // karşılaştırma dışı bırakılır.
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
                val ocrMs = SystemClock.elapsedRealtime() - frameStart
                Log.d("PERF", "OCR süresi=${ocrMs}ms, blok sayısı=${entities.size}")
                entities.forEach { entity ->
                    Log.d("OCR", "${entity.originalText} -> ${entity.boundingBox}")
                }

                // Geri besleme döngüsü için güvenlik ağı: daha önce ekrana bastığımız
                // çeviri metinlerini (kendimizin yazdığı) OCR tekrar okuyorsa ele.
                val fresh = entities.filter {
                    it.originalText.trim() !in shownTranslations
                }

                // Hiç taze metin yoksa overlay'i olduğu gibi geri aç (yeniden çizme).
                if (fresh.isEmpty()) {
                    bitmap.recycle()
                    finishFrame(null)
                    return@recognize
                }

                // Her taze entity'yi çevir, sonucu translatedText alanına yaz ve logla.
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

                    // Bastığımız çeviri metinlerini kümeye ekle ki sonraki
                    // karede OCR aynı metni okursa elelim.
                    translated.forEach { e ->
                        e.translatedText?.trim()?.let { shownTranslations.add(it) }
                    }
                    // Kümenin sınırsız büyümesini engelle.
                    if (shownTranslations.size > MAX_SHOWN_ENTRIES) {
                        shownTranslations.clear()
                    }

                    bitmap.recycle()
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
     * Image'i kapatıp Bitmap'e çevirir. Hata olursa null döner ve image'i kapatır.
     * PERF logunda dönüşüm süresi ölçülür.
     */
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
     * Kareyi küçük gri tonlamalı bir önizlemeye çevirir (değişim algılama için).
     * Boyut sabittir (PREVIEW_WIDTH x PREVIEW_HEIGHT); pikseller 0-255 arası gri
     * değer olarak byte dizisine yazılır.
     */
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
            // Luma ağırlıklı gri ton
            gray[i] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
        }
        return gray
    }

    /**
     * Yeni önizlemeyi bir öncekiyle kıyaslar. Overlay'in kapladığı kutular
     * (önizleme ölçeğine çevrilmiş) karşılaştırma dışında bırakılır; böylece
     * overlay'in kendisi "değişiklik" sayılmaz. Ortalama mutlak fark
     * CHANGE_THRESHOLD üzerindeyse true döner.
     */
    private fun hasChanged(preview: ByteArray): Boolean {
        val previous = lastPreview ?: return true // ilk kare: her zaman işlemeye değer

        // Overlay kutularını önizleme koordinatlarına çevir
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
        if (compared == 0) return false // sadece overlay bölgesi kaldı; değişiklik yok

        val avgDiff = totalDiff.toFloat() / compared
        Log.d(TAG, "Değişim ortalaması=$avgDiff (eşik=$CHANGE_THRESHOLD)")
        return avgDiff >= CHANGE_THRESHOLD
    }

    /**
     * Image'i Bitmap'e çevirir. ImageReader genelde satır dolgusu (row padding) içeren
     * buffer'lar döndürür; doğrudan copyPixelsFromBuffer kullanılırsa renkler kayar.
     * Bu yüzden önce dolgulu bir Bitmap oluşturulup sonra kırpılır.
     */
    private fun Image.toBitmap(): Bitmap {
        val plane = planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width

        // Satır dolgusunu da içerecek şekilde genişletilmiş bitmap
        val padded = Bitmap.createBitmap(
            width + rowPadding / pixelStride,
            height,
            Bitmap.Config.ARGB_8888
        )
        padded.copyPixelsFromBuffer(buffer)

        // Sadece gerçek görüntü alanını al (kırp)
        return Bitmap.createBitmap(padded, 0, 0, width, height).also {
            if (it !== padded) padded.recycle()
        }
    }

    private fun releaseCaptureResources() {
        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
    }
}
