package com.ihsantokatli.overlaytranslate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.util.TypedValue
import android.view.DisplayCutout
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import com.ihsantokatli.overlaytranslate.model.TextEntity
import com.ihsantokatli.overlaytranslate.model.TranslatedEntity
import com.ihsantokatli.overlaytranslate.model.toTranslatedEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Overlay pencerelerinin ekran sınırları içinde hesaplanmış konumu ve boyutları.
 */
data class OverlayBounds(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
)

/**
 * Koordinatları ekran sınırlarına, çentik (notch) boşluklarına ve durum çubuğu
 * kaymalarına göre hesaplayan ve taşmaları engelleyen yardımcı sınıf.
 */
object OverlayBoundsCalculator {

    /**
     * Gelen Rect koordinatları ve ölçülen metin boyutlarına göre ekran sınırlarını
     * aşmayan konumu (x, y) ve boyutlarını (width, height) hesaplar.
     *
     * @param box ML Kit OCR tarafından tespit edilen orijinal metin koordinatları
     * @param measuredWidth Metnin ekranda kaplayacağı ölçülen genişlik
     * @param measuredHeight Metnin ekranda kaplayacağı ölçülen yükseklik
     * @param screenWidth Cihazın ekran genişliği (piksel)
     * @param screenHeight Cihazın ekran yüksekliği (piksel)
     * @param offsetX Durum çubuğu veya pencere konumu kaynaklı yatay ofset (piksel)
     * @param offsetY Durum çubuğu veya pencere konumu kaynaklı dikey ofset (piksel)
     */
    fun calculateBounds(
        box: Rect,
        measuredWidth: Int,
        measuredHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): OverlayBounds {
        val boxWidth = box.right - box.left
        val boxHeight = box.bottom - box.top

        val targetWidth = maxOf(boxWidth, measuredWidth).coerceIn(1, screenWidth)
        val targetHeight = maxOf(boxHeight, measuredHeight).coerceIn(1, screenHeight)

        // 1. Yatay Konumlandırma (X) - dinamik ofset düşülür
        var x = box.left - offsetX

        if (x + targetWidth > screenWidth) {
            x = screenWidth - targetWidth
        }
        if (x < 0) {
            x = 0
        }

        // 2. Dikey Konumlandırma (Y) - dinamik ofset düşülür
        val adjustedTop = box.top - offsetY
        var y = if (targetHeight > boxHeight) {
            adjustedTop + (boxHeight - targetHeight) / 2
        } else {
            adjustedTop
        }

        if (y + targetHeight > screenHeight) {
            y = screenHeight - targetHeight
        }
        if (y < 0) {
            y = 0
        }

        return OverlayBounds(
            x = x,
            y = y,
            width = targetWidth,
            height = targetHeight
        )
    }
}

/**
 * TranslationOverlayView: Çeviri kutularını, orijinal metnin koordinatları üzerine çizen
 * ve çentik (notch), tam ekran oyun ve durum çubuğu değişimlerini dinamik olarak telafi eden görünüm.
 */
