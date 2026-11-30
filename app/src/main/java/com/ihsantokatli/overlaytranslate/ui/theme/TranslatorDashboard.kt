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
import android.os.PowerManager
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
import com.google.mlkit.nl.translate.TranslateLanguage
import com.ihsantokatli.overlaytranslate.model.TranslationHistoryItem
import com.ihsantokatli.overlaytranslate.service.ScreenCaptureService
import com.ihsantokatli.overlaytranslate.ui.theme.OverlayTranslateTheme
import kotlinx.coroutines.launch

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
// Overlay ayarları (durdur/başlat ile uygulanır, değerler kalıcıdır)
private const val KEY_FONT_SCALE = "overlayFontScale"
private const val KEY_OPACITY = "overlayOpacity"
private const val KEY_BG_COLOR = "overlayBgColor"

// Ekranlar arası geçiş için Enum
enum class DashboardScreen { TRANSLATE, HISTORY, SETTINGS }

// Bilal'in dil paketi yönetimi akışını bağlayacağı UI modeli
data class LanguagePackUiItem(
    val languageLabel: String,
    val languageCode: String,
    val isDownloaded: Boolean = false,
    val isDownloading: Boolean = false,
    val progressPercent: Int = 0, // 0..100
    val errorMessage: String? = null
)

// Kritik uyarı dialogu için model (izin iptali, depolama, model hatası vb.)
private data class AlertDialogState(
    val title: String,
    val message: String,
    val confirmText: String = "Tamam",
    val dismissText: String? = null,
    val onConfirm: () -> Unit = {},
    val onDismiss: () -> Unit = {}
)

/**
 * Cihazda en az belirtilen MB kadar boş depolama alanı olup olmadığını kontrol eder.
 */
private fun hasEnoughStorage(minRequiredMb: Long = 100L): Boolean {
    return try {
        val stat = StatFs(Environment.getDataDirectory().path)
        val freeBytes = stat.availableBytes
        freeBytes >= minRequiredMb * 1024L * 1024L
    } catch (_: Exception) {
        true
    }
}

