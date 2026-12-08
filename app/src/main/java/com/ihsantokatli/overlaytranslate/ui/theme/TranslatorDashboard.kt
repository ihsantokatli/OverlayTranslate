package com.ihsantokatli.overlaytranslate.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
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
import com.ihsantokatli.overlaytranslate.model.TranslationHistoryItem
import com.ihsantokatli.overlaytranslate.service.ScreenCaptureService
import com.ihsantokatli.overlaytranslate.translation.TranslationLanguages
import com.ihsantokatli.overlaytranslate.translation.TranslationModelManager
import com.ihsantokatli.overlaytranslate.ui.theme.OverlayTranslateTheme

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

/**
 * Ayarlar ekranındaki dil paketi satırının görünüm modeli.
 * Yüzde bilinmiyorsa `progressPercent` null kalır ve belirsiz ilerleme çizilir.
 */
data class LanguagePackUiItem(
    val languageLabel: String,
    val languageCode: String,
    val isBuiltIn: Boolean = false,
    val isDownloaded: Boolean = false,
    val isDownloading: Boolean = false,
    val progressPercent: Int? = null,
    val errorMessage: String? = null
)

/** Dil modeli indirmek için gereken yaklaşık boş alan (MB). */
private const val MIN_FREE_STORAGE_MB = 100L

/** Cihazda dil modeli indirmeye yetecek boş alan var mı? */
private fun hasEnoughStorage(minRequiredMb: Long = MIN_FREE_STORAGE_MB): Boolean {
    return try {
        val stat = StatFs(Environment.getDataDirectory().path)
        stat.availableBytes >= minRequiredMb * 1024L * 1024L
    } catch (_: Exception) {
        // Ölçülemiyorsa indirmeyi engelleme; ML Kit kendi hatasını döndürür.
        true
    }
}

