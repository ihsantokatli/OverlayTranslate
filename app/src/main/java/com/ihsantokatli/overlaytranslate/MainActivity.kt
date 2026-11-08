package com.ihsantokatli.overlaytranslate

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import com.ihsantokatli.overlaytranslate.ui.DashboardScreen
import com.ihsantokatli.overlaytranslate.ui.TranslatorDashboard
import com.ihsantokatli.overlaytranslate.ui.theme.OverlayTranslateTheme

class MainActivity : ComponentActivity() {

    // Baloncuk "Ayarlar" kısayolundan gelen hedef sekme. Activity zaten açıksa
    // onNewIntent ile güncellenir ve Compose yeniden kompoze olur.
    private val requestedScreen = mutableStateOf(DashboardScreen.TRANSLATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedScreen.value = screenFromIntent(intent)
        setContent {
            OverlayTranslateTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // Ekranı artık diğer dosyadan çağırıyoruz
                    TranslatorDashboard(initialScreen = requestedScreen.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedScreen.value = screenFromIntent(intent)
    }

    private fun screenFromIntent(intent: Intent?): DashboardScreen =
        when (intent?.getStringExtra(EXTRA_OPEN_SCREEN)) {
            SCREEN_SETTINGS -> DashboardScreen.SETTINGS
            else -> DashboardScreen.TRANSLATE
        }

    companion object {
        const val EXTRA_OPEN_SCREEN = "openScreen"
        const val SCREEN_SETTINGS = "settings"
    }
}
