package com.ihsantokatli.overlaytranslate.translation

import android.util.LruCache
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.ihsantokatli.overlaytranslate.model.TextEntity
import com.ihsantokatli.overlaytranslate.model.TranslatedEntity
import com.ihsantokatli.overlaytranslate.model.toTranslatedEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-Device (Cihaz İçi) Çeviri Motoru Yönetici Sınıfı.
 *
 * Bilal Tekin - Görev 3 Kapsamında Geliştirilen Yetenekler:
 * - Çeviri Hata Dayanıklılığı: Seçili dil paketi cihazda yoksa veya indirme esnasında ağ koparsa
 *   uygulamanın çökmesini önler, anlamlı StateFlow (TranslationState) ile arayüzü bilgilendirir.
 * - Model Depolama Yönetimi: Kullanılmayan eski çevrimdışı dil modellerini silerek (deleteDownloadedModel / clearUnusedModels)
 *   cihazda depolama alanı açar.
 * - Zaman Aşımı ve Sahne Geçiş Koruması: Yoğun sahne geçişlerinde paralel çevirilerin ve LRU Cache'in
 *   belleği zorlamaması için withTimeoutOrNull ve cancelOngoingTranslations mekanizmalarıyla kontrollü çalışır.
 * - Kesintisiz Flow<List<TranslatedEntity>> Akışı: Hata durumunda dahi akış kopmaz; orijinal metinler
 *   korunarak kullanıcıya kesintisiz aktarılır.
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

        /**
         * Yoğun sahne geçişlerinde veya tekil çevirilerde varsayılan zaman aşımı süresi (milisaniye).
         */
        const val DEFAULT_TRANSLATION_TIMEOUT_MS = 2500L
    }

    /**
     * Eşzamanlı istekleri yöneten callback veri sınıfı.
     */
    private class TranslationCallback(
        val onSuccess: (String) -> Unit,
        val onError: (Exception) -> Unit
    )

    // Testlerde ve özel senaryolarda bağımlılık enjeksiyonu ve mocklama için sağlayıcılar
    internal var modelManagerProvider: () -> RemoteModelManager = { RemoteModelManager.getInstance() }
    internal var translatorFactory: (String, String) -> Translator = { source, target ->
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(source)
            .setTargetLanguage(target)
            .build()
        Translation.getClient(options)
    }

    // Arayüze anlamlı durum ve hata akışı sağlayan StateFlow
    private val _state = MutableStateFlow<TranslationState>(TranslationState.Idle)
    val state: StateFlow<TranslationState> = _state.asStateFlow()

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
        translator = translatorFactory(sourceLanguage, targetLanguage)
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
                translator = translatorFactory(newSource, newTarget)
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
            _state.value = TranslationState.Idle
        }
    }

    /**
     * Mevcut kaynak dil kodunu döner.
     */
    fun getSourceLanguage(): String = synchronized(lock) { sourceLanguage }

    /**
     * Mevcut hedef dil kodunu döner.
     */
    fun getTargetLanguage(): String = synchronized(lock) { targetLanguage }

    // =========================================================================
    // 1. MODEL YÖNETİMİ & HATA DAYANIKLILIĞI (MODEL STORAGE & ERROR RESILIENCE)
    // =========================================================================

    /**
     * Belirli bir dil paketinin cihazda indirilmiş olup olmadığını kontrol eder.
     *
     * @param languageCode Kontrol edilecek dil kodu (Örn: TranslateLanguage.TURKISH)
     * @return Model indirilmişse true, aksi halde false
     */
    suspend fun isModelDownloaded(languageCode: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            try {
                val model = TranslateRemoteModel.Builder(languageCode).build()
                val activeModelManager = modelManagerProvider()
                activeModelManager.isModelDownloaded(model)
                    .addOnSuccessListener { isDownloaded ->
                        if (continuation.isActive) continuation.resume(isDownloaded)
                    }
                    .addOnFailureListener { _ ->
                        if (continuation.isActive) continuation.resume(false)
                    }
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resume(false)
            }
        }

    /**
     * Hem kaynak hem hedef dil modellerinin cihazda mevcut olup olmadığını denetler.
     */
    suspend fun areModelsDownloaded(): Boolean {
        val src = isModelDownloaded(sourceLanguage)
        val tgt = isModelDownloaded(targetLanguage)
        return src && tgt
    }

    /**
     * Dil modellerinin varlığını kontrol eder; eksik olanları ağdan indirir.
     * Ağ kesintisi veya hata durumunda uygulamanın çökmesini engeller ve StateFlow'a
     * anlamlı hata yayınlar.
     *
     * @param requireWifi Sadece Wi-Fi ile mi indirilsin?
     * @return Başarılı ise Result.success(true), aksi halde Result.failure(exception)
     */
    suspend fun ensureModelsAvailable(requireWifi: Boolean = false): Result<Boolean> {
        try {
            _state.value = TranslationState.CheckingModel(targetLanguage)
            val targetDownloaded = isModelDownloaded(targetLanguage)
            val sourceDownloaded = isModelDownloaded(sourceLanguage)

            if (!targetDownloaded || !sourceDownloaded) {
                val missingLang = if (!targetDownloaded) targetLanguage else sourceLanguage
                _state.value = TranslationState.DownloadingModel(
                    missingLang,
                    "Dil modeli indiriliyor ($missingLang)..."
                )
                downloadModelIfNeeded(requireWifi)
            }
            _state.value = TranslationState.Ready(sourceLanguage, targetLanguage)
            return Result.success(true)
        } catch (e: Exception) {
            val errorType = parseErrorType(e)
            _state.value = TranslationState.Error(
                errorType = errorType,
                message = "Dil modeli hazır hale getirilemedi: ${e.localizedMessage ?: e.message}",
                throwable = e
            )
            return Result.failure(e)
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
        _state.value = TranslationState.DownloadingModel(targetLanguage)
        val conditionsBuilder = DownloadConditions.Builder()
        if (requireWifi) {
            conditionsBuilder.requireWifi()
        }
        val conditions = conditionsBuilder.build()

        val activeTranslator = synchronized(lock) { translator }
        activeTranslator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                _state.value = TranslationState.Ready(sourceLanguage, targetLanguage)
                onSuccess()
            }
            .addOnFailureListener { exception ->
                val errorType = parseErrorType(exception)
                _state.value = TranslationState.Error(
                    errorType = errorType,
                    message = "Çeviri modeli indirilemedi ($targetLanguage): ${exception.localizedMessage ?: exception.message}",
                    throwable = exception
                )
                onFailure(exception)
            }
    }

    /**
     * Coroutine uyumlu model indirme metodu.
     * İndirme sırasında internet kesilirse uygulamayı çökertmeden StateFlow üzerinden hata iletir.
     */
    suspend fun downloadModelIfNeeded(requireWifi: Boolean = false): Boolean {
        _state.value = TranslationState.DownloadingModel(targetLanguage)
        return suspendCancellableCoroutine { continuation ->
            val conditionsBuilder = DownloadConditions.Builder()
            if (requireWifi) {
                conditionsBuilder.requireWifi()
            }
            val conditions = conditionsBuilder.build()

            val activeTranslator = synchronized(lock) { translator }
            activeTranslator.downloadModelIfNeeded(conditions)
                .addOnSuccessListener {
                    _state.value = TranslationState.Ready(sourceLanguage, targetLanguage)
                    if (continuation.isActive) continuation.resume(true)
                }
                .addOnFailureListener { exception ->
                    val errorType = parseErrorType(exception)
                    _state.value = TranslationState.Error(
                        errorType = errorType,
                        message = "Model indirme hatası ($targetLanguage): ${exception.localizedMessage ?: exception.message}",
                        throwable = exception
                    )
                    if (continuation.isActive) continuation.resumeWithException(exception)
                }
        }
    }

    /**
     * Cihazda indirilmiş olan tüm çeviri modellerinin dil kodlarını listeler.
     */
    suspend fun getDownloadedModels(): Set<String> =
        suspendCancellableCoroutine { continuation ->
            try {
                val activeModelManager = modelManagerProvider()
                activeModelManager.getDownloadedModels(TranslateRemoteModel::class.java)
                    .addOnSuccessListener { models ->
                        val languages = models.map { it.language }.toSet()
                        if (continuation.isActive) continuation.resume(languages)
                    }
                    .addOnFailureListener { _ ->
                        if (continuation.isActive) continuation.resume(emptySet())
                    }
            } catch (e: Exception) {
                if (continuation.isActive) continuation.resume(emptySet())
            }
        }

    /**
     * Kullanılmayan veya istenmeyen bir dil modelini cihazdan silerek depolama alanı açar.
     *
     * @param languageCode Silinecek dil paketi kodu (Örn: TranslateLanguage.SPANISH)
     * @return Silme başarılı ise true, aksi halde false
     */
    suspend fun deleteDownloadedModel(languageCode: String): Boolean =
        suspendCancellableCoroutine { continuation ->
            try {
                val model = TranslateRemoteModel.Builder(languageCode).build()
                val activeModelManager = modelManagerProvider()
                activeModelManager.deleteDownloadedModel(model)
                    .addOnSuccessListener {
                        if (continuation.isActive) continuation.resume(true)
                    }
                    .addOnFailureListener { ex ->
                        _state.value = TranslationState.Error(
                            errorType = TranslationErrorType.STORAGE_ERROR,
                            message = "$languageCode dil modeli silinemedi: ${ex.localizedMessage ?: ex.message}",
                            throwable = ex
                        )
                        if (continuation.isActive) continuation.resume(false)
                    }
            } catch (e: Exception) {
                _state.value = TranslationState.Error(
                    errorType = TranslationErrorType.STORAGE_ERROR,
                    message = "$languageCode dil modeli silinirken hata oluştu: ${e.localizedMessage ?: e.message}",
                    throwable = e
                )
                if (continuation.isActive) continuation.resume(false)
            }
        }

    /**
     * deleteDownloadedModel için callback tabanlı aşırı yükleme (overload).
     */
    fun deleteDownloadedModel(
        languageCode: String,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        try {
            val model = TranslateRemoteModel.Builder(languageCode).build()
            val activeModelManager = modelManagerProvider()
            activeModelManager.deleteDownloadedModel(model)
                .addOnSuccessListener {
                    onSuccess()
                }
                .addOnFailureListener { ex ->
                    _state.value = TranslationState.Error(
                        errorType = TranslationErrorType.STORAGE_ERROR,
                        message = "$languageCode dil modeli silinemedi: ${ex.localizedMessage ?: ex.message}",
                        throwable = ex
                    )
                    onFailure(ex)
                }
        } catch (e: Exception) {
            _state.value = TranslationState.Error(
                errorType = TranslationErrorType.STORAGE_ERROR,
                message = "$languageCode dil modeli silinirken hata oluştu: ${e.localizedMessage ?: e.message}",
                throwable = e
            )
            onFailure(e)
        }
    }

    /**
     * Aktif diller haricindeki tüm eski/kullanılmayan dil modellerini silerek cihaz depolama alanı açar.
     *
     * @param keepLanguages Korunacak diller kümesi (Varsayılan: mevcut kaynak ve hedef diller)
     * @return Cihazdan başarıyla silinen dil kodlarının listesi
     */
    suspend fun clearUnusedModels(
        keepLanguages: Set<String> = setOf(sourceLanguage, targetLanguage)
    ): List<String> {
        val downloaded = getDownloadedModels()
        val toDelete = downloaded.filter { it !in keepLanguages }
        val deletedList = mutableListOf<String>()

        for (lang in toDelete) {
            val success = deleteDownloadedModel(lang)
            if (success) {
                deletedList.add(lang)
            }
        }
        return deletedList
    }

    // =========================================================================
    // 2. ÇEVİRİ, LRU ÖNBELLEK VE ZAMAN AŞIMI (TIMEOUT & IN-FLIGHT CONTROLS)
    // =========================================================================

    /**
     * Callback tabanlı çeviri fonksiyonu.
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
     * Zaman aşımı (withTimeoutOrNull) korumalı tekil metin çeviri fonksiyonu.
     * Süre dolduğunda coroutine iptal edilir, bellek zorlanmaz ve null döndürülür.
     *
     * @param text Çevrilecek metin
     * @param timeoutMs Zaman aşımı süresi (Varsayılan: DEFAULT_TRANSLATION_TIMEOUT_MS)
     * @return Başarılıysa çevrilmiş metin, zaman aşımı olduysa null
     */
    suspend fun translateWithTimeout(
        text: String,
        timeoutMs: Long = DEFAULT_TRANSLATION_TIMEOUT_MS
    ): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""

        val result = withTimeoutOrNull(timeoutMs) {
            translate(trimmed)
        }

        if (result == null) {
            _state.value = TranslationState.Error(
                errorType = TranslationErrorType.TIMEOUT,
                message = "Metin çevirisi zaman aşımına uğradı ($timeoutMs ms): $trimmed"
            )
        }
        return result
    }

    /**
     * Yoğun sahne geçişlerinde devam eden tüm in-flight çevirileri derhal iptal eder.
     * Kuyrukta bekleyen çevirilerin belleği şişirmesini önler.
     */
    fun cancelOngoingTranslations() {
        val waitersToCancel: List<TranslationCallback>
        synchronized(lock) {
            waitersToCancel = inFlightRequests.values.flatten()
            inFlightRequests.clear()
        }
        val cancelException = CancellationException("Yoğun sahne geçişi nedeniyle bekleyen çeviriler iptal edildi.")
        for (waiter in waitersToCancel) {
            try {
                waiter.onError(cancelException)
            } catch (_: Throwable) {}
        }
    }

    /**
     * OCR modülünden gelen Flow<List<TextEntity>> akışını dinler.
     *
     * Yoğun sahne geçişlerinde paralel çeviri ve LRU Cache yapısının belleği zorlamaması için:
     * - withTimeoutOrNull ile her kare/blok çevirisine zaman aşımı sınırı koyulur.
     * - Zaman aşımına uğrayan çeviriler iptal edilir, çökme engellenir.
     * - Kesintisiz akış için orijinal metinler ve koordinatlar (Rect) korunarak Flow<List<TranslatedEntity>>
     *   yayınlanır.
     *
     * @param sourceFlow OCR modülünden akan TextEntity listesi akışı
     * @param dispatcher Asenkron işlemlerin çalışacağı CoroutineDispatcher (Varsayılan: Dispatchers.Default)
     * @param timeoutMs Kare başına maksimum çeviri süresi (Varsayılan: DEFAULT_TRANSLATION_TIMEOUT_MS)
     * @return Orijinal koordinatları korunmuş TranslatedEntity listelerinden oluşan Flow akışı
     */
    fun translateFlow(
        sourceFlow: Flow<List<TextEntity>>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        timeoutMs: Long = DEFAULT_TRANSLATION_TIMEOUT_MS
    ): Flow<List<TranslatedEntity>> = sourceFlow
        .map { entities ->
            translateEntities(entities, dispatcher, timeoutMs)
        }
        .flowOn(dispatcher)

    /**
     * translateFlow için alternatif çağırma fonksiyonu.
     */
    fun translate(
        sourceFlow: Flow<List<TextEntity>>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        timeoutMs: Long = DEFAULT_TRANSLATION_TIMEOUT_MS
    ): Flow<List<TranslatedEntity>> = translateFlow(sourceFlow, dispatcher, timeoutMs)

    /**
     * Verilen TextEntity listesindeki her bir metni arka planda asenkron ve eşzamanlı olarak çevirir.
     * withTimeoutOrNull koruması sayesinde yoğun geçişlerde belleğin şişmesi ve donmalar engellenir.
     *
     * @param entities Çevrilecek TextEntity listesi
     * @param dispatcher Asenkron coroutine'lerin çalışacağı CoroutineDispatcher
     * @param timeoutMs Zaman aşımı süresi
     * @return Orijinal koordinatları korunmuş kesintisiz TranslatedEntity listesi
     */
    suspend fun translateEntities(
        entities: List<TextEntity>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        timeoutMs: Long = DEFAULT_TRANSLATION_TIMEOUT_MS
    ): List<TranslatedEntity> = withContext(dispatcher) {
        if (entities.isEmpty()) return@withContext emptyList()

        val startTime = System.currentTimeMillis()
        _state.value = TranslationState.Translating(entities.size)

        val result = withTimeoutOrNull(timeoutMs) {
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

        if (result != null) {
            val elapsed = System.currentTimeMillis() - startTime
            _state.value = TranslationState.Success(entities.size, elapsed)
            result
        } else {
            // Zaman aşımı oluştu (Yoğun sahne geçişi vb.)
            _state.value = TranslationState.Error(
                errorType = TranslationErrorType.TIMEOUT,
                message = "Yoğun sahne geçişi nedeniyle çeviri zaman aşımına uğradı ($timeoutMs ms)."
            )
            // Akışın kopmaması için güvenli fallback listesi döner
            entities.map { entity ->
                entity.toTranslatedEntity(entity.translatedText ?: entity.originalText)
            }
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
     * Hata nesnesini inceleyerek uygun TranslationErrorType değerini belirler.
     */
    private fun parseErrorType(e: Throwable): TranslationErrorType {
        val msg = e.message?.lowercase().orEmpty()
        return when {
            e is java.net.UnknownHostException ||
                e is java.io.IOException ||
                msg.contains("network") ||
                msg.contains("connection") ||
                msg.contains("connect") ||
                msg.contains("socket") -> TranslationErrorType.NETWORK_UNAVAILABLE

            msg.contains("not found") ||
                msg.contains("missing") -> TranslationErrorType.MODEL_NOT_FOUND

            msg.contains("download") -> TranslationErrorType.DOWNLOAD_FAILED

            e is CancellationException ||
                msg.contains("timeout") ||
                msg.contains("timed out") -> TranslationErrorType.TIMEOUT

            else -> TranslationErrorType.TRANSLATION_FAILED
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
        _state.value = TranslationState.Idle
    }
}

/**
 * Flow<List<TextEntity>> akışı üzerinde zincirleme (chaining) çağrı için uzantı fonksiyonu.
 */
fun Flow<List<TextEntity>>.translateWith(
    translationManager: TranslationManager,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    timeoutMs: Long = TranslationManager.DEFAULT_TRANSLATION_TIMEOUT_MS
): Flow<List<TranslatedEntity>> = translationManager.translateFlow(this, dispatcher, timeoutMs)
