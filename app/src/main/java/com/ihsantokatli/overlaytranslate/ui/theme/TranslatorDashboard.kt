package com.ihsantokatli.overlaytranslate.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.compose.runtime.collectAsState
import com.google.mlkit.nl.translate.TranslateLanguage
import com.ihsantokatli.overlaytranslate.service.ScreenCaptureService
import com.ihsantokatli.overlaytranslate.ui.theme.OverlayTranslateTheme

/**
 * Arayüzdeki Türkçe dil etiketlerini ML Kit dil kodlarına çevirir.
 * Kaynak veya hedef dil olarak kullanılır.
 */
private fun languageCodeOf(label: String): String = when (label) {
    "İngilizce" -> TranslateLanguage.ENGLISH
    "Türkçe" -> TranslateLanguage.TURKISH
    "Korece" -> TranslateLanguage.KOREAN
    "Japonca" -> TranslateLanguage.JAPANESE
    "İspanyolca" -> TranslateLanguage.SPANISH
    "Rusça" -> TranslateLanguage.RUSSIAN
    else -> TranslateLanguage.ENGLISH
}

// Kalıcı dil seçimi için SharedPreferences anahtarları
private const val PREFS_NAME = "translator_prefs"
private const val KEY_SOURCE = "sourceLanguage"
private const val KEY_TARGET = "targetLanguage"

