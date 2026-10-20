package com.ihsantokatli.overlaytranslate.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ihsantokatli.overlaytranslate.ui.theme.OverlayTranslateTheme
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import com.ihsantokatli.overlaytranslate.service.ScreenCaptureService

@Composable
fun TranslatorDashboard() {
    // Arayüzdeki değişkenlerin anlık durumları (State)
    var isRunning by remember { mutableStateOf(false) }
    var sourceLanguage by remember { mutableStateOf("İngilizce") }
    var targetLanguage by remember { mutableStateOf("Türkçe") }

    // Dropdown menülerin açık/kapalı durumunu tutan değişkenler eklendi
    var sourceExpanded by remember { mutableStateOf(false) }
    var targetExpanded by remember { mutableStateOf(false) }

    // Göstermek istediğimiz dil listesi
    val languages = listOf("İngilizce", "Türkçe", "Korece", "Japonca", "İspanyolca", "Rusça")

    val context = LocalContext.current
    val projectionManager = context.getSystemService(
        Context.MEDIA_PROJECTION_SERVICE
    ) as MediaProjectionManager

    val capturePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val permissionData = result.data

        if (result.resultCode == Activity.RESULT_OK && permissionData != null) {
            val serviceIntent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_PERMISSION_DATA, permissionData)
            }

            context.startForegroundService(serviceIntent)
            isRunning = true
        }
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
                    Button(onClick = { sourceExpanded = true }) {
                        Text(text = sourceLanguage)
                    }
                    DropdownMenu(
                        expanded = sourceExpanded,
                        onDismissRequest = { sourceExpanded = false }
                    ) {
                        languages.forEach { lang ->
                            DropdownMenuItem(
                                text = { Text(lang) },
                                onClick = {
                                    sourceLanguage = lang
                                    sourceExpanded = false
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
                    Button(onClick = { targetExpanded = true }) {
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
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(48.dp))

        // Başlat / Durdur Butonu
        Button(
            onClick = {
                if (!isRunning) {
                    capturePermissionLauncher.launch(
                        projectionManager.createScreenCaptureIntent()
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
    }
}

@Preview(showBackground = true)
@Composable
fun DashboardPreview() {
    OverlayTranslateTheme {
        TranslatorDashboard()
    }
}