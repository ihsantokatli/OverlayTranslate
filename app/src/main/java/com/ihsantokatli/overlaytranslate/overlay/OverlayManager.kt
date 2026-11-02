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
import android.view.Gravity
import android.view.View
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
 * Koordinatları ekran sınırlarına göre hesaplayan ve taşmaları engelleyen yardımcı sınıf.
 */
object OverlayBoundsCalculator {

    /**
     * Gelen Rect koordinatları ve ölçülen TextView boyutlarına göre ekran sınırlarını
     * aşmayan WindowManager konumunu (x, y) ve boyutlarını (width, height) hesaplar.
     *
     * @param box ML Kit OCR tarafından tespit edilen orijinal metin koordinatları
     * @param measuredWidth Metnin ekranda kaplayacağı ölçülen genişlik
     * @param measuredHeight Metnin ekranda kaplayacağı ölçülen yükseklik
     * @param screenWidth Cihazın ekran genişliği (piksel)
     * @param screenHeight Cihazın ekran yüksekliği (piksel)
     */
    fun calculateBounds(
        box: Rect,
        measuredWidth: Int,
        measuredHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): OverlayBounds {
        val boxWidth = box.right - box.left
        val boxHeight = box.bottom - box.top

        // Hedef boyutlar: orijinal metni tam kapatacak şekilde en az boundingBox boyutu,
        // ancak uzun çevirilerde metnin sığması için ölçülen boyut kadar olmalı.
        val targetWidth = maxOf(boxWidth, measuredWidth).coerceIn(1, screenWidth)
        val targetHeight = maxOf(boxHeight, measuredHeight).coerceIn(1, screenHeight)

        // 1. Yatay Konumlandırma (X)
        var x = box.left

        // Sağ kenardan taşmayı önle (x + targetWidth > screenWidth ise sola kaydır)
        if (x + targetWidth > screenWidth) {
            x = screenWidth - targetWidth
        }
        // Sol kenarın dışına taşmayı önle
        if (x < 0) {
            x = 0
        }

        // 2. Dikey Konumlandırma (Y)
        // Eğer metin dikeyde büyüdüyse orijinal kutu merkezine hizala
        var y = if (targetHeight > boxHeight) {
            box.top + (boxHeight - targetHeight) / 2
        } else {
            box.top
        }

        // Alt kenardan taşmayı önle (y + targetHeight > screenHeight ise yukarı kaydır)
        if (y + targetHeight > screenHeight) {
            y = screenHeight - targetHeight
        }
        // Üst kenarın dışına taşmayı önle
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
 * OverlayManager: Ekran üzerinde çeviri sonuçlarını WindowManager ve dinamik TextView
 * bileşenleriyle yöneten sınıf.
 *
 * Bilal'den akan Flow<List<TranslatedEntity>> akışını dinler; her yeni liste geldiğinde
 * eski TextView'ları günceller/temizler, 3. haftadaki OverlayStyle modeline göre biçimlendirir
 * ve WindowManager.LayoutParams (x, y) değerlerini ekran dışına taşmayacak şekilde atar.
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private val managerScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())

    // Ekranda aktif olan TextView listesi
    private val activeViews = mutableListOf<TextView>()

    // Canlı akışı (Flow) dinleyen Job
    private var observingJob: Job? = null

    // Servis durduğunda true olur; durduktan sonra gelen istekleri engeller
    @Volatile
    private var released = false

    // Ekran yoğunluğu (dp -> px hesaplamaları için)
    private val density: Float
        get() = context.resources.displayMetrics.density

    /**
     * Overlay (diğer uygulamaların üzerinde görüntüleme) izninin verilip verilmediğini kontrol eder.
     */
    fun canDrawOverlays(): Boolean {
        return Settings.canDrawOverlays(context)
    }