@Composable
fun TranslatorDashboard(initialScreen: DashboardScreen = DashboardScreen.TRANSLATE) {
    val context = LocalContext.current

    // Mevcut İzin ve Servis State'leri (Değiştirilmedi)
    val isRunning by ScreenCaptureService.isRunning.collectAsState()
    val isPaused by ScreenCaptureService.isPaused.collectAsState()
    val statusMessage by ScreenCaptureService.statusMessage.collectAsState()

    val prefs = remember {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    // Eski sürümlerde artık desteklenmeyen bir dil seçilmiş olabilir; kayıtlı
    // etiket geçerli değilse varsayılana dönülür.
    var sourceLanguage by remember {
        mutableStateOf(
            prefs.getString(KEY_SOURCE, "İngilizce")
                ?.takeIf { it in TranslationLanguages.labels }
                ?: "İngilizce"
        )
    }
    var targetLanguage by remember {
        mutableStateOf(
            prefs.getString(KEY_TARGET, "Türkçe")
                ?.takeIf { it in TranslationLanguages.labels }
                ?: "Türkçe"
        )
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
    val languages = TranslationLanguages.labels

    // --- Çevrimdışı dil paketi yönetimi ---
    val modelManager = remember { TranslationModelManager(context.applicationContext) }
    DisposableEffect(modelManager) {
        onDispose { modelManager.close() }
    }
    var languagePacks by remember {
        mutableStateOf(
            TranslationLanguages.ALL.map { language ->
                LanguagePackUiItem(
                    languageLabel = language.label,
                    languageCode = language.code,
                    isBuiltIn = language.isBuiltIn,
                    // İngilizce modeli uygulamayla birlikte gelir.
                    isDownloaded = language.isBuiltIn
                )
            }
        )
    }
    var packToDelete by remember { mutableStateOf<LanguagePackUiItem?>(null) }
    var packErrorMessage by remember { mutableStateOf<String?>(null) }

    fun updatePack(
        languageCode: String,
        transform: (LanguagePackUiItem) -> LanguagePackUiItem
    ) {
        languagePacks = languagePacks.map { pack ->
            if (pack.languageCode == languageCode) transform(pack) else pack
        }
    }

    fun refreshLanguagePacks() {
        modelManager.downloadedLanguages(
            onResult = { downloadedCodes ->
                languagePacks = languagePacks.map { pack ->
                    if (pack.isDownloading) {
                        pack
                    } else {
                        pack.copy(
                            isDownloaded = pack.isBuiltIn ||
                                pack.languageCode in downloadedCodes
                        )
                    }
                }
            }
        )
    }

    fun downloadLanguage(pack: LanguagePackUiItem) {
        if (pack.isBuiltIn || pack.isDownloading) return
        if (!hasEnoughStorage()) {
            packErrorMessage =
                "${pack.languageLabel} modeli için cihazda en az " +
                    "$MIN_FREE_STORAGE_MB MB boş alan gerekir."
            return
        }

        updatePack(pack.languageCode) {
            it.copy(
                isDownloading = true,
                progressPercent = null,
                errorMessage = null
            )
        }
        modelManager.download(
            languageCode = pack.languageCode,
            onProgress = { percent ->
                updatePack(pack.languageCode) { it.copy(progressPercent = percent) }
            },
            onSuccess = {
                updatePack(pack.languageCode) {
                    it.copy(
                        isDownloading = false,
                        isDownloaded = true,
                        progressPercent = 100,
                        errorMessage = null
                    )
                }
            },
            onFailure = { exception ->
                updatePack(pack.languageCode) {
                    it.copy(
                        isDownloading = false,
                        progressPercent = null,
                        errorMessage = "İndirilemedi: " +
                            (exception.message ?: "bilinmeyen hata")
                    )
                }
            }
        )
    }

    fun deleteLanguage(pack: LanguagePackUiItem) {
        if (pack.isBuiltIn) return

        val isActive = pack.languageLabel == sourceLanguage ||
            pack.languageLabel == targetLanguage
        if (isActive && (isRunning || isPaused)) {
            packErrorMessage =
                "${pack.languageLabel} dili çalışan çeviri oturumunda kullanılıyor. " +
                    "Silmek için önce çeviriyi kapatın."
            return
        }

        modelManager.delete(
            languageCode = pack.languageCode,
            onSuccess = {
                updatePack(pack.languageCode) {
                    it.copy(
                        isDownloaded = false,
                        isDownloading = false,
                        progressPercent = null,
                        errorMessage = null
                    )
                }
            },
            onFailure = { exception ->
                updatePack(pack.languageCode) {
                    it.copy(
                        errorMessage = "Silinemedi: " +
                            (exception.message ?: "bilinmeyen hata")
                    )
                }
            }
        )
    }
    // ---------------------------------------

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
                putExtra(ScreenCaptureService.EXTRA_SOURCE_LANGUAGE, TranslationLanguages.codeOf(sourceLanguage))
                putExtra(ScreenCaptureService.EXTRA_TARGET_LANGUAGE, TranslationLanguages.codeOf(targetLanguage))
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

    /** Çalışan servise duraklat / devam et / durdur komutu gönderir. */
    fun sendServiceAction(action: String) {
        context.startService(
            Intent(context, ScreenCaptureService::class.java).setAction(action)
        )
    }

    // YENİ EKLENEN UI STATE'LERİ (Geçmiş ve Ayarlar İçin)
    var currentScreen by remember { mutableStateOf(initialScreen) }
    // Baloncuk "Ayarlar" kısayolu Activity'yi zaten açıkken yönlendirebilir.
    LaunchedEffect(initialScreen) {
        currentScreen = initialScreen
    }

    // Geçmiş verisi servis tarafından üretilir ve StateFlow ile buraya akar.
    // Uygulama açılırken diskteki kayıtlar bir kez yüklenir.
    // Yan etki olduğu için remember değil LaunchedEffect kullanılır; servis
    // tarafında da tekrar yüklemeyi engelleyen bir bayrak var.
    LaunchedEffect(Unit) {
        ScreenCaptureService.loadHistoryIfNeeded(context)
        refreshLanguagePacks()
    }
    val historyItems by ScreenCaptureService.history.collectAsState()

    // Ayarlar sekmesine her girişte indirilmiş modeller yeniden sorgulanır;
    // servis arka planda model indirmiş olabilir.
    LaunchedEffect(currentScreen) {
        if (currentScreen == DashboardScreen.SETTINGS) {
            refreshLanguagePacks()
        }
    }

    // --- Dil paketi dialogları ---
    packToDelete?.let { pack ->
        AlertDialog(
            onDismissRequest = { packToDelete = null },
            title = { Text("Dil Paketini Sil") },
            text = {
                Text(
                    "${pack.languageLabel} çevrimdışı dil paketi cihazdan " +
                        "kaldırılsın mı? Çeviri için tekrar indirmeniz gerekir."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        packToDelete = null
                        deleteLanguage(pack)
                    }
                ) { Text("Sil") }
            },
            dismissButton = {
                TextButton(onClick = { packToDelete = null }) { Text("Vazgeç") }
            }
        )
    }

    packErrorMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { packErrorMessage = null },
            title = { Text("Dil Paketi") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { packErrorMessage = null }) { Text("Tamam") }
            }
        )
    }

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
                                        enabled = !isRunning && !isPaused,
                                        onClick = { sourceExpanded = true }
                                    ) { Text(text = sourceLanguage) }
                                    DropdownMenu(
                                        expanded = sourceExpanded,
                                        onDismissRequest = { sourceExpanded = false }
                                    ) {
                                        languages.forEach { lang ->
                                            DropdownMenuItem(
                                                text = { Text(text = lang) },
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
                                        enabled = !isRunning && !isPaused,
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
                                when {
                                    isRunning -> sendServiceAction(ScreenCaptureService.ACTION_PAUSE)
                                    isPaused -> sendServiceAction(ScreenCaptureService.ACTION_RESUME)
                                    else -> startCapture()
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(60.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                            )
                        ) {
                            Text(
                                text = when {
                                    isRunning -> "Çeviriyi Durdur"
                                    isPaused -> "Devam Et"
                                    else -> "Çeviriyi Başlat"
                                },
                                fontSize = 18.sp
                            )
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
                    },
                    languagePacks = languagePacks,
                    onDownloadLanguage = ::downloadLanguage,
                    onDeleteLanguage = { pack -> packToDelete = pack }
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
    selectedColor: String, onColorChange: (String) -> Unit,
    languagePacks: List<LanguagePackUiItem> = emptyList(),
    onDownloadLanguage: (LanguagePackUiItem) -> Unit = {},
    onDeleteLanguage: (LanguagePackUiItem) -> Unit = {}
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                "Overlay Ayarları",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            Text("Yazı Ölçeği: ${"%.1f".format(fontScale)}x")
            Slider(value = fontScale, onValueChange = onFontScaleChange, valueRange = 0.5f..2.0f)

            Spacer(modifier = Modifier.height(8.dp))

            Text("Saydamlık: ${"%.1f".format(opacity)}")
            Slider(value = opacity, onValueChange = onOpacityChange, valueRange = 0.1f..1.0f)

            Spacer(modifier = Modifier.height(8.dp))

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

            Spacer(modifier = Modifier.height(8.dp))

            // Ayarlar servise yalnızca başlatma anında geçtiği için kullanıcı bilgilendirilir.
            Text(
                text = "Değişiklikler, çeviriyi durdurup yeniden başlattığınızda uygulanır.",
                fontSize = 12.sp,
                color = Color.Gray
            )
        }

        item {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Çevrimdışı Dil Paketleri",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "İndirilen modeller cihazda saklanır; çeviri internet olmadan çalışır.",
                fontSize = 12.sp,
                color = Color.Gray
            )
        }

        items(languagePacks, key = { it.languageCode }) { pack ->
            LanguagePackCard(
                pack = pack,
                onDownload = { onDownloadLanguage(pack) },
                onDelete = { onDeleteLanguage(pack) }
            )
        }
    }
}

