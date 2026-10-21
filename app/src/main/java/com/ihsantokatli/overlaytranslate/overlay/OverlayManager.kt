package com.ihsantokatli.overlaytranslate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import android.view.WindowManager
import com.ihsantokatli.overlaytranslate.model.TextEntity

/**
 * Çeviri kutularını, orijinal metnin boundingBox koordinatları üzerine çizen görünüm.
 * Her entity için yarı opak koyu bir dikdörtgen ve üzerine sarılan beyaz çeviri metni çizilir.
 */
class TranslationOverlayView(context: Context) : View(context) {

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

    // Metnin arkasındaki yarı opak koyu kutu
    private val boxPaint = Paint().apply {
        color = Color.parseColor("#E61E1E2E")
        style = Paint.Style.FILL
    }

    // Çeviri metnini çizen boya. Okunabilirlik için koyu gölge katmanı eklenir
    // (koyu zemin üzerinde kenarlıklı/outline efekti verir).
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
    }

    /** Çizilecek listeyi günceller, StaticLayout'ları bir kez hesaplar ve yeniden çizer. */
    fun setItems(list: List<TextEntity>) {
        drawItems = list.mapNotNull { entity ->
            val origBox = entity.boundingBox ?: return@mapNotNull null
            val text = entity.translatedText
            if (text.isNullOrBlank()) return@mapNotNull null

            // 1. Başlangıç yazı boyutu: orijinal kutu yüksekliğinin SIZE_RATIO'si
            //    (kaynak yazıya yakın boyut için 0.75; MAX_TEXT_SIZE ile sınırlı).
            var textSize = (origBox.height() * SIZE_RATIO)
                .coerceIn(MIN_TEXT_SIZE, MAX_TEXT_SIZE)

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
                val contentWidth = (origBox.width() - 2 * padX).toInt().coerceAtLeast(1)
                val candidate = StaticLayout.Builder
                    .obtain(text, 0, text.length, textPaint, contentWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false)
                    .build()
                if (candidate.height + 2 * padY <= origBox.height() ||
                    textSize <= MIN_TEXT_SIZE
                ) {
                    layout = candidate
                    break
                }
                textSize = (textSize * SHRINK_STEP).coerceAtLeast(MIN_TEXT_SIZE)
            }

            // 3. Çizilecek koyu kutu: orijinal yükseklik korunur; metin hâlâ
            //    sığmıyorsa kutu dikey olarak büyür (taşma olmasın diye) ve
            //    orijinal kutuya dikey ortalanır.
            val boxHeight = maxOf(
                origBox.height().toFloat(),
                layout.height + 2 * padY
            )
            val boxTop = (origBox.centerY() - boxHeight / 2f).coerceAtLeast(0f)
            val drawBox = Rect(
                origBox.left,
                boxTop.toInt(),
                origBox.right,
                (boxTop + boxHeight).toInt()
            )

            // Metin, çizilen kutu içinde dikey/yatay ortalanır.
            val textLeft = origBox.left + padX
            val textTop = drawBox.top + (drawBox.height() - layout.height) / 2f

            DrawItem(drawBox, textSize, textLeft, textTop, layout)
        }
        invalidate()
    }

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
 */
class OverlayManager(private val context: Context) {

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
     */
    fun showTranslations(list: List<TextEntity>) {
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
            // UI thread'inde emin olmak için post ile güncelle
            existing.post { existing.setItems(list) }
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

        val view = TranslationOverlayView(context)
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
        view.post {
            view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    /**
     * Ekranda aktif olan overlay görünümünü kaldırır. Servis dururken çağrılır;
     * sonrasındaki tüm çizim/gösterme istekleri `released` sebebiyle yok sayılır.
     */
    fun hideOverlay() {
        released = true
        overlayView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                overlayView = null
            }
        }
    }

    /**
     * Overlay görünümünün ekranda açık olup olmadığını döner.
     */
    fun isOverlayShowing(): Boolean {
        return overlayView != null
    }
}