class TranslationOverlayView(
    context: Context,
    private var style: OverlayStyle = OverlayStyle()
) : View(context) {

    private var lastEntities: List<TextEntity> = emptyList()
    private var lastSignature: List<String> = emptyList()
    private var drawItems: List<DrawItem> = emptyList()

    // Dinamik pencere konumu ve WindowInsets ofsetleri
    private var windowOffsetY: Int = 0
    private var windowOffsetX: Int = 0
    private var statusBarInsetTop: Int = 0
    private var displayCutoutTop: Int = 0

    private val SIZE_RATIO = 0.75f
    private val MIN_TEXT_SIZE = 16f
    private val MAX_TEXT_SIZE = 72f
    private val SHRINK_STEP = 0.9f

    private class DrawItem(
        val box: Rect,
        val textSize: Float,
        val textLeft: Float,
        val textTop: Float,
        val layout: StaticLayout
    )

    private val boxPaint = Paint().apply {
        style = Paint.Style.FILL
        color = this@TranslationOverlayView.style.getEffectiveBackgroundColor()
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = this@TranslationOverlayView.style.textColor
        typeface = Typeface.DEFAULT_BOLD
    }

    fun setStyle(newStyle: OverlayStyle) {
        this.style = newStyle
        boxPaint.color = newStyle.getEffectiveBackgroundColor()
        textPaint.color = newStyle.textColor
        lastSignature = emptyList()
        if (lastEntities.isNotEmpty()) {
            setItems(lastEntities)
        } else {
            invalidate()
        }
    }

    private fun getScreenWidth(): Int {
        return if (width > 0) width else context.resources.displayMetrics.widthPixels
    }

    private fun getScreenHeight(): Int {
        return if (height > 0) height else context.resources.displayMetrics.heightPixels
    }

    /**
     * Sistem pencere boşlukları (WindowInsets) değiştiğinde (örn. tam ekran oyuna girilip
     * durum çubuğu gizlendiğinde veya çentik boşluğu değiştiğinde) tetiklenir.
     */
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val statusBarInsets = insets.getInsets(WindowInsets.Type.statusBars())
            statusBarInsetTop = statusBarInsets.top
            val cutout: DisplayCutout? = insets.displayCutout
            displayCutoutTop = cutout?.safeInsetTop ?: 0
        } else {
            @Suppress("DEPRECATION")
            statusBarInsetTop = insets.systemWindowInsetTop
        }

        updateWindowOffsets()

        // İnset değişimi koordinatları etkilediği için görünümü yeniden hesapla
        if (lastEntities.isNotEmpty()) {
            lastSignature = emptyList()
            setItems(lastEntities)
        }
        return super.onApplyWindowInsets(insets)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateWindowOffsets()
        if ((w != oldw || h != oldh) && w > 0 && h > 0) {
            lastSignature = emptyList()
            if (lastEntities.isNotEmpty()) {
                setItems(lastEntities)
            }
        }
    }

    /**
     * Görünümün ekrandaki gerçek piksel konumunu (0,0'dan farkını) dinamik olarak ölçer.
     * Bu sayede durum çubuğu altında başlayan pencerelerde tüm koordinatlar otomatik olarak eşitlenir.
     */
    private fun updateWindowOffsets() {
        val location = IntArray(2)
        getLocationOnScreen(location)
        windowOffsetX = location[0]
        windowOffsetY = location[1]
    }

    /**
     * Toplam dikey ofset: Görünümün ekran ofseti veya durum çubuğu / çentik ofseti.
     */
    private fun getEffectiveOffsetY(): Int {
        // Eğer pencere zaten (0,0)'dan başlıyorsa ofset 0'dır.
        // Eğer pencere durum çubuğu altına yerleştiyse windowOffsetY > 0 olur ve bu ofset çıkarılır.
        return windowOffsetY
    }

    private fun getEffectiveOffsetX(): Int {
        return windowOffsetX
    }

    /**
     * Çizilecek listeyi günceller, metinlerin çentikli ekranlarda veya tam ekranda
     * kaymasını engelleyecek şekilde konumlandırır.
     */
    fun setItems(list: List<TextEntity>, newStyle: OverlayStyle? = null) {
        if (newStyle != null) {
            this.style = newStyle
            boxPaint.color = newStyle.getEffectiveBackgroundColor()
            textPaint.color = newStyle.textColor
        }
        lastEntities = list

        val signature = list.map { e ->
            val b = e.boundingBox
            "${e.translatedText ?: ""}|${b?.left ?: 0},${b?.top ?: 0},${b?.right ?: 0},${b?.bottom ?: 0}"
        }
        if (signature == lastSignature && drawItems.isNotEmpty()) {
            return
        }
        lastSignature = signature

        val screenWidth = getScreenWidth()
        val screenHeight = getScreenHeight()
        val offsetY = getEffectiveOffsetY()
        val offsetX = getEffectiveOffsetX()

        drawItems = list.mapNotNull { entity ->
            val origBox = entity.boundingBox ?: return@mapNotNull null
            val text = entity.translatedText
            if (text.isNullOrBlank()) return@mapNotNull null

            val scale = style.effectiveTextScale.coerceIn(0.1f, 5.0f)
            val minTextSize = MIN_TEXT_SIZE * scale
            val maxTextSize = MAX_TEXT_SIZE * scale

            var textSize = (origBox.height() * SIZE_RATIO * scale).coerceIn(minTextSize, maxTextSize)

            var padX: Float
            var padY: Float
            val layout: StaticLayout
            while (true) {
                padX = textSize * 0.2f
                padY = textSize * 0.15f
                textPaint.textSize = textSize
                textPaint.setShadowLayer(textSize / 8f, 0f, 0f, Color.BLACK)
                val maxAllowedWidth = (screenWidth - 2 * padX).toInt().coerceAtLeast(1)
                val contentWidth = (origBox.width() - 2 * padX).toInt().coerceIn(1, maxAllowedWidth)

                val candidate = StaticLayout.Builder
                    .obtain(text, 0, text.length, textPaint, contentWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false)
                    .build()
                if (candidate.height + 2 * padY <= origBox.height() || textSize <= minTextSize) {
                    layout = candidate
                    break
                }
                textSize = (textSize * SHRINK_STEP).coerceAtLeast(minTextSize)
            }

            val boxWidth = maxOf(origBox.width().toFloat(), (layout.width + 2 * padX)).coerceIn(1f, screenWidth.toFloat())
            val boxHeight = maxOf(origBox.height().toFloat(), (layout.height + 2 * padY)).coerceIn(1f, screenHeight.toFloat())

            // Dinamik ofset düzeltmesi: pencere konumuna göre OCR koordinatlarını hizala
            var left = (origBox.left - offsetX).toFloat()
            var right = left + boxWidth
            if (right > screenWidth) {
                val overflowX = right - screenWidth
                left -= overflowX
                right -= overflowX
            }
            if (left < 0f) {
                left = 0f
                right = minOf(boxWidth, screenWidth.toFloat())
            }

            var top = (origBox.centerY() - offsetY) - boxHeight / 2f
            var bottom = top + boxHeight
            if (bottom > screenHeight) {
                val overflowY = bottom - screenHeight
                top -= overflowY
                bottom -= overflowY
            }
            if (top < 0f) {
                top = 0f
                bottom = minOf(boxHeight, screenHeight.toFloat())
            }

            val drawBox = Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())
            val rawTextLeft = drawBox.left + (drawBox.width() - layout.width) / 2f
            val rawTextTop = drawBox.top + (drawBox.height() - layout.height) / 2f
            val textLeft = rawTextLeft.coerceIn(0f, maxOf(0f, (screenWidth - layout.width).toFloat()))
            val textTop = rawTextTop.coerceIn(0f, maxOf(0f, (screenHeight - layout.height).toFloat()))

            DrawItem(drawBox, textSize, textLeft, textTop, layout)
        }
        invalidate()
    }

    /** Ekranda çizilen kutuların gerçek sınırları (değişim algılamada hariç tutulur). */
    fun drawnBounds(): List<Rect> = drawItems.map { Rect(it.box) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawItems.forEach { item ->
            textPaint.textSize = item.textSize
            textPaint.setShadowLayer(item.textSize / 8f, 0f, 0f, Color.BLACK)
            canvas.drawRect(item.box, boxPaint)
            canvas.save()
            canvas.translate(item.textLeft, item.textTop)
            item.layout.draw(canvas)
            canvas.restore()
        }
    }
}

