package com.ihsantokatli.overlaytranslate.translation

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-Device (Cihaz İçi) Çeviri Motoru Yönetici Sınıfı
 * Google ML Kit Translate kütüphanesini kullanır ve basit bir HashMap önbelleği barındırır.
 */
class TranslationManager(
    private var sourceLanguage: String = TranslateLanguage.ENGLISH,
    private var targetLanguage: String = TranslateLanguage.TURKISH
) {

    // Çevrilen metinleri saklayan önbellek (Cache).
    // Aynı metin tekrar istendiğinde gereksiz model çağrısını önler ve performansı artırır.
    // Eşzamanlı erişim olabileceği için ConcurrentHashMap kullanılıyor.
    private val translationCache = ConcurrentHashMap<String, String>()

    // ML Kit Çevirici nesnesi
    private var translator: Translator

    init {
        translator = createTranslator(sourceLanguage, targetLanguage)
    }

    /**
     * Kaynak ve hedef dile göre Translator örneği oluşturur.
     */
    private fun createTranslator(source: String, target: String): Translator {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(source)
            .setTargetLanguage(target)
            .build()
        return Translation.getClient(options)
    }

    /**
     * Dilleri çalışma anında güncellemek için kullanılır.
     */
    fun updateLanguages(newSource: String, newTarget: String) {
        if (sourceLanguage != newSource || targetLanguage != newTarget) {
            translator.close()
            sourceLanguage = newSource
            targetLanguage = newTarget
            translator = createTranslator(newSource, newTarget)
            translationCache.clear()
        }
    }

    /**
     * Çeviri modelini cihaza indirir (zaten indirilmişse tekrar indirmez).
     *
     * @param requireWifi Sadece Wi-Fi bağlıyken mi indirilsin? (Varsayılan: false)
     * @param onSuccess İndirme başarılı olduğunda veya model zaten mevcut olduğunda tetiklenir
     * @param onFailure İndirme başarısız olduğunda hata ile tetiklenir
     */
    fun downloadModelIfNeeded(
        requireWifi: Boolean = false,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val conditionsBuilder = DownloadConditions.Builder()
        if (requireWifi) {
            conditionsBuilder.requireWifi()
        }
        val conditions = conditionsBuilder.build()

        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                onSuccess()
            }
            .addOnFailureListener { exception ->
                onFailure(exception)
            }
    }

    /**
     * Coroutine uyumlu model indirme metodu.
     */
    suspend fun downloadModelIfNeeded(requireWifi: Boolean = false): Boolean =
        suspendCancellableCoroutine { continuation ->
            val conditionsBuilder = DownloadConditions.Builder()
            if (requireWifi) {
                conditionsBuilder.requireWifi()
            }
            val conditions = conditionsBuilder.build()

            translator.downloadModelIfNeeded(conditions)
                .addOnSuccessListener {
                    if (continuation.isActive) continuation.resume(true)
                }
                .addOnFailureListener { exception ->
                    if (continuation.isActive) continuation.resumeWithException(exception)
                }
        }

    /**
     * Callback tabanlı çeviri fonksiyonu.
     * 1. Önce HashMap önbelleğinde (cache) arar, varsa doğrudan döner.
     * 2. Yoksa translator.translate(text) ile çeviri yapar, sonucu HashMap'e ekler.
     *
     * @param text Çevrilecek metin
     * @param onSuccess Başarılı çeviri sonucunu döndüren callback
     * @param onError Hata oluştuğunda tetiklenen callback
     */
    fun translate(
        text: String,
        onSuccess: (String) -> Unit,
        onError: (Exception) -> Unit = {}
    ) {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) {
            onSuccess("")
            return
        }

        // 1. Önbellek kontrolü
        if (translationCache.containsKey(trimmedText)) {
            val cachedResult = translationCache[trimmedText].orEmpty()
            onSuccess(cachedResult)
            return
        }

        // 2. Önbellekte yoksa ML Kit ile çevir ve önbelleğe ekle
        translator.translate(trimmedText)
            .addOnSuccessListener { translatedText ->
                translationCache[trimmedText] = translatedText
                onSuccess(translatedText)
            }
            .addOnFailureListener { exception ->
                onError(exception)
            }
    }

    /**
     * Coroutines (suspend) tabanlı çeviri fonksiyonu.
     * ViewModel veya Service içinde Dispatchers.IO veya CoroutineScope ile doğrudan çağrılabilir.
     *
     * @param text Çevrilecek metin
     * @return Çevrilmiş metin
     */
    suspend fun translate(text: String): String {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) return ""

        // 1. Önbellek kontrolü
        if (translationCache.containsKey(trimmedText)) {
            return translationCache[trimmedText].orEmpty()
        }

        // 2. Önbellekte yoksa ML Kit ile çevir ve önbelleğe ekle
        return suspendCancellableCoroutine { continuation ->
            translator.translate(trimmedText)
                .addOnSuccessListener { translatedText ->
                    translationCache[trimmedText] = translatedText
                    if (continuation.isActive) {
                        continuation.resume(translatedText)
                    }
                }
                .addOnFailureListener { exception ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(exception)
                    }
                }
        }
    }

    /**
     * Önbelleği temizler.
     */
    fun clearCache() {
        translationCache.clear()
    }

    /**
     * Önbellekte kaç adet çeviri tutulduğunu döndürür.
     */
    fun getCacheSize(): Int = translationCache.size

    /**
     * Önbelleğin belirli bir anahtarı içerip içermediğini kontrol eder.
     */
    fun isCached(text: String): Boolean = translationCache.containsKey(text.trim())

    /**
     * Çevirici nesnesiyle iş bittiğinde kaynakları serbest bırakmak için kapatır.
     */
    fun close() {
        translator.close()
    }
}
