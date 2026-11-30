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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.ihsantokatli.overlaytranslate.model.TranslationHistoryItem
import com.ihsantokatli.overlaytranslate.service.ScreenCaptureService
import com.ihsantokatli.overlaytranslate.translation.TranslationManager
import com.ihsantokatli.overlaytranslate.ui.theme.OverlayTranslateTheme

/**
- Arayüzdeki Türkçe dil etiketlerini ML Kit dil kodlarına çevirir.
- Kaynak veya hedef dil olarak kullanılır.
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
// Overlay ayarları (durdur/başlat ile uygulanır, değerler kalıcıdır)
private const val KEY_FONT_SCALE = "overlayFontScale"
private const val KEY_OPACITY = "overlayOpacity"
private const val KEY_BG_COLOR = "overlayBgColor"

// Ekranlar arası geçiş için Enum
enum class DashboardScreen { TRANSLATE, HISTORY, SETTINGS }

@Composable
fun TranslatorDashboard() {
    val context = LocalContext.current

    // Mevcut İzin ve Servis State'leri (Değiştirilmedi)
    val isRunning by ScreenCaptureService.isRunning.collectAsState()
    val statusMessage by ScreenCaptureService.statusMessage.collectAsState()

    val prefs = remember {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    var sourceLanguage by remember {
        mutableStateOf(prefs.getString(KEY_SOURCE, "İngilizce") ?: "İngilizce")
    }
    var targetLanguage by remember {
        mutableStateOf(prefs.getString(KEY_TARGET, "Türkçe") ?: "Türkçe")
    }

    // Overlay ayarları: değerler kalıcı (SharedPreferences). Uygulanması için
    // çevirinin durdurulup yeniden başlatılması gerekir (servise Intent ile geçer).
    var fontScale by remember {
        mutableStateOf(prefs.getFloat(KEY_FONT_SCALE, 1f))
    }
    var overlayOpacity by remember {
        mutableStateOf(prefs.getFloat(KEY_OPACITY, 0.8f))
    }
    var selectedBgColor by remember {
        mutableStateOf(prefs.getString(KEY_BG_COLOR, "Koyu") ?: "Koyu")
    }

    var sourceExpanded by remember { mutableStateOf(false) }
    var targetExpanded by remember { mutableStateOf(false) }
    val languages = listOf("İngilizce", "Türkçe", "Korece", "Japonca", "İspanyolca", "Rusça")

    val projectionManager = context.getSystemService(
        Context.MEDIA_PROJECTION_SERVICE
    ) as MediaProjectionManager

    // --- MEVCUT İZİN AKIŞLARI (KORUNDU) ---
    val capturePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val permissionData = result.data
        if (result.resultCode == Activity.RESULT_OK && permissionData != null) {
            val serviceIntent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_PERMISSION_DATA, permissionData)
                putExtra(ScreenCaptureService.EXTRA_SOURCE_LANGUAGE, languageCodeOf(sourceLanguage))
                putExtra(ScreenCaptureService.EXTRA_TARGET_LANGUAGE, languageCodeOf(targetLanguage))
                // Overlay görünüm ayarları (başlatma anında uygulanır)
                putExtra(ScreenCaptureService.EXTRA_FONT_SCALE, fontScale)
                putExtra(ScreenCaptureService.EXTRA_OPACITY, overlayOpacity)
                putExtra(ScreenCaptureService.EXTRA_BG_COLOR, selectedBgColor)
            }
            context.startForegroundService(serviceIntent)
        }
    }

    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(context)) {
            capturePermissionLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        capturePermissionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    fun startCapture() {
        if (!Settings.canDrawOverlays(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        capturePermissionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }
    // ---------------------------------------

    // YENİ EKLENEN UI STATE'LERİ (Geçmiş ve Ayarlar İçin)
    var currentScreen by remember { mutableStateOf(DashboardScreen.TRANSLATE) }

    // Geçmiş verisi servis tarafından üretilir ve StateFlow ile buraya akar.
    // Uygulama açılırken diskteki kayıtlar bir kez yüklenir.
    remember { ScreenCaptureService.loadHistoryIfNeeded(context) }
    val historyItems by ScreenCaptureService.history.collectAsState()

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = currentScreen == DashboardScreen.TRANSLATE,
                    onClick = { currentScreen = DashboardScreen.TRANSLATE },
                    icon = { Text("🌐") },
                    label = { Text("Çeviri") }
                )
                NavigationBarItem(
                    selected = currentScreen == DashboardScreen.HISTORY,
                    onClick = { currentScreen = DashboardScreen.HISTORY },
                    icon = { Text("📜") },
                    label = { Text("Geçmiş") }
                )
                NavigationBarItem(
                    selected = currentScreen == DashboardScreen.SETTINGS,
                    onClick = { currentScreen = DashboardScreen.SETTINGS },
                    icon = { Text("⚙️") },
                    label = { Text("Ayarlar") }
                )
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            when (currentScreen) {
                DashboardScreen.TRANSLATE -> {
                    // Orijinal Çeviri Ekranı İçeriği (HİÇ DEĞİŞTİRİLMEDİ)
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

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(text = "Kaynak Dil", modifier = Modifier.padding(bottom = 8.dp))
                                Box {
                                    Button(
                                        enabled = !isRunning,
                                        onClick = { sourceExpanded = true }
                                    ) { Text(text = sourceLanguage) }
                                    DropdownMenu(
                                        expanded = sourceExpanded,
                                        onDismissRequest = { sourceExpanded = false }
                                    ) {
                                        languages.forEach { lang ->
                                            val supported = lang != "Rusça"
                                            DropdownMenuItem(
                                                text = {
                                                    Text(text = if (supported) lang else "$lang (OCR desteklenmiyor)")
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

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(text = "Hedef Dil", modifier = Modifier.padding(bottom = 8.dp))
                                Box {
                                    Button(
                                        enabled = !isRunning,
                                        onClick = { targetExpanded = true }
                                    ) { Text(text = targetLanguage) }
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

                        if (sourceLanguage == targetLanguage) {
                            Text(
                                text = "Kaynak ve hedef dil aynı olamaz",
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(bottom = 16.dp)
                            )
                        }

                        Button(
                            enabled = sourceLanguage != targetLanguage,
                            onClick = {
                                if (!isRunning) {
                                    startCapture()
                                } else {
                                    context.stopService(Intent(context, ScreenCaptureService::class.java))
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(60.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                            )
                        ) {
                            Text(text = if (isRunning) "Çeviriyi Durdur" else "Çeviriyi Başlat", fontSize = 18.sp)
                        }

                        statusMessage?.let { message ->
                            Text(text = message, fontSize = 14.sp, modifier = Modifier.padding(top = 12.dp))
                        }
                    }
                }

                DashboardScreen.HISTORY -> HistoryScreen(historyItems)

                DashboardScreen.SETTINGS -> SettingsScreen(
                    fontScale = fontScale,
                    onFontScaleChange = {
                        fontScale = it
                        prefs.edit().putFloat(KEY_FONT_SCALE, it).apply()
                    },
                    opacity = overlayOpacity,
                    onOpacityChange = {
                        overlayOpacity = it
                        prefs.edit().putFloat(KEY_OPACITY, it).apply()
                    },
                    selectedColor = selectedBgColor,
                    onColorChange = {
                        selectedBgColor = it
                        prefs.edit().putString(KEY_BG_COLOR, it).apply()
                    }
                )
            }
        }
    }
}

// --- YENİ EKRANLAR (Geçmiş ve Ayarlar) ---

@Composable
fun HistoryScreen(historyItems: List<TranslationHistoryItem>) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Çeviri Geçmişi", fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 16.dp))

        if (historyItems.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Geçmiş bulunmuyor", fontSize = 16.sp, color = Color.Gray)
            }
        } else {
            LazyColumn {
                items(historyItems) { item ->
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(text = item.sourceText, fontWeight = FontWeight.Bold)
                            Text(text = item.translatedText, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 4.dp))
                            Text(text = item.date, fontSize = 12.sp, color = Color.Gray)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    fontScale: Float, onFontScaleChange: (Float) -> Unit,
    opacity: Float, onOpacityChange: (Float) -> Unit,
    selectedColor: String, onColorChange: (String) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp)
    ) {
        Text("Overlay Ayarları", fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 24.dp))

        Text("Yazı Ölçeği: ${"%.1f".format(fontScale)}x")
        Slider(value = fontScale, onValueChange = onFontScaleChange, valueRange = 0.5f..2.0f)

        Spacer(modifier = Modifier.height(16.dp))

        Text("Saydamlık: ${"%.1f".format(opacity)}")
        Slider(value = opacity, onValueChange = onOpacityChange, valueRange = 0.1f..1.0f)

        Spacer(modifier = Modifier.height(16.dp))

        Text("Arka Plan Rengi", modifier = Modifier.padding(bottom = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Açık", "Koyu", "Mavi").forEach { color ->
                FilterChip(
                    selected = selectedColor == color,
                    onClick = { onColorChange(color) },
                    label = { Text(color) }
                )
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        Text("Model Depolama Yönetimi", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Text(
            text = "Cihazda yer açmak için seçili kaynak ve hedef diller dışındaki eski ve kullanılmayan çeviri modellerini silebilirsiniz.",
            fontSize = 12.sp,
            color = Color.Gray,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)
        )

        var storageCleanStatus by remember { mutableStateOf<String?>(null) }
        var isCleaning by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        OutlinedButton(
            onClick = {
                scope.launch {
                    isCleaning = true
                    storageCleanStatus = "Kullanılmayan modeller kontrol ediliyor..."
                    try {
                        val tm = TranslationManager()
                        val deleted = tm.clearUnusedModels()
                        storageCleanStatus = if (deleted.isNotEmpty()) {
                            "${deleted.size} eski dil modeli silindi (${deleted.joinToString()}). Depolama alanı açıldı."
                        } else {
                            "Silinecek eski model bulunamadı; depolama optimize durumda."
                        }
                    } catch (e: Exception) {
                        storageCleanStatus = "Temizleme hatası: ${e.message}"
                    } finally {
                        isCleaning = false
                    }
                }
            },
            enabled = !isCleaning
        ) {
            Text(if (isCleaning) "Temizleniyor..." else "🗑️ Eski Modelleri Sil ve Alan Aç")
        }

        storageCleanStatus?.let { status ->
            Text(
                text = status,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // Ayarlar servise yalnızca başlatma anında geçtiği için kullanıcı bilgilendirilir.
        Text(
            text = "Değişiklikler, çeviriyi durdurup yeniden başlattığınızda uygulanır.",
            fontSize = 12.sp,
            color = Color.Gray
        )
    }
}

@Preview(showBackground = true)
@Composable
fun DashboardPreview() {
    OverlayTranslateTheme {
        TranslatorDashboard()
    }
}