@Composable
fun TranslatorDashboard(initialScreen: DashboardScreen = DashboardScreen.TRANSLATE) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // Mevcut İzin ve Servis State'leri (Değiştirilmedi)
    val isRunning by ScreenCaptureService.isRunning.collectAsState()
    val isPaused by ScreenCaptureService.isPaused.collectAsState()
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

    // Bilal'in modülü bağlanana kadar UI akışını temsil eden taslak liste
    var languagePacks by remember {
        mutableStateOf(
            languages.map { label ->
                LanguagePackUiItem(
                    languageLabel = label,
                    languageCode = languageCodeOf(label)
                )
            }
        )
    }

    // Pil optimizasyonu durumu
    val powerManager = remember {
        context.getSystemService(Context.POWER_SERVICE) as PowerManager
    }
    var isIgnoringBatteryOptimizations by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                    powerManager.isIgnoringBatteryOptimizations(context.packageName)
        )
    }

    // Kritik uyarı dialog state'i
    var activeDialog by remember { mutableStateOf<AlertDialogState?>(null) }

    fun showSnackbar(message: String) {
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    val projectionManager = context.getSystemService(
        Context.MEDIA_PROJECTION_SERVICE
    ) as MediaProjectionManager

    var launchCapturePermission by remember { mutableStateOf<() -> Unit>({}) }
    var launchOverlayPermission by remember { mutableStateOf<() -> Unit>({}) }

    // --- MEVCUT İZİN AKIŞLARI + İPTAL UYARILARI ---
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
                putExtra(ScreenCaptureService.EXTRA_FONT_SCALE, fontScale)
                putExtra(ScreenCaptureService.EXTRA_OPACITY, overlayOpacity)
                putExtra(ScreenCaptureService.EXTRA_BG_COLOR, selectedBgColor)
            }
            context.startForegroundService(serviceIntent)
        } else {
            activeDialog = AlertDialogState(
                title = "Ekran Yakalama İzni Verilmedi",
                message = "Ekrandaki metinleri okuyup çevirebilmek için ekran yakalama iznini onaylamanız gerekir.",
                confirmText = "Tekrar Dene",
                dismissText = "Kapat",
                onConfirm = {
                    activeDialog = null
                    launchCapturePermission()
                },
                onDismiss = { activeDialog = null }
            )
        }
    }

    launchCapturePermission = {
        capturePermissionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(context)) {
            launchCapturePermission()
        } else {
            activeDialog = AlertDialogState(
                title = "Ekran Üstünde Gösterim İzni Gerekli",
                message = "Çeviri kutularının diğer uygulamaların üzerinde görünmesi için 'Diğer uygulamaların üzerinde göster' izni kapalı.",
                confirmText = "Ayarlara Git",
                dismissText = "İptal",
                onConfirm = {
                    activeDialog = null
                    launchOverlayPermission()
                },
                onDismiss = { activeDialog = null }
            )
        }
    }

    launchOverlayPermission = {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        overlayPermissionLauncher.launch(intent)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (!isGranted) {
            showSnackbar("Bildirim izni kapalı; arka plan servis durumu görünmeyebilir.")
        }
        launchCapturePermission()
    }

    val batteryOptimizationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val ignored = powerManager.isIgnoringBatteryOptimizations(context.packageName)
            isIgnoringBatteryOptimizations = ignored
            if (ignored) {
                showSnackbar("Pil optimizasyonu muafiyeti aktif edildi.")
            } else {
                showSnackbar("Pil optimizasyonu muafiyeti verilmedi.")
            }
        }
    }

    fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}")
                )
                batteryOptimizationLauncher.launch(intent)
            } catch (_: Exception) {
                activeDialog = AlertDialogState(
                    title = "Pil Ayarı Açılamadı",
                    message = "Cihazınızdaki pil optimizasyonu ekranı açılamadı. Lütfen sistem ayarlarından uygulama pil kısıtlamasını kontrol edin.",
                    confirmText = "Tamam",
                    onConfirm = { activeDialog = null }
                )
            }
        }
    }

    fun startCapture() {
        if (!Settings.canDrawOverlays(context)) {
            launchOverlayPermission()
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
        launchCapturePermission()
    }

    // --- DİL PAKETİ AKSİYONLARI (Bilal'in sınıfı/akışı bağlanacak noktalar) ---
    fun handleDownloadLanguage(pack: LanguagePackUiItem) {
        if (!hasEnoughStorage(minRequiredMb = 100L)) {
            activeDialog = AlertDialogState(
                title = "Yetersiz Depolama Alanı",
                message = "${pack.languageLabel} çevrimdışı dil modelini indirmek için cihazınızda yeterli boş alan bulunmuyor. Lütfen yer açıp tekrar deneyin.",
                confirmText = "Tamam",
                onConfirm = { activeDialog = null }
            )
            return
        }

        // TODO (Bilal): Burada model yöneticisinin indirme metodu ve progress StateFlow'u bağlanacak.
        languagePacks = languagePacks.map {
            if (it.languageCode == pack.languageCode) {
                it.copy(isDownloading = true, progressPercent = 0, errorMessage = null)
            } else it
        }
        showSnackbar("${pack.languageLabel} dil paketi indirme isteği başlatıldı.")
    }

    fun handleDeleteLanguage(pack: LanguagePackUiItem) {
        val isActiveLanguage =
            pack.languageLabel == sourceLanguage || pack.languageLabel == targetLanguage

        if (isActiveLanguage && (isRunning || isPaused)) {
            activeDialog = AlertDialogState(
                title = "Aktif Dil Paketi Kullanımda",
                message = "${pack.languageLabel} dili şu an çalışan çeviri oturumunda kullanılıyor. Silmek için önce çeviriyi durdurun.",
                confirmText = "Tamam",
                onConfirm = { activeDialog = null }
            )
            return
        }

        activeDialog = AlertDialogState(
            title = "Dil Paketini Sil",
            message = "${pack.languageLabel} çevrimdışı dil paketi cihazdan kaldırılsın mı?",
            confirmText = "Sil",
            dismissText = "Vazgeç",
            onConfirm = {
                activeDialog = null
                // TODO (Bilal): Burada model yöneticisinin silme metodu bağlanacak.
                languagePacks = languagePacks.map {
                    if (it.languageCode == pack.languageCode) {
                        it.copy(isDownloaded = false, isDownloading = false, progressPercent = 0, errorMessage = null)
                    } else it
                }
                showSnackbar("${pack.languageLabel} dil paketi silindi.")
            },
            onDismiss = { activeDialog = null }
        )
    }

    /** Çalışan servise duraklat / devam et / durdur komutu gönderir. */
    fun sendServiceAction(action: String) {
        context.startService(
            Intent(context, ScreenCaptureService::class.java).setAction(action)
        )
    }

    var currentScreen by remember { mutableStateOf(initialScreen) }
    LaunchedEffect(initialScreen) {
        currentScreen = initialScreen
    }

    LaunchedEffect(Unit) {
        ScreenCaptureService.loadHistoryIfNeeded(context)
    }
    val historyItems by ScreenCaptureService.history.collectAsState()

    // Servis veya model tarafında oluşan hata mesajları için tek merkezli dialog tetikleyici
    LaunchedEffect(statusMessage) {
        val msg = statusMessage.orEmpty()
        if (msg.contains("hata", ignoreCase = true) || msg.contains("error", ignoreCase = true)) {
            activeDialog = AlertDialogState(
                title = "İşlem Hatası",
                message = msg,
                confirmText = "Tamam",
                onConfirm = { activeDialog = null }
            )
        }
    }

    activeDialog?.let { dialog ->
        AlertDialog(
            onDismissRequest = {
                if (dialog.dismissText != null) {
                    dialog.onDismiss()
                } else {
                    dialog.onConfirm()
                }
            },
            title = { Text(text = dialog.title) },
            text = { Text(text = dialog.message) },
            confirmButton = {
                TextButton(onClick = dialog.onConfirm) {
                    Text(dialog.confirmText)
                }
            },
            dismissButton = dialog.dismissText?.let { dismissLabel ->
                {
                    TextButton(onClick = dialog.onDismiss) {
                        Text(dismissLabel)
                    }
                }
            }
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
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
                    onDownloadLanguage = ::handleDownloadLanguage,
                    onDeleteLanguage = ::handleDeleteLanguage,
                    isIgnoringBatteryOptimizations = isIgnoringBatteryOptimizations,
                    onRequestIgnoreBatteryOptimizations = ::requestIgnoreBatteryOptimizations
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
    fontScale: Float,
    onFontScaleChange: (Float) -> Unit,
    opacity: Float,
    onOpacityChange: (Float) -> Unit,
    selectedColor: String,
    onColorChange: (String) -> Unit,
    languagePacks: List<LanguagePackUiItem> = emptyList(),
    onDownloadLanguage: (LanguagePackUiItem) -> Unit = {},
    onDeleteLanguage: (LanguagePackUiItem) -> Unit = {},
    isIgnoringBatteryOptimizations: Boolean = true,
    onRequestIgnoreBatteryOptimizations: () -> Unit = {}
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text(
                text = "Overlay Ayarları",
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

            Text(
                text = "Değişiklikler, çeviriyi durdurup yeniden başlattığınızda uygulanır.",
                fontSize = 12.sp,
                color = Color.Gray
            )
        }

        // --- PİL OPTİMİZASYONU BİLGİ KARTI ---
        if (!isIgnoringBatteryOptimizations) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Pil Optimizasyonu Uyarısı",
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Arka plan çeviri servisinin Android tarafından sonlandırılmaması için pil optimizasyonunu yoksayın.",
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(onClick = onRequestIgnoreBatteryOptimizations) {
                            Text("Pil Optimizasyonunu Yoksay")
                        }
                    }
                }
            }
        }

        // --- ÇEVRİMDIŞI DİL PAKETLERİ YÖNETİMİ ---
        item {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Çevrimdışı Dil Paketleri",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
        }

        items(languagePacks, key = { it.languageCode }) { pack ->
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
                            Text(
                                text = when {
                                    pack.isDownloading -> "İndiriliyor... %${pack.progressPercent}"
                                    pack.isDownloaded -> "Cihazda kurulu"
                                    else -> "İndirilmedi"
                                },
                                fontSize = 12.sp,
                                color = Color.Gray
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!pack.isDownloaded && !pack.isDownloading) {
                                Button(onClick = { onDownloadLanguage(pack) }) {
                                    Text("İndir")
                                }
                            }
                            if (pack.isDownloaded) {
                                OutlinedButton(onClick = { onDeleteLanguage(pack) }) {
                                    Text("Sil")
                                }
                            }
                        }
                    }

                    if (pack.isDownloading) {
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { (pack.progressPercent.coerceIn(0, 100)) / 100f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    pack.errorMessage?.let { err ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = err,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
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