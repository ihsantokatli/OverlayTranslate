plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.ihsantokatli.overlaytranslate"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.ihsantokatli.overlaytranslate"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
    // --- Ekibin Modülleri İçin Gerekli Kütüphaneler ---

    // 1. Arka plan işlemleri için Coroutines (İhsan/Taha)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")

    // 2. OCR Modülü: Google ML Kit - Text Recognition (Ekrem)
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // 3. Çeviri Modülü: Google ML Kit - On-Device Translation (Bilal)
    implementation("com.google.mlkit:translate:17.0.2")

    // 4. Veritabanı Modülü: Room Database (Taha)
    val room_version = "2.6.1"
    implementation("androidx.room:room-runtime:$room_version")
    implementation("androidx.room:room-ktx:$room_version")
    // Uyarı: Room için dosyanın en üstündeki plugins { ... } kısmına id("kotlin-kapt") eklemeyi unutma!
    // kapt("androidx.room:room-compiler:$room_version") // Kapt plugin'ini ekledikten sonra bu satırı açabilirsin.
}