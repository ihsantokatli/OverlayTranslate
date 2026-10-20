plugins {
    // Kök projede plugin uygulanmıyor; sadece sürümleri sabitleyip alt modüle devrediyoruz.
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    // KSP ve Hilt sürümlerini burada tanıyoruz (alt modülde sürüm tekrar yazılmayacak)
    id("com.google.devtools.ksp") version "2.2.10-2.0.2" apply false
    // AGP 9 ile uyumlu sürüm (2.57.1 "Android BaseExtension not found" hatası veriyordu)
    id("com.google.dagger.hilt.android") version "2.60.1" apply false
}
