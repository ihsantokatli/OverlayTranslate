package com.ihsantokatli.overlaytranslate.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.ihsantokatli.overlaytranslate.MainActivity
import com.ihsantokatli.overlaytranslate.R
import kotlin.math.abs

/**
 * Ekran kenarında duran, sürüklenebilen ve açılır-kapanır menüsü olan
 * yüzen kontrol baloncuğu.
 *
 * Menü kısayolları: Durdur/Devam Et, Ayarlar, Kapat.
 * Tüm görünümler [WindowManager] üzerine [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY]
 * olarak eklenir; bu yüzden `SYSTEM_ALERT_WINDOW` izni gerekir.
 *
 * Sınıf yalnızca ana thread'de kullanılmalıdır (servis ve dokunma olayları zaten ana thread'de).
 */
class FloatingBubbleManager(
    context: Context,
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
    private val onStop: () -> Unit
) {

    private val appContext: Context = context.applicationContext
    private val windowManager: WindowManager =
        appContext.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val bubbleSize = dp(48)
    private val menuWidth = dp(168)
    private val menuRowHeight = dp(46)
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    private var bubbleView: FrameLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var menuView: LinearLayout? = null
    private var menuOpen = false

    // Menüdeki Durdur/Devam Et satırı; servis durumu değişince canlı güncellenir.
    private var primaryIcon: ImageView? = null
    private var primaryText: TextView? = null

    private var running = false

    private val prefs =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val closeMenuRunnable = Runnable { closeMenu() }

    /**
     * Baloncuğu ekrana ekler. Overlay izni yoksa sessizce bir şey yapmaz.
     * Aynı yönetici için ikinci kez çağrılırsa yeniden ekleme yapmaz.
     */
    fun attach() {
        if (bubbleView != null) return
        if (!Settings.canDrawOverlays(appContext)) {
            Log.w(TAG, "Overlay izni yok; baloncuk eklenmedi")
            return
        }

        val size = bubbleSize
        val (screenWidth, screenHeight) = screenSize()
        val defaultX = (screenWidth - size - dp(8)).coerceAtLeast(0)
        val defaultY = (screenHeight / 2 - size / 2).coerceAtLeast(0)
        val x = BubbleGeometry.clampX(
            prefs.getInt(KEY_X, defaultX),
            size,
            screenWidth
        )
        val y = BubbleGeometry.clampY(
            prefs.getInt(KEY_Y, defaultY),
            size,
            screenHeight
        )

        val view = FrameLayout(appContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#E61E1E2E"))
                setStroke(dp(1), Color.parseColor("#40FFFFFF"))
            }
            contentDescription = "Çeviri kontrolü"
        }
        val icon = ImageView(appContext).apply {
            setImageResource(R.drawable.ic_bubble_translate)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        val iconSize = dp(26)
        view.addView(icon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))

        val params = WindowManager.LayoutParams(
            size,
            size,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        applyOverlayInsets(params)

        try {
            windowManager.addView(view, params)
        } catch (exception: Exception) {
            Log.e(TAG, "Baloncuk eklenemedi", exception)
            return
        }

        bubbleView = view
        bubbleParams = params
        view.setOnTouchListener(DragTouchListener())
    }

    /**
     * Baloncuğu ve açık menüyü ekrandan kaldırır.
     */
    fun detach() {
        closeMenu()
        bubbleView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (exception: Exception) {
                Log.w(TAG, "Baloncuk kaldırılamadı", exception)
            }
        }
        bubbleView = null
        bubbleParams = null
    }

    /**
     * Servis çalışma durumunu menüye yansıtır.
     * `false` iken birinci satır "Devam Et", `true` iken "Durdur" olur.
     */
    fun setRunning(isRunning: Boolean) {
        running = isRunning
        updatePrimaryAction()
    }

    /**
     * Ekran döndürüldüğünde veya boyutu değiştiğinde baloncuğu görünür alanda tutar.
     */
    fun onScreenChanged() {
        val params = bubbleParams ?: return
        val (screenWidth, screenHeight) = screenSize()
        params.x = BubbleGeometry.clampX(params.x, bubbleSize, screenWidth)
        params.y = BubbleGeometry.clampY(params.y, bubbleSize, screenHeight)
        updateBubbleLayout()
        closeMenu()
    }

    // ---------------------------------------------------------------------
    // Sürükleme / kenara yapışma
    // ---------------------------------------------------------------------

    private inner class DragTouchListener : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var dragging = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = bubbleParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val (screenWidth, screenHeight) = screenSize()
                        params.x = BubbleGeometry.clampX(
                            (startX + dx).toInt(),
                            bubbleSize,
                            screenWidth
                        )
                        params.y = BubbleGeometry.clampY(
                            (startY + dy).toInt(),
                            bubbleSize,
                            screenHeight
                        )
                        updateBubbleLayout()
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (dragging) {
                        snapToEdge()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        toggleMenu()
                    }
                    return true
                }
            }
            return true
        }
    }

    /**
     * Baloncuğu bırakıldığı yarımın en yakın kenarına yapıştırır.
     */
    private fun snapToEdge() {
        val params = bubbleParams ?: return
        val (screenWidth, _) = screenSize()
        val targetX = BubbleGeometry.snapX(params.x, bubbleSize, screenWidth)

        ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 180L
            addUpdateListener { animator ->
                params.x = animator.animatedValue as Int
                updateBubbleLayout()
            }
            start()
        }

        prefs.edit()
            .putInt(KEY_X, targetX)
            .putInt(KEY_Y, params.y)
            .apply()
        closeMenu()
    }

    private fun updateBubbleLayout() {
        val view = bubbleView ?: return
        val params = bubbleParams ?: return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (exception: Exception) {
            Log.w(TAG, "Baloncuk konumu güncellenemedi", exception)
        }
    }

    // ---------------------------------------------------------------------
    // Menü
    // ---------------------------------------------------------------------

    private fun toggleMenu() {
        if (menuOpen) closeMenu() else showMenu()
    }

    private fun showMenu() {
        if (menuOpen || bubbleView == null) return

        val (screenWidth, screenHeight) = screenSize()
        val anchorX = bubbleParams?.x ?: 0
        val anchorY = bubbleParams?.y ?: 0
        val menuHeight = menuRowHeight * 3 + dp(12)
        val onLeftHalf = anchorX + bubbleSize / 2 < screenWidth / 2

        val x = if (onLeftHalf) {
            (anchorX + bubbleSize + dp(8)).coerceAtMost(maxOf(0, screenWidth - menuWidth))
        } else {
            (anchorX - menuWidth - dp(8)).coerceAtLeast(0)
        }
        val y = (anchorY + bubbleSize / 2 - menuHeight / 2)
            .coerceIn(0, maxOf(0, screenHeight - menuHeight))

        primaryIcon = null
        primaryText = null

        val menu = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#F21E1E2E"))
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
            alpha = 0f
            scaleX = 0.92f
            scaleY = 0.92f
        }

        menu.addView(
            buildMenuItem(
                iconRes = if (running) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
                label = if (running) "Durdur" else "Devam Et",
                primary = true
            ) {
                closeMenu()
                if (running) onPause() else onResume()
            }
        )
        menu.addView(
            buildMenuItem(android.R.drawable.ic_menu_preferences, "Ayarlar") {
                closeMenu()
                openSettings()
            }
        )
        menu.addView(
            buildMenuItem(android.R.drawable.ic_menu_close_clear_cancel, "Kapat") {
                closeMenu()
                detach()
                onStop()
            }
        )
        updatePrimaryAction()

        val params = WindowManager.LayoutParams(
            menuWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        applyOverlayInsets(params)

        try {
            windowManager.addView(menu, params)
        } catch (exception: Exception) {
            Log.e(TAG, "Menü eklenemedi", exception)
            return
        }

        menuView = menu
        menuOpen = true
        menu.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120L).start()
        mainHandler.postDelayed(closeMenuRunnable, MENU_AUTO_CLOSE_MS)
    }

    private fun buildMenuItem(
        iconRes: Int,
        label: String,
        primary: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            isClickable = true
            isFocusable = true
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                menuRowHeight
            )
        }

        val icon = ImageView(appContext).apply {
            setImageResource(iconRes)
            setColorFilter(Color.WHITE)
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)))

        val text = TextView(appContext).apply {
            this.text = label
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(10), 0, 0, 0)
        }
        row.addView(
            text,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        if (primary) {
            primaryIcon = icon
            primaryText = text
        }
        return row
    }

    private fun updatePrimaryAction() {
        primaryText?.text = if (running) "Durdur" else "Devam Et"
        primaryIcon?.setImageResource(
            if (running) android.R.drawable.ic_media_pause
            else android.R.drawable.ic_media_play
        )
    }

    private fun closeMenu() {
        mainHandler.removeCallbacks(closeMenuRunnable)
        val menu = menuView ?: return
        menuView = null
        menuOpen = false
        primaryIcon = null
        primaryText = null
        try {
            windowManager.removeView(menu)
        } catch (exception: Exception) {
            Log.w(TAG, "Menü kaldırılamadı", exception)
        }
    }

    private fun openSettings() {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_SCREEN, MainActivity.SCREEN_SETTINGS)
        }
        runCatching { appContext.startActivity(intent) }
            .onFailure { Log.e(TAG, "Ayarlar ekranı açılamadı", it) }
    }

    // ---------------------------------------------------------------------
    // Yardımcılar
    // ---------------------------------------------------------------------

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    /**
     * Android 11+ overlay pencerelerine uygulanan sistem çubuğu insetlerini kapatır;
     * aksi hâlde baloncuk/mentü konumu durum çubuğu kadar kayar.
     */
    private fun applyOverlayInsets(params: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.fitInsetsTypes = 0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val metrics = appContext.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        appContext.resources.displayMetrics
    ).toInt()

    private companion object {
        private const val TAG = "FloatingBubble"
        private const val PREFS_NAME = "floating_bubble_prefs"
        private const val KEY_X = "bubbleX"
        private const val KEY_Y = "bubbleY"
        private const val MENU_AUTO_CLOSE_MS = 6000L
    }
}