/**
 * OverlayManager: Ekranın üzerine çeviri sonuçlarını çizen WindowManager yöneticisi.
 *
 * - Çentikli (notch), tam ekran oyun ve durum çubuğu değişimlerini WindowInsets ile dinamik telafi eder.
 * - SYSTEM_ALERT_WINDOW izni uygulama çalışırken kapatılırsa çökmeyi önleyen güvenli kontrole sahiptir.
 * - Bilal'den akan Flow<List<TranslatedEntity>> akışını dinleyebilir.
 *
 * @param context Uygulama veya servis context'i
 * @param style Dışarıdan verilebilen görünüm ayarları (varsayılan: [OverlayStyle])
 */
class OverlayManager(
    private val context: Context,
    var style: OverlayStyle = OverlayStyle()
) {

    companion object {
        private const val TAG = "OverlayManager"
    }

    private val windowManager: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var overlayView: TranslationOverlayView? = null
    private val managerScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var observingJob: Job? = null

    // İzin iptal edildiğinde servise haber veren güvenli geri arama (callback)
    var onPermissionRevoked: (() -> Unit)? = null

    @Volatile
    private var released = false

    /**
     * Overlay izninin verilip verilmediğini güvenli şekilde kontrol eder.
     */
    fun canDrawOverlays(): Boolean {
        return try {
            Settings.canDrawOverlays(context)
        } catch (e: Exception) {
            Log.e(TAG, "canDrawOverlays kontrolü başarısız", e)
            false
        }
    }

    /**
     * İzin durumunu kontrol eder. İzin kapatılmışsa overlay'i temizler,
     * çökmeyi engeller ve onPermissionRevoked callback'ini tetikler.
     */
    private fun verifyPermissionOrCleanup(): Boolean {
        if (!canDrawOverlays()) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW izni kapalı! Güvenli temizleme yapılıyor.")
            safeRemoveView()
            onPermissionRevoked?.invoke()
            return false
        }
        return true
    }

    /**
     * Bilal'den akan canlı Flow<List<TranslatedEntity>> akışını dinler.
     */
    fun observeTranslations(
        flow: Flow<List<TranslatedEntity>>,
        scope: CoroutineScope = managerScope
    ): Job {
        observingJob?.cancel()
        val job = scope.launch(Dispatchers.Main.immediate) {
            flow.collect { entities ->
                updateTranslations(entities)
            }
        }
        observingJob = job
        return job
    }

    /**
     * Flow<List<TextEntity>> türündeki akışlar için aşırı yükleme (overload).
     */
    @JvmName("observeTextEntities")
    fun observeTranslations(
        flow: Flow<List<TextEntity>>,
        scope: CoroutineScope = managerScope
    ): Job {
        return observeTranslations(
            flow.map { list -> list.map { it.toTranslatedEntity() } },
            scope
        )
    }

    /**
     * Dinlemeyi durdurur.
     */
    fun stopObserving() {
        observingJob?.cancel()
        observingJob = null
    }

    /**
     * TranslatedEntity listesini alarak ekrandaki overlay'i günceller.
     */
    fun updateTranslations(
        list: List<TranslatedEntity>,
        customStyle: OverlayStyle? = null
    ) {
        val textEntities = list.map { it.toTextEntity() }
        showTranslations(textEntities, customStyle)
    }

    /**
     * Overlay görünüm stilini dinamik olarak günceller.
     */
    fun updateStyle(newStyle: OverlayStyle) {
        this.style = newStyle
        val existing = overlayView ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            existing.setStyle(newStyle)
        } else {
            existing.post { existing.setStyle(newStyle) }
        }
    }

    /**
     * Çeviri listesini ekranın üzerine çizer.
     * İzin kapatılmışsa çökmeyi önleyen güvenli mekanizma içerir.
     */
    fun showTranslations(list: List<TextEntity>, customStyle: OverlayStyle? = null) {
        if (customStyle != null) {
            this.style = customStyle
        }

        if (released) {
            return
        }

        // Güvenlik Kontrolü: İzin kaldırılmışsa çökmeyi engelle ve temizle
        if (!verifyPermissionOrCleanup()) {
            return
        }

        val existing = overlayView
        if (existing != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                existing.setItems(list, this.style)
            } else {
                existing.post { existing.setItems(list, this.style) }
            }
            return
        }

        // Dokunmayı arkaya geçiren, tüm ekran tipleriyle (çentik, tam ekran oyun) uyumlu LayoutParams
        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )

        // Android 11+ inset kaymalarını engelle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            layoutParams.fitInsetsTypes = 0
            layoutParams.fitInsetsSides = 0
            layoutParams.fitInsetsIgnoringVisibility = true
        }

        // Çentikli (notch/punch-hole) ekranlarda çevirilerin çentik alanına da taşabilmesi için
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutParams.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val view = TranslationOverlayView(context, this.style)
        view.setItems(list)

        try {
            windowManager.addView(view, layoutParams)
            overlayView = view
        } catch (e: WindowManager.BadTokenException) {
            Log.e(TAG, "BadTokenException: Pencere token'ı geçersiz veya izin kaybedildi.", e)
            overlayView = null
            onPermissionRevoked?.invoke()
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException: SYSTEM_ALERT_WINDOW izni eksik/kapatılmış.", e)
            overlayView = null
            onPermissionRevoked?.invoke()
        } catch (e: Exception) {
            Log.e(TAG, "Overlay penceresi eklenirken beklenmeyen hata", e)
            overlayView = null
        }
    }

    /**
     * Overlay'i geçici olarak gizler veya gösterir.
     */
    fun setVisible(visible: Boolean) {
        if (released) {
            return
        }
        val view = overlayView ?: return
        val newVisibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (Looper.myLooper() == Looper.getMainLooper()) {
            view.visibility = newVisibility
        } else {
            view.post { view.visibility = newVisibility }
        }
    }

    /**
     * Ekranda görünen çeviri kutularını kaldırır, ancak yöneticiyi kapatmaz.
     */
    fun clear() {
        if (released) return
        safeRemoveView()
    }

    /**
     * Ekranda aktif olan overlay görünümünü kaldırır.
     */
    fun hideOverlay() {
        released = true
        stopObserving()
        safeRemoveView()
    }

    private fun safeRemoveView() {
        val view = overlayView ?: return
        try {
            windowManager.removeView(view)
        } catch (e: Exception) {
            Log.w(TAG, "safeRemoveView sırasında hata yok sayıldı", e)
        } finally {
            overlayView = null
        }
    }

    /**
     * Ekranda gerçekten çizilen kutuların sınırları.
     */
    fun drawnBounds(): List<Rect> {
        return overlayView?.drawnBounds() ?: emptyList()
    }

    /**
     * Overlay görünümünün ekranda açık olup olmadığını döner.
     */
    fun isOverlayShowing(): Boolean {
        return overlayView != null
    }

    /**
     * Overlay görünümü gerçekten görünür durumda mı?
     */
    fun isVisible(): Boolean {
        return overlayView?.visibility == View.VISIBLE
    }
}
