package com.ihsantokatli.overlaytranslate

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.ihsantokatli.overlaytranslate.ui.TranslatorDashboard
import com.ihsantokatli.overlaytranslate.ui.theme.OverlayTranslateTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OverlayTranslateTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // Ekranı artık diğer dosyadan çağırıyoruz
                    TranslatorDashboard()
                }
            }
        }
    }
}