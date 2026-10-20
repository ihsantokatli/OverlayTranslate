plugins {
    // Kök projede plugin uygulanmıyor; sadece sürümleri sabitleyip alt modüle devrediyoruz.
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
