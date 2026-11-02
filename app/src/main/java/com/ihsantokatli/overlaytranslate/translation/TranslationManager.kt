package com.ihsantokatli.overlaytranslate.translation

import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.ihsantokatli.overlaytranslate.model.TextEntity
import com.ihsantokatli.overlaytranslate.model.TranslatedEntity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-Device (Cihaz İçi) Çeviri Motoru Yönetici Sınıfı.
 *
 * Google ML Kit Translate kütüphanesini kullanır:
 * - En fazla 500 kayıt tutan bir LRU (Least Recently Used) önbellek barındırır.
 * - Aynı metin için eşzamanlı gelen çeviri isteklerini tek bir ML Kit çağrısında birleştirir (In-flight deduplication / Single-flight).
 * - Başarısız çeviriler önbelleğe yazılmaz; sonraki çağrıların tekrar deneyebilmesi için bekleme listesinden çıkarılır.
 * - OCR modülünden gelen Flow<List<TextEntity>> akışını dinler; UI thread'i bloklamadan (Dispatchers.Default/IO)
 *   asenkron olarak çevirir ve orijinal koordinatları koruyarak Flow<List<TranslatedEntity>> olarak Overlay modülüne sunar.
 */
class TranslationManager(
    private var sourceLanguage: String = TranslateLanguage.ENGLISH,
    private var targetLanguage: String = TranslateLanguage.TURKISH
) {

    companion object {
        /**
         * Önbellekte tutulacak maksimum çeviri sayısı.
         * Kapasite dolduğunda en eski (en az kullanılan) kayıtlar otomatik olarak çıkarılır.
         */
        const val MAX_CACHE_SIZE = 500
    }

    /**
     * Eşzamanlı istekleri yöneten callback veri sınıfı.
     */
    private class TranslationCallback(
        val onSuccess: (String) -> Unit,
        val onError: (Exception) -> Unit
    )

    // En fazla 500 kayıt tutan LRU önbellek
    private val translationCache = LruCache<String, String>(MAX_CACHE_SIZE)

    // Aynı anda çevrilmekte olan metinler ve bu metinlerin sonucunu bekleyen callback listeleri (Single-flight)
    private val inFlightRequests = mutableMapOf<String, MutableList<TranslationCallback>>()

    // Önbellek ve in-flight listesi işlemlerinin atomikliği için kilit nesnesi
    private val lock = Any()

    // ML Kit Çevirici nesnesi
    private var translator: Translator

    // Yöneticinin kapatılıp kapatılmadığını takip eden bayrak
    private var isClosed = false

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
     * Dil değiştiğinde mevcut çevirici kapatılır, yeni çevirici oluşturulur ve önbellek temizlenir.
     */
    fun updateLanguages(newSource: String, newTarget: String) {
        if (sourceLanguage != newSource || targetLanguage != newTarget) {
            val waitersToCancel: List<TranslationCallback>
            synchronized(lock) {
                translator.close()
                sourceLanguage = newSource
                targetLanguage = newTarget
                translator = createTranslator(newSource, newTarget)
                translationCache.evictAll()
                waitersToCancel = inFlightRequests.values.flatten()
                inFlightRequests.clear()
            }
            val cancelException = IllegalStateException("Dil güncellendiği için bekleyen çeviri iptal edildi.")
            for (waiter in waitersToCancel) {
                try {
                    waiter.onError(cancelException)
                } catch (_: Throwable) {}
            }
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

        val activeTranslator = synchronized(lock) { translator }
        activeTranslator.downloadModelIfNeeded(conditions)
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

            val activeTranslator = synchronized(lock) { translator }
            activeTranslator.downloadModelIfNeeded(conditions)
                .addOnSuccessListener {
                    if (continuation.isActive) continuation.resume(true)
                }
                .addOnFailureListener { exception ->
                    if (continuation.isActive) continuation.resumeWithException(exception)
                }
        }

    /**
     * Callback tabanlı çeviri fonksiyonu.
     *
     * Ortak çeviri mantığını kullanır:
     * 1. LRU önbellekte varsa hemen döner.
     * 2. Metin şu an ML Kit tarafından çevriliyorsa yeni çağrı açmaz; bu isteği bekleyenler listesine ekler.
     * 3. İlk defa isteniyorsa ML Kit çevirisini başlatır.
     * 4. Başarılı çeviriyi LRU önbelleğe yazar ve tüm bekleyenlere iletir.
     * 5. Başarısız çeviriyi önbelleğe yazmaz, bekleyenler listesinden çıkarır ve hatayı iletir.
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

        translateInternal(trimmedText, TranslationCallback(onSuccess, onError))
    }

    /**
     * Coroutines (suspend) tabanlı çeviri fonksiyonu.
     * Callback tabanlı fonksiyon ile aynı ortak LRU cache ve in-flight deduplication davranışını paylaşır.
     *
     * @param text Çevrilecek metin
     * @return Çevrilmiş metin
     */
    suspend fun translate(text: String): String {
        val trimmedText = text.trim()
        if (trimmedText.isEmpty()) return ""

        return suspendCancellableCoroutine { continuation ->
            val callback = TranslationCallback(
                onSuccess = { translatedText ->
                    if (continuation.isActive) {
                        continuation.resume(translatedText)
                    }
                },
                onError = { exception ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(exception)
                    }
                }
            )

            // Coroutine iptal edilirse bekleyenler listesinden bu callback'i çıkar
            continuation.invokeOnCancellation {
                synchronized(lock) {
                    inFlightRequests[trimmedText]?.remove(callback)
                }
            }

            translateInternal(trimmedText, callback)
        }
    }

    /**
     * OCR modülünden gelen Flow<List<TextEntity>> akışını dinler.
     * UI thread'i bloklamamak için Coroutines (Dispatchers.Default veya IO) ile asenkron çevirir.
     *
     * Her metin için öncelikle 3. haftada kurulan 500 eleman sınırlı LRU Cache kontrol edilir:
     * - Cache'te varsa anında oradan alınır (gereksiz ML Kit çağrısı yapılmaz).
     * - Yoksa ML Kit Translation ile çevrilip LRU Cache'e eklenir.
     * - Orijinal metnin Rect koordinatları korunarak TranslatedEntity(original, translated, rect)
     *   oluşturulur ve Overlay modülü için Flow olarak yayınlanır.
     *
     * @param sourceFlow OCR modülünden akan TextEntity listesi akışı
     * @param dispatcher Asenkron işlemlerin çalışacağı CoroutineDispatcher (Varsayılan: Dispatchers.Default)
     * @return Orijinal koordinatları korunmuş TranslatedEntity listelerinden oluşan Flow akışı
     */
    fun translateFlow(
        sourceFlow: Flow<List<TextEntity>>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default
    ): Flow<List<TranslatedEntity>> = sourceFlow
        .map { entities ->
            translateEntities(entities, dispatcher)
        }
        .flowOn(dispatcher)

    /**
     * translateFlow için alternatif çağırma fonksiyonu.
     */
    fun translate(
        sourceFlow: Flow<List<TextEntity>>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default
    ): Flow<List<TranslatedEntity>> = translateFlow(sourceFlow, dispatcher)

    /**
     * Verilen TextEntity listesindeki her bir metni arka planda asenkron ve eşzamanlı olarak çevirir.
     * Orijinal Rect koordinatlarını koruyarak TranslatedEntity listesi döndürür.
     *
     * @param entities Çevrilecek TextEntity listesi
     * @param dispatcher Asenkron coroutine'lerin çalışacağı CoroutineDispatcher
     * @return Orijinal koordinatları korunmuş TranslatedEntity listesi
     */
    suspend fun translateEntities(
        entities: List<TextEntity>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default
    ): List<TranslatedEntity> = withContext(dispatcher) {
        if (entities.isEmpty()) return@withContext emptyList()

        coroutineScope {
            entities.map { entity ->
                async {
                    val original = entity.originalText
                    val trimmed = original.trim()
                    val translated = if (trimmed.isEmpty()) {
                        ""
                    } else {
                        try {
                            translate(trimmed)
                        } catch (e: Exception) {
                            // Çeviri hatasında akışın kopmaması için varsa mevcut çeviri veya orijinal metin korunur
                            entity.translatedText ?: original
                        }
                    }
                    TranslatedEntity(
                        original = original,
                        translated = translated,
                        rect = entity.boundingBox
                    )
                }
            }.awaitAll()
        }
    }

    /**
     * Hem callback hem suspend fonksiyonlarının kullandığı ortak çeviri, önbellek ve birleştirme mekanizması.
     */
    private fun translateInternal(trimmedText: String, callback: TranslationCallback) {
        var cachedResult: String? = null
        var shouldStartTranslation = false
        val activeTranslator: Translator

        synchronized(lock) {
            if (isClosed) {
                callback.onError(IllegalStateException("TranslationManager kapatıldı."))
                return
            }
            activeTranslator = translator

            // 1. Önbellek kontrolü (LRU Cache)
            cachedResult = translationCache.get(trimmedText)
            if (cachedResult == null) {
                // 2. Devam eden bir istek var mı kontrolü (In-flight deduplication)
                val pending = inFlightRequests[trimmedText]
                if (pending != null) {
                    // Aynı metin şu anda çevriliyor; sonucu paylaşmak için listeye ekle
                    pending.add(callback)
                } else {
                    // Bu metin için ilk istek; listeyi oluştur ve çeviriyi başlatacak bayrağı aç
                    inFlightRequests[trimmedText] = mutableListOf(callback)
                    shouldStartTranslation = true
                }
            }
        }

        // Kilit dışı: Önbellekte varsa hemen callback'e bildir
        if (cachedResult != null) {
            try {
                callback.onSuccess(cachedResult!!)
            } catch (_: Throwable) {}
            return
        }

        // Kilit dışı: İlk istek ise ML Kit çeviri işlemini başlat
        if (shouldStartTranslation) {
            activeTranslator.translate(trimmedText)
                .addOnSuccessListener { translatedText ->
                    val waiters: List<TranslationCallback>
                    synchronized(lock) {
                        // Eğer bu işlem sürerken dil değiştiyse veya manager kapatıldıysa eski sonucu yoksay
                        if (isClosed || translator !== activeTranslator) {
                            return@addOnSuccessListener
                        }
                        // Başarılı sonucu LRU önbelleğe yaz (maks 500 kayıt)
                        translationCache.put(trimmedText, translatedText)
                        // Bekleyenler listesinden çıkar
                        waiters = inFlightRequests.remove(trimmedText).orEmpty()
                    }
                    // Kilit dışındayken tüm bekleyenlere sonucu ilet
                    for (waiter in waiters) {
                        try {
                            waiter.onSuccess(translatedText)
                        } catch (_: Throwable) {}
                    }
                }
                .addOnFailureListener { exception ->
                    val waiters: List<TranslationCallback>
                    synchronized(lock) {
                        if (isClosed || translator !== activeTranslator) {
                            return@addOnFailureListener
                        }
                        // Başarısız çeviriler cache'e YAZILMAZ.
                        // Sonraki çağrının yeniden deneyebilmesi için istek bekleme listesinden çıkarılır.
                        waiters = inFlightRequests.remove(trimmedText).orEmpty()
                    }
                    // Kilit dışındayken tüm bekleyenlere hatayı ilet
                    for (waiter in waiters) {
                        try {
                            waiter.onError(exception)
                        } catch (_: Throwable) {}
                    }
                }
        }
    }

    /**
     * Önbelleği temizler.
     */
    fun clearCache() {
        synchronized(lock) {
            translationCache.evictAll()
        }
    }

    /**
     * Önbellekte kaç adet çeviri tutulduğunu döndürür.
     */
    fun getCacheSize(): Int = synchronized(lock) {
        translationCache.size()
    }

    /**
     * Önbelleğin belirli bir anahtarı içerip içermediğini kontrol eder.
     */
    fun isCached(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return synchronized(lock) {
            translationCache.get(trimmed) != null
        }
    }

    /**
     * Çevirici nesnesiyle iş bittiğinde kaynakları serbest bırakmak için kapatır.
     */
    fun close() {
        val waitersToCancel: List<TranslationCallback>
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            translator.close()
            translationCache.evictAll()
            waitersToCancel = inFlightRequests.values.flatten()
            inFlightRequests.clear()
        }
        val cancelException = IllegalStateException("TranslationManager kapatıldı.")
        for (waiter in waitersToCancel) {
            try {
                waiter.onError(cancelException)
            } catch (_: Throwable) {}
        }
    }
}

/**
 * Flow<List<TextEntity>> akışı üzerinde zincirleme (chaining) çağrı için uzantı fonksiyonu.
 *
 * Örnek kullanım:
 * ocrTextEntitiesFlow
 *     .translateWith(translationManager, Dispatchers.Default)
 *     .collect { translatedList ->
 *         overlayManager.showTranslations(...)
 *     }
 */
fun Flow<List<TextEntity>>.translateWith(
    translationManager: TranslationManager,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): Flow<List<TranslatedEntity>> = translationManager.translateFlow(this, dispatcher)