    /**
     * Bilal'den akan canlı Flow<List<TranslatedEntity>> akışını dinler.
     * Canlı akışta gelen her yeni listeyi WindowManager üzerindeki TextView'lara yansıtır.
     *
     * @param flow Çevrilmiş metin ve koordinat listesi akışı
     * @param scope Dinlemenin yapılacağı coroutine kapsamı (varsayılan: UI scope)
     * @return Başlatılan dinleme Job'ı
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
     * Yeni gelen TranslatedEntity listesini ekrandaki TextView bileşenlerine dönüştürür.
     * Eski View'lar yeniden kullanılır (recycle), fazlalıklar temizlenir, yeniler eklenir.
     * Bu sayede canlı akışta ekran titremesi (flicker) yaşanmaz ve stabil çalışır.
     *
     * @param list Çevrilmiş metinler ve koordinatları
     * @param customStyle İsteğe bağlı özel stil (verilmezse mevcut [style] kullanılır)
     */
    fun updateTranslations(
        list: List<TranslatedEntity>,
        customStyle: OverlayStyle? = null
    ) {
        if (customStyle != null) {
            this.style = customStyle
        }

        if (released || !canDrawOverlays()) {
            runOnMainThread { clearAllViews() }
            return
        }

        runOnMainThread {
            if (released) {
                clearAllViews()
                return@runOnMainThread
            }

            // Yalnızca geçerli metni ve koordinatı olan öğeleri al
            val validEntities = list.filter {
                val text = it.translatedText.ifBlank { it.text }
                text.isNotBlank() && (it.boundingBox != null || it.rect != null)
            }

            val screenWidth = getScreenWidth()
            val screenHeight = getScreenHeight()
            val targetCount = validEntities.size

            // 1. Fazla eski view'ları WindowManager'dan kaldır
            while (activeViews.size > targetCount) {
                val removedView = activeViews.removeAt(activeViews.size - 1)
                try {
                    windowManager.removeView(removedView)
                } catch (e: Exception) {
                    Log.w(TAG, "removeView hatası: ${e.message}")
                }
            }

            // 2. Mevcut view'ları güncelle veya yeni TextView'lar üret
            for (i in validEntities.indices) {
                val entity = validEntities[i]
                val box = entity.boundingBox ?: entity.rect ?: continue
                val text = entity.translatedText.ifBlank { entity.text }

                val textView: TextView
                val isNewView = i >= activeViews.size

                if (isNewView) {
                    textView = createOverlayTextView()
                    activeViews.add(textView)
                } else {
                    textView = activeViews[i]
                }

                // Metni ve 3. hafta OverlayStyle özelliklerini uygula
                textView.text = text
                applyOverlayStyle(textView, this.style, box.height())

                // Metnin ekranda kaplayacağı boyutu ölç (AT_MOST screenWidth)
                textView.measure(
                    View.MeasureSpec.makeMeasureSpec(screenWidth, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(screenHeight, View.MeasureSpec.AT_MOST)
                )

                // Ekran taşmasını engelleyen sınırları hesapla
                val bounds = OverlayBoundsCalculator.calculateBounds(
                    box = box,
                    measuredWidth = textView.measuredWidth,
                    measuredHeight = textView.measuredHeight,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight
                )

                val layoutParams = createLayoutParams(bounds)

                if (isNewView) {
                    try {
                        windowManager.addView(textView, layoutParams)
                    } catch (e: Exception) {
                        Log.e(TAG, "addView hatası: ${e.message}")
                    }
                } else {
                    try {
                        windowManager.updateViewLayout(textView, layoutParams)
                    } catch (e: Exception) {
                        Log.e(TAG, "updateViewLayout hatası: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Geriye dönük uyumluluk: TextEntity listesi alır ve TextView'lara dönüştürür.
     */
    fun showTranslations(list: List<TextEntity>, customStyle: OverlayStyle? = null) {
        updateTranslations(list.map { it.toTranslatedEntity() }, customStyle)
    }

    /**
     * Yeni bir şeffaf, dokunmayı geçiren TextView üretir.
     */
    private fun createOverlayTextView(): TextView {
        return TextView(context).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            isClickable = false
            isFocusable = false
        }
    }

    /**
     * 3. haftadaki OverlayStyle modeline göre TextView görünümünü ayarlar.
     * (Arka plan rengi, saydamlık, yazı boyutu ölçeği ve metin rengi)
     */
    private fun applyOverlayStyle(
        textView: TextView,
        style: OverlayStyle,
        boxHeight: Int
    ) {
        // 1. Metin Rengi
        textView.setTextColor(style.textColor)

        // 2. Arka Plan Rengi ve Saydamlığı (Renk + Alpha birleşimi)
        val bgDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 6f * density
            setColor(style.getEffectiveBackgroundColor())
        }
        textView.background = bgDrawable

        // 3. Yazı Boyutu (Orijinal kutu yüksekliği ve effectiveTextScale'e göre)
        val baseTextSize = if (boxHeight > 0) {
            (boxHeight * 0.65f / density).coerceIn(12f, 26f)
        } else {
            14f
        }
        val effectiveSize = (baseTextSize * style.effectiveTextScale).coerceIn(10f, 42f)
        textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, effectiveSize)

        // 4. Dolgu (Padding)
        val padH = (6 * density).toInt()
        val padV = (3 * density).toInt()
        textView.setPadding(padH, padV, padH, padV)

        // 5. Okunabilirlik için gölge efekti
        textView.setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }

    /**
     * WindowManager için dokunmayı alttaki uygulamaya geçiren LayoutParams üretir.
     */
    private fun createLayoutParams(bounds: OverlayBounds): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            bounds.width,
            bounds.height,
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
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bounds.x
            y = bounds.y
        }

        // Android 11+ inset kaymalarını engeller
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.fitInsetsTypes = 0
        }
        // Çentikli ekranlarda tam ekran uyumu
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        return params
    }

    /**
     * Overlay görünüm stilini dinamik olarak günceller ve mevcut TextView'lara uygular.
     */
    fun updateStyle(newStyle: OverlayStyle) {
        this.style = newStyle
        runOnMainThread {
            activeViews.forEach { view ->
                applyOverlayStyle(view, newStyle, view.height)
            }
        }
    }

    /**
     * Overlay'i geçici olarak gizler veya gösterir.
     */
    fun setVisible(visible: Boolean) {
        if (released) return
        runOnMainThread {
            val vis = if (visible) View.VISIBLE else View.INVISIBLE
            activeViews.forEach { view ->
                if (view.visibility != vis) {
                    view.visibility = vis
                }
            }
        }
    }

    /**
     * Ekranda aktif olan tüm overlay TextView bileşenlerini kaldırır ve dinlemeyi durdurur.
     */
    fun hideOverlay() {
        released = true
        stopObserving()
        runOnMainThread {
            clearAllViews()
        }
    }

    /**
     * Tüm aktif View'ları WindowManager'dan temizler.
     */
    private fun clearAllViews() {
        val iterator = activeViews.iterator()
        while (iterator.hasNext()) {
            val view = iterator.next()
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                Log.w(TAG, "clearAllViews removeView hatası: ${e.message}")
            }
            iterator.remove()
        }
    }