@Composable
private fun LanguagePackCard(
    pack: LanguagePackUiItem,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = pack.languageLabel, fontWeight = FontWeight.Bold)

                    val status = when {
                        pack.isBuiltIn -> "Cihazda yerleşik"
                        pack.isDownloading -> pack.progressPercent?.let { percent ->
                            "İndiriliyor... %$percent"
                        } ?: "İndiriliyor..."
                        pack.isDownloaded -> "Cihazda kurulu"
                        else -> "İndirilmedi"
                    }
                    Text(text = status, fontSize = 12.sp, color = Color.Gray)
                }

                when {
                    // İngilizce gömülü gelir; indirilemez ve silinemez.
                    pack.isBuiltIn -> Unit
                    pack.isDownloaded -> OutlinedButton(onClick = onDelete) {
                        Text("Sil")
                    }
                    pack.isDownloading -> Unit
                    else -> Button(onClick = onDownload) {
                        Text("İndir")
                    }
                }
            }

            if (pack.isDownloading) {
                Spacer(modifier = Modifier.height(8.dp))
                val percent = pack.progressPercent
                if (percent != null) {
                    LinearProgressIndicator(
                        progress = { percent.coerceIn(0, 100) / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    // İndirme yüzdesi henüz bilinmiyor; belirsiz gösterge.
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            pack.errorMessage?.let { message ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = message,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.error
                )
            }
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