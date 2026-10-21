package com.ihsantokatli.overlaytranslate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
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

    // Tek bir çeviri kutusu: boundingBox + hazır metin düzeni
    private class DrawItem(
        val box: android.graphics.Rect,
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
        // Her entity için StaticLayout'ı burada bir kez kur; onDraw sadece çizecek.
        drawItems = list.mapNotNull { entity ->
            val box = entity.boundingBox ?: return@mapNotNull null
            val text = entity.translatedText
            if (text.isNullOrBlank()) return@mapNotNull null

            // Yazı boyutu: kutu yüksekliğinin %60'ı, 24f-48f arası kısıtlı.
            textPaint.textSize = (box.height() * 0.6f).coerceIn(24f, 48f)
            // Koyu gölge katmanı: koyu zemin üzerinde okunabilirliği artırır
            textPaint.setShadowLayer(textPaint.textSize / 8f, 0f, 0f, Color.BLACK)

            val boxWidth = box.width().coerceAtLeast(1)
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, textPaint, boxWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .build()

            DrawItem(box, layout)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Sadece önceden hesaplanmış öğeleri çiz (yeni StaticLayout kurulmaz).
        drawItems.forEach { item ->
            // 1. Orijinal metnin üzerine yarı opak koyu dikdörtgen
            canvas.drawRect(item.box, boxPaint)

            // 2. Metni kutu konumuna kaydırıp çiz
            canvas.save()
            canvas.translate(item.box.left.toFloat(), item.box.top.toFloat())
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
        val view = overlayView ?: return
        view.post {
            view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    /**
     * Ekranda aktif olan overlay görünümünü kaldırır.
     */
    fun hideOverlay() {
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