@Composable
fun TranslatorDashboard() {
    val context = LocalContext.current

    // Servisin çalışıp çalışmadığı servis companion'ından okunur. Böylece sistem
    // MediaProjection'ı durdurduğunda buton otomatik olarak "Çeviriyi Başlat"a döner.
    val isRunning by ScreenCaptureService.isRunning.collectAsState()
    // Servisin kullanıcıya gösterdiği kısa durum mesajı (model indirme, hata vb.)
    val statusMessage by ScreenCaptureService.statusMessage.collectAsState()

    // Dil seçimi kalıcı olsun (SharedPreferences); DataStore kullanılmadı.
    val prefs = remember {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    var sourceLanguage by remember {
        mutableStateOf(prefs.getString(KEY_SOURCE, "İngilizce") ?: "İngilizce")
    }
    var targetLanguage by remember {
        mutableStateOf(prefs.getString(KEY_TARGET, "Türkçe") ?: "Türkçe")
    }

    // Dropdown menülerin açık/kapalı durumunu tutan değişkenler eklendi
    var sourceExpanded by remember { mutableStateOf(false) }
    var targetExpanded by remember { mutableStateOf(false) }

    // Göstermek istediğimiz dil listesi
    val languages = listOf("İngilizce", "Türkçe", "Korece", "Japonca", "İspanyolca", "Rusça")

    val projectionManager = context.getSystemService(
        Context.MEDIA_PROJECTION_SERVICE
    ) as MediaProjectionManager

    // Ekran yakalama izni sonucu: servisi başlat
    val capturePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val permissionData = result.data

        if (result.resultCode == Activity.RESULT_OK && permissionData != null) {
            val serviceIntent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_PERMISSION_DATA, permissionData)
                // Seçilen dilleri servise ilet
                putExtra(
                    ScreenCaptureService.EXTRA_SOURCE_LANGUAGE,
                    languageCodeOf(sourceLanguage)
                )
                putExtra(
                    ScreenCaptureService.EXTRA_TARGET_LANGUAGE,
                    languageCodeOf(targetLanguage)
                )
            }

            context.startForegroundService(serviceIntent)
            // isRunning artık servis companion'ından okunuyor; elle atama yok.
        }
    }

    // Overlay izni geri dönünce ekran yakalama isteğini başlat
    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        // Ayarlardan dönünce tekrar başlatmayı dene
        if (Settings.canDrawOverlays(context)) {
            capturePermissionLauncher.launch(
                projectionManager.createScreenCaptureIntent()
            )
        }
    }

    // Android 13+ bildirim izni sonucu: akışa devam et
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        // İzin verilse de verilmesin akışa devam et: MediaProjection servisi
        // bildirimsiz de çalışabilir, ama verilirse sorunsuz olur.
        // (startCapture çağırmıyoruz; izin reddedilirse tekrar tekrar sormasın.)
        capturePermissionLauncher.launch(
            projectionManager.createScreenCaptureIntent()
        )
    }

    // Ekran yakalama akışını başlat: önce overlay iznini, sonra bildirim iznini,
    // en sonda ekran yakalama iznini kontrol eder.
    fun startCapture() {
        // 1. Overlay (diğer uygulamaların üzerinde çizim) izni zorunlu
        if (!Settings.canDrawOverlays(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }

        // 2. Android 13+ için bildirim izni iste
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        // 3. Ekran yakalama izni iste
        capturePermissionLauncher.launch(
            projectionManager.createScreenCaptureIntent()
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "Ekranda Çeviri",
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 32.dp)
        )

        // Dil Seçim Alanı (Dropdown Entegrasyonu)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Kaynak Dil Kutusu
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(text = "Kaynak Dil", modifier = Modifier.padding(bottom = 8.dp))
                Box {
                    // Servis çalışırken dil değiştirilemez; durdurup yeniden başlatmak gerekir.
                    Button(
                        enabled = !isRunning,
                        onClick = { sourceExpanded = true }
                    ) {
                        Text(text = sourceLanguage)
                    }
                    DropdownMenu(
                        expanded = sourceExpanded,
                        onDismissRequest = { sourceExpanded = false }
                    ) {
                        languages.forEach { lang ->
                            // ML Kit text recognition Kiril alfabesini (Rusça) desteklemiyor,
                            // bu yüzden Rusça'yı KAYNAK olarak seçemiyoruz. (Hedef olarak
                            // kullanılabilir, çünkü çeviri tarafı Kiril'i destekler.)
                            val supported = lang != "Rusça"
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = if (supported) lang
                                        else "$lang (OCR desteklenmiyor)"
                                    )
                                },
                                enabled = supported,
                                onClick = {
                                    sourceLanguage = lang
                                    sourceExpanded = false
                                    prefs.edit().putString(KEY_SOURCE, lang).apply()
                                }
                            )
                        }
                    }
                }
            }

            Text(text = "->", fontSize = 24.sp, modifier = Modifier.padding(horizontal = 8.dp))

            // Hedef Dil Kutusu
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(text = "Hedef Dil", modifier = Modifier.padding(bottom = 8.dp))
                Box {
                    // Servis çalışırken dil değiştirilemez; durdurup yeniden başlatmak gerekir.
                    Button(
                        enabled = !isRunning,
                        onClick = { targetExpanded = true }
                    ) {
                        Text(text = targetLanguage)
                    }
                    DropdownMenu(
                        expanded = targetExpanded,
                        onDismissRequest = { targetExpanded = false }
                    ) {
                        languages.forEach { lang ->
                            DropdownMenuItem(
                                text = { Text(lang) },
                                onClick = {
                                    targetLanguage = lang
                                    targetExpanded = false
                                    prefs.edit().putString(KEY_TARGET, lang).apply()
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(48.dp))

        // Kaynak ve hedef dil aynıysa çevirinin anlamı yok; başlatmayı engelle.
        if (sourceLanguage == targetLanguage) {
            Text(
                text = "Kaynak ve hedef dil aynı olamaz",
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 16.dp)
            )
        }

        // Başlat / Durdur Butonu
        Button(
            enabled = sourceLanguage != targetLanguage,
            onClick = {
                if (!isRunning) {
                    startCapture()
                } else {
                    // Servisi durdur; durum servisin onDestroy'unda false olur
                    context.stopService(
                        Intent(context, ScreenCaptureService::class.java)
                    )
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        ) {
            Text(
                text = if (isRunning) "Çeviriyi Durdur" else "Çeviriyi Başlat",
                fontSize = 18.sp
            )
        }

        // Servisin bildirdiği kısa durum mesajı (model indirme, hata vb.)
        statusMessage?.let { message ->
            Text(
                text = message,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 12.dp)
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
fun DashboardPreview() {
    OverlayTranslateTheme {
        TranslatorDashboard()
    }
}