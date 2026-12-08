package com.ihsantokatli.overlaytranslate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.view.View
import android.view.WindowManager
import com.ihsantokatli.overlaytranslate.model.TextEntity

/**
 * Çeviri kutularını, orijinal metnin boundingBox koordinatları üzerine çizen görünüm.
 * Görünüm ayarları (yazı ölçeği, arka plan rengi, saydamlık vb.) [OverlayStyle] üzerinden dinamik olarak verilebilir.
 * Ekran sınırlarını aşan kutular ve metinler görünür alan içinde tutulur.
 */
class TranslationOverlayView(
    context: Context,
    private var style: OverlayStyle = OverlayStyle()
) : View(context) {

    // Son iletilen entity listesi (view boyutu değiştiğinde veya stil güncellendiğinde yeniden hesaplama için)
    private var lastEntities: List<TextEntity> = emptyList()

    // Son çizilen içeriğin imzası. Metin ve kutular değişmediyse StaticLayout'lar
    // yeniden kurulmaz; statik ekranda her karede onlarca layout hesaplanmaz.
    private var lastSignature: List<String> = emptyList()

    // Çizilecek hazır öğeler. StaticLayout setItems'ta bir kez hesaplanır;
    // onDraw'da yeniden kurulmaz (her karede tekrar hesap pahalıydı).
    private var drawItems: List<DrawItem> = emptyList()

    // --- Metin boyutu/hizalama ayarları (kolayca değiştirilebilir) ---
    // Yazı boyutunun orijinal kutu yüksekliğine oranı. Kaynak yazıya yakın görünmesi
    // için 0.75; küçük/garanti çıkarsa artırılabilir.
    private val SIZE_RATIO = 0.75f
    // Yazı boyutu alt/üst sınırları (piksel, ekran çözünürlüğüne göre).
    private val MIN_TEXT_SIZE = 16f
    private val MAX_TEXT_SIZE = 72f
    // Satırlar kutuya sığmazsa fontu bu adımla kademeli küçült.
    private val SHRINK_STEP = 0.9f

    // Tek bir çeviri kutusu: çizilecek koyu dikdörtgen + hazır metin düzeni.
    // box, orijinal boundingBox'tan farklı olabilir: uzun çeviride kutu dikey
    // olarak büyütülür ki metin koyu kutunun dışına taşmasın.
    private class DrawItem(
        val box: Rect,
        val textSize: Float,
        val textLeft: Float,
        val textTop: Float,
        val layout: StaticLayout
    )

    // Metnin arkasındaki yarı opak koyu kutu boyası
    private val boxPaint = Paint().apply {
        style = Paint.Style.FILL
        // `apply` bloğunda `style` Paint'in kendi alanına çözümlenir; view'ın
        // stilini açıkça belirtmek gerekir.
        color = this@TranslationOverlayView.style.getEffectiveBackgroundColor()
    }

    // Çeviri metnini çizen boya. Okunabilirlik için koyu gölge katmanı eklenir
    // (koyu zemin üzerinde kenarlıklı/outline efekti verir).
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = this@TranslationOverlayView.style.textColor
        typeface = Typeface.DEFAULT_BOLD
    }

    /**
     * Overlay stilini günceller ve görünümü yeniden hesaplayıp çizer.
     */
    fun setStyle(newStyle: OverlayStyle) {
        this.style = newStyle
        boxPaint.color = newStyle.getEffectiveBackgroundColor()
        textPaint.color = newStyle.textColor
        // Yazı ölçeği değişmiş olabilir; imzayı geçersiz kılıp yeniden hesapla.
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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Teşhis: overlay penceresi gerçekten (0,0)'dan başlıyor mu? İnset
        // uygulanırsa konum (0, durum çubuğu) gibi çıkar ve tüm çizim kayar.
        val location = IntArray(2)
        getLocationOnScreen(location)
        Log.d(
            "Overlay",
            "Görünüm ${w}x$h, ekran konumu=(${location[0]}, ${location[1]})"
        )
        if ((w != oldw || h != oldh) && w > 0 && h > 0) {
            // Ekran boyutu değişti; kutu konumları yeniden hesaplanmalı.
            lastSignature = emptyList()
            if (lastEntities.isNotEmpty()) {
                setItems(lastEntities)
            }
        }
    }

    /** Çizilecek listeyi günceller, StaticLayout'ları bir kez hesaplar ve yeniden çizer. */
    fun setItems(list: List<TextEntity>, newStyle: OverlayStyle? = null) {        if (newStyle != null) {
            this.style = newStyle
            boxPaint.color = newStyle.getEffectiveBackgroundColor()
            textPaint.color = newStyle.textColor
        }
        lastEntities = list

        // İçerik aynıysa (statik ekran) yeniden çizim yapma. Stil değiştiyse
        // yazı ölçeği/rengi değişebileceği için her zaman yeniden hesaplanır.
        val signature = list.map {
            "${it.originalText}|${it.translatedText}|${it.boundingBox}"
        }
        if (newStyle == null && signature == lastSignature) return
        lastSignature = signature

        val screenWidth = getScreenWidth()
        val screenHeight = getScreenHeight()

        drawItems = list.mapNotNull { entity ->
            val origBox = entity.boundingBox ?: return@mapNotNull null
            val text = entity.translatedText
            if (text.isNullOrBlank()) return@mapNotNull null

            // 1. Başlangıç yazı boyutu: orijinal kutu yüksekliğinin SIZE_RATIO'si
            //    ve dışarıdan verilen yazı ölçeği (textScale / fontScale) uygulanır.
            val scale = style.effectiveTextScale.coerceIn(0.1f, 5.0f)
            val minTextSize = MIN_TEXT_SIZE * scale
            val maxTextSize = MAX_TEXT_SIZE * scale

            var textSize = (origBox.height() * SIZE_RATIO * scale)
                .coerceIn(minTextSize, maxTextSize)

            // 2. Metni kutu içi dolguyla yerleştir; satırlar orijinal kutuya
            //    sığmazsa (uzun çeviri) fontu SHRINK_STEP ile kademeli küçült.
            var padX = 0f
            var padY = 0f
            val layout: StaticLayout
            while (true) {
                padX = textSize * 0.2f
                padY = textSize * 0.15f
                textPaint.textSize = textSize
                textPaint.setShadowLayer(textSize / 8f, 0f, 0f, Color.BLACK)
                // Ekran sınırlarına sığması için içerik genişliğini ekran genişliğinden fazla yapma
                val maxAllowedWidth = (screenWidth - 2 * padX).toInt().coerceAtLeast(1)
                val contentWidth = (origBox.width() - 2 * padX).toInt().coerceIn(1, maxAllowedWidth)

                val candidate = StaticLayout.Builder
                    .obtain(text, 0, text.length, textPaint, contentWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false)
                    .build()
                if (candidate.height + 2 * padY <= origBox.height() ||
                    textSize <= minTextSize
                ) {
                    layout = candidate
                    break
                }
                textSize = (textSize * SHRINK_STEP).coerceAtLeast(minTextSize)
            }

            // 3. Çizilecek koyu kutu boyutları:
            //    - Genişlik en az orijinal kutu veya metin genişliği kadar
            //    - Yükseklik metin sığmıyorsa dikey olarak büyür
            val boxWidth = maxOf(origBox.width().toFloat(), (layout.width + 2 * padX)).coerceIn(1f, screenWidth.toFloat())
            val boxHeight = maxOf(origBox.height().toFloat(), (layout.height + 2 * padY)).coerceIn(1f, screenHeight.toFloat())

            // 4. Konumlandırma ve Ekran Sınırlarına Sığdırma (Sağ ve Alt kenar taşmalarını önleme)
            var left = origBox.left.toFloat()
            var right = left + boxWidth

            // Sağ kenarı aşıyorsa kutuyu sola kaydırarak ekran içinde tut
            if (right > screenWidth) {
                val overflowX = right - screenWidth
                left -= overflowX
                right -= overflowX
            }
            // Sol kenarın dışına çıkmamasını garanti et
            if (left < 0f) {
                left = 0f
                right = minOf(boxWidth, screenWidth.toFloat())
            }

            // Dikey merkezleme ve kutu yüksekliği
            var top = origBox.centerY() - boxHeight / 2f
            var bottom = top + boxHeight

            // Alt kenarı aşıyorsa kutuyu yukarı kaydırarak ekran içinde tut
            if (bottom > screenHeight) {
                val overflowY = bottom - screenHeight
                top -= overflowY
                bottom -= overflowY
            }
            // Üst kenarın dışına çıkmamasını garanti et
            if (top < 0f) {
                top = 0f
                bottom = minOf(boxHeight, screenHeight.toFloat())
            }

            val drawBox = Rect(
                left.toInt(),
                top.toInt(),
                right.toInt(),
                bottom.toInt()
            )

            // 5. Metin, çizilen kutu içinde yatay ve dikey ortalanır.
            //    Dikeyde em kutusu (ascent+descent) değil, gerçek glif (mürekkep)
            //    sınırları ortalanır. StaticLayout yüksekliği ascent/descent payını
            //    da kapsadığı için yalnızca onu ortalayınca metin, orijinal OCR
            //    kutusuna göre birkaç piksel aşağıda kalıyordu.
            val inkBounds = Rect()
            var inkTop = Float.MAX_VALUE
            var inkBottom = -Float.MAX_VALUE
            for (line in 0 until layout.lineCount) {
                val lineStart = layout.getLineStart(line)
                val lineEnd = layout.getLineVisibleEnd(line)
                if (lineEnd <= lineStart) continue
                val lineText = text.substring(lineStart, lineEnd)
                if (lineText.isBlank()) continue
                textPaint.getTextBounds(lineText, 0, lineText.length, inkBounds)
                val baseline = layout.getLineBaseline(line).toFloat()
                inkTop = minOf(inkTop, baseline + inkBounds.top)
                inkBottom = maxOf(inkBottom, baseline + inkBounds.bottom)
            }

            val rawTextLeft = drawBox.left + (drawBox.width() - layout.width) / 2f
            val rawTextTop = if (inkBottom > inkTop) {
                // Mürekkep yüksekliğini kutuya ortala, sonra layout'u bu ofsete taşı.
                drawBox.top + (drawBox.height() - (inkBottom - inkTop)) / 2f - inkTop
            } else {
                // Ölçüm yapılamadıysa em kutusuna göre ortala.
                drawBox.top + (drawBox.height() - layout.height) / 2f
            }

            val textLeft = rawTextLeft.coerceIn(
                0f,
                maxOf(0f, (screenWidth - layout.width).toFloat())
            )
            val textTop = rawTextTop.coerceIn(
                0f,
                maxOf(0f, (screenHeight - layout.height).toFloat())
            )

            DrawItem(drawBox, textSize, textLeft, textTop, layout)
        }
        invalidate()
    }

    /** Ekranda çizilen kutuların gerçek sınırları (değişim algılamada hariç tutulur). */
    fun drawnBounds(): List<Rect> = drawItems.map { Rect(it.box) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Sadece önceden hesaplanmış öğeleri çiz (yeni StaticLayout kurulmaz).
        drawItems.forEach { item ->
            // Tüm StaticLayout'lar aynı textPaint'i paylaşır; her öğe kendi
            // boyutuyla çizilmeli, aksi halde hepsi son ayarı kullanır.
            textPaint.textSize = item.textSize
            textPaint.setShadowLayer(item.textSize / 8f, 0f, 0f, Color.BLACK)

            // 1. Metnin arkasındaki yarı opak koyu dikdörtgen
            canvas.drawRect(item.box, boxPaint)

            // 2. Metni kutu içine kaydırıp çiz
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
 * @param context Uygulama veya servis context'i
 * @param style Dışarıdan verilebilen görünüm ayarları (varsayılan: [OverlayStyle])
 */
class OverlayManager(
    private val context: Context,
    var style: OverlayStyle = OverlayStyle()
) {

    // WindowManager servisi
    private val windowManager: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    // Ekranda çizilen aktif görünüm referansı
    private var overlayView: TranslationOverlayView? = null

    // Servis durduğunda true olur. Durdurma anında hâlâ çalışan bir coroutine geç de
    // olsa `showTranslations` çağırırsa view yeniden eklenir ve yazılar ekranda kalır;
    // bu bayrak o geç gelen istekleri yok sayar.
    @Volatile
    private var released = false

    /**
     * Overlay görünüm stilini dinamik olarak günceller.
     */
    fun updateStyle(newStyle: OverlayStyle) {
        this.style = newStyle
        val existing = overlayView
        if (existing != null) {
            existing.post { existing.setStyle(newStyle) }
        }
    }

    /**
     * Overlay (diğer uygulamaların üzerinde görüntüleme) izninin verilip verilmediğini kontrol eder.
     */
    fun canDrawOverlays(): Boolean {
        return Settings.canDrawOverlays(context)
    }

    /**
     * Çeviri listesini ekranın üzerine çizer. View yoksa WindowManager'a ekler,
     * varsa mevcut view'ı günceller. Her zaman UI thread'inde çalışır.
     *
     * @param list Çizilecek çeviri sonuçları (boundingBox + translatedText)
     * @param customStyle Opsiyonel olarak özel görünüm ayarı
     */
    fun showTranslations(list: List<TextEntity>, customStyle: OverlayStyle? = null) {
        if (customStyle != null) {
            this.style = customStyle
        }

        // Servis durmuşsa çizim yapılmaz (geç gelen çeviri sonucu ekrana geri
        // eklenmesin; aksi halde "Durdur"a basılınca metinler ekranda kalır).
        if (released) {
            return
        }
        // İzin yoksa çizim yapılmaz (Adım 6'da izin istenecek)
        if (!canDrawOverlays()) {
            return
        }

        val existing = overlayView
        if (existing != null) {
            // Ana thread'deysek doğrudan güncelle; böylece çizilen kutular
            // (drawnBounds) servis tarafından hemen okunabilir.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                existing.setItems(list, this.style)
            } else {
                existing.post { existing.setItems(list, this.style) }
            }
            return
        }

        // Tam ekran, dokunmayı alttaki uygulamaya geçiren pencere parametreleri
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

        // Android 11+ overlay pencerelerine sistem çubuğu insetleri uygular; pencere
        // durum çubuğu kadar aşağıya kayar ve OCR koordinatları ekranla hizasız kalır
        // (çizim sabit olarak ~durum çubuğu yüksekliği kadar aşağıda görünür).
        // Insetleri kapatıp pencerenin tüm ekranı kaplamasını garantiliyoruz.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            layoutParams.fitInsetsTypes = 0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutParams.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val view = TranslationOverlayView(context, this.style)
        view.setItems(list)

        try {
            windowManager.addView(view, layoutParams)
            overlayView = view
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Overlay'i geçici olarak gizler veya gösterir. View'ı kaldırıp eklemek yerine
     * sadece `visibility` değiştirilir; böylece titreme ve yeniden kurma maliyeti yoktur.
     * Temiz yakalama (değişiklik algınca gizle-OCR-geri aç) akışında kullanılır.
     */
    fun setVisible(visible: Boolean) {
        if (released) {
            return
        }
        val view = overlayView ?: return
        val newVisibility = if (visible) View.VISIBLE else View.INVISIBLE
        // Ana thread'deysek doğrudan uygula. `post` ile geciktirildiğinde servis
        // gizleme anını yanlış ölçüyor ve temiz kare gecikiyordu (titreme).
        if (Looper.myLooper() == Looper.getMainLooper()) {
            view.visibility = newVisibility
        } else {
            view.post { view.visibility = newVisibility }
        }
    }

    /**
     * Ekranda görünen çeviri kutularını kaldırır, ancak yöneticiyi kapatmaz.
     * Duraklatma sırasında kullanılır: sonraki `showTranslations` çağrısı
     * görünümü yeniden ekleyebilir.
     */
    fun clear() {
        if (released) return
        removeOverlayView()
    }

    /**
     * Ekranda aktif olan overlay görünümünü kaldırır. Servis dururken çağrılır;
     * sonrasındaki tüm çizim/gösterme istekleri `released` sebebiyle yok sayılır.
     */
    fun hideOverlay() {
        // `released` önce işaretlenir ki geç gelen çizim istekleri yeni view
        // eklemesin. Ancak mevcut view her durumda kaldırılmalı: `clear()`
        // released kontrolünde erken döndüğü için burada doğrudan çağrılır.
        // (Önce `released = true; clear()` yazıldığında view hiç kaldırılmıyor,
        // "Kapat"a basınca çeviri yazıları ekranda kalıyordu.)
        released = true
        removeOverlayView()
    }

    /** Aktif overlay view'ını ekrandan kaldırır; `released` durumundan bağımsızdır. */
    private fun removeOverlayView() {
        val view = overlayView ?: return
        overlayView = null
        try {
            windowManager.removeView(view)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Ekranda gerçekten çizilen kutuların sınırları. Servis, değişim algılarken
     * overlay'in kendi çizimini hariç tutmak için kullanır.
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
     * Overlay görünümü gerçekten görünür durumda mı? (View var ama gizli olabilir.)
     */
    fun isVisible(): Boolean {
        return overlayView?.visibility == View.VISIBLE
    }
}
