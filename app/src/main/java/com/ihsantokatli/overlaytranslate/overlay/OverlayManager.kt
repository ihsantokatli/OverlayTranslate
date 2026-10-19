package com.ihsantokatli.overlaytranslate.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * OverlayManager: Ekranın üzerine floating/şeffaf görünüm çizen WindowManager yöneticisi.
 */
class OverlayManager(private val context: Context) {

    // 1. WindowManager servisini alıyoruz
    private val windowManager: WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    // Ekranda çizilen aktif görünüm referansı
    private var overlayView: View? = null

    /**
     * Overlay (diğer uygulamaların üzerinde görüntüleme) izninin verilip verilmediğini kontrol eder.
     */
    fun canDrawOverlays(): Boolean {
        return Settings.canDrawOverlays(context)
    }

    /**
     * Ekrana WindowManager aracılığıyla test amaçlı bir TextView / şeffaf görünüm ekler.
     *
     * @param message Ekranda gösterilecek metin
     */
    fun showOverlay(message: String = "OverlayTranslate Test View") {
        // İzin kontrolü
        if (!canDrawOverlays()) {
            Toast.makeText(
                context,
                "Lütfen diğer uygulamaların üzerinde görüntüleme iznini açın.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // Zaten bir overlay gösteriliyorsa tekrar ekleme
        if (overlayView != null) {
            return
        }

        // 2. WindowManager LayoutParams parametrelerini kurguluyoruz
        val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 100
            y = 200
        }

        // 3. Ekrana eklenecek test görünümü (Şık yarı şeffaf TextView)
        val textView = TextView(context).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(36, 24, 36, 24)

            // Şeffaf, yuvarlatılmış köşeli arka plan tasarımı
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC1E1E2E")) // Yarı şeffaf koyu renk
                cornerRadius = 24f
                setStroke(2, Color.parseColor("#89B4FA")) // İnce mavi çerçeve
            }
        }

        // Ekran üzerinde taşınabilmesi (drag & move) için dokunma dinleyicisi
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        textView.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    layoutParams.x = initialX + (event.rawX - initialTouchX).toInt()
                    layoutParams.y = initialY + (event.rawY - initialTouchY).toInt()
                    try {
                        windowManager.updateViewLayout(view, layoutParams)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                    true
                }
                else -> false
            }
        }

        // Görünümü pencereye ekle
        try {
            windowManager.addView(textView, layoutParams)
            overlayView = textView
        } catch (e: Exception) {
            e.printStackTrace()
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

    /**
     * Ekranda görünen test yazısını günceller.
     */
    fun updateText(newText: String) {
        (overlayView as? TextView)?.text = newText
    }
}