    /**
     * Overlay görünümünün ekranda açık olup olmadığını döner.
     */
    fun isOverlayShowing(): Boolean {
        return activeViews.isNotEmpty()
    }

    private fun getScreenWidth(): Int {
        return context.resources.displayMetrics.widthPixels
    }

    private fun getScreenHeight(): Int {
        return context.resources.displayMetrics.heightPixels
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }
}

/**
 * Geriye dönük uyumluluk için korunan özel Canvas çizim görünümü.
 */
class TranslationOverlayView(
    context: Context,
    private var style: OverlayStyle = OverlayStyle()
) : View(context) {

    private var lastEntities: List<TextEntity> = emptyList()
    private var drawItems: List<DrawItem> = emptyList()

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
        color = style.getEffectiveBackgroundColor()
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = style.textColor
        typeface = Typeface.DEFAULT_BOLD
    }

    fun setStyle(newStyle: OverlayStyle) {
        this.style = newStyle
        boxPaint.color = newStyle.getEffectiveBackgroundColor()
        textPaint.color = newStyle.textColor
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

    fun setItems(list: List<TextEntity>, newStyle: OverlayStyle? = null) {
        if (newStyle != null) {
            this.style = newStyle
            boxPaint.color = newStyle.getEffectiveBackgroundColor()
            textPaint.color = newStyle.textColor
        }
        lastEntities = list

        val screenWidth = getScreenWidth()
        val screenHeight = getScreenHeight()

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

            var left = origBox.left.toFloat()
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

            var top = origBox.centerY() - boxHeight / 2f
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
