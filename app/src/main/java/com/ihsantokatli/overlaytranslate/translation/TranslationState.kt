package com.ihsantokatli.overlaytranslate.translation

/**
 * Çeviri modülünde karşılaşılabilecek hata tipleri.
 */
enum class TranslationErrorType {
    /** Seçili dil paketi cihazda bulunamadı */
    MODEL_NOT_FOUND,

    /** Ağ bağlantısı yok veya indirme sırasında koptu */
    NETWORK_UNAVAILABLE,

    /** Dil modeli indirme işlemi başarısız oldu */
    DOWNLOAD_FAILED,

    /** Yoğun sahne geçişi veya gecikme nedeniyle çeviri zaman aşımına uğradı */
    TIMEOUT,

    /** Model silme veya depolama alanı temizleme hatası */
    STORAGE_ERROR,

    /** Çeviri işlemi esnasında beklenmeyen bir hata meydana geldi */
    TRANSLATION_FAILED,

    /** Bilinmeyen hata */
    UNKNOWN
}

/**
 * Çeviri motorunun anlık durumunu temsil eden sealed sınıf.
 * Arayüze (UI) kesintisiz ve kontrollü bir StateFlow sunmak için kullanılır.
 */
sealed class TranslationState {
    /** Motor boşta / başlangıç durumu */
    object Idle : TranslationState()

    /** Modelin cihazda varlığı kontrol ediliyor */
    data class CheckingModel(val language: String) : TranslationState()

    /** Model cihaza indiriliyor */
    data class DownloadingModel(
        val language: String,
        val message: String = "Çeviri modeli indiriliyor..."
    ) : TranslationState()

    /** Modeller hazır ve çeviri motoru aktif */
    data class Ready(
        val sourceLanguage: String,
        val targetLanguage: String
    ) : TranslationState()

    /** Çeviri işlemi aktif olarak yürütülüyor */
    data class Translating(val itemCount: Int) : TranslationState()

    /** Çeviri başarıyla tamamlandı */
    data class Success(
        val itemCount: Int,
        val durationMs: Long
    ) : TranslationState()

    /** Çeviri veya model yönetimi sırasında hata oluştu */
    data class Error(
        val errorType: TranslationErrorType,
        val message: String,
        val throwable: Throwable? = null
    ) : TranslationState()
}
