package com.ihsantokatli.overlaytranslate.translation

import android.app.DownloadManager
import android.content.Context
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ML Kit çeviri modellerini indirir, sorgular ve siler.
 *
 * ML Kit indirme yüzdesi bildirmiyor; `downloadModelIfNeeded` yalnızca
 * indirme bitince haber veriyor. Yüzde gösterebilmek için ML Kit'in
 * `DownloadManager` üzerinden oluşturduğu kayıt (ör. `en_tr.zip`) kısa
 * aralıklarla sorgulanır. Kayıt bulunamazsa yüzde `null` döner; arayüz bu
 * durumda belirsiz ilerleme göstergesi çizer.
 */
class TranslationModelManager(context: Context) {

    companion object {
        /** İndirme yüzdesinin ne sıklıkla okunacağı. */
        private const val PROGRESS_POLL_MS = 500L
    }

    private val appContext = context.applicationContext
    private val remoteModelManager = RemoteModelManager.getInstance()
    private val downloadManager: DownloadManager? =
        appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Dil kodu -> o dil için çalışan yüzde izleme işi. */
    private val progressTrackers = mutableMapOf<String, Job>()

    /**
     * Cihazda indirilmiş çeviri modellerinin dil kodlarını döndürür.
     * İngilizce gömülü olduğu için listede yer almaz.
     */
    fun downloadedLanguages(
        onResult: (Set<String>) -> Unit,
        onError: (Exception) -> Unit = {}
    ) {
        remoteModelManager.getDownloadedModels(TranslateRemoteModel::class.java)
            .addOnSuccessListener { models ->
                onResult(models.mapTo(mutableSetOf()) { it.language })
            }
            .addOnFailureListener { exception -> onError(exception) }
    }

    /**
     * Verilen dilin modelini indirir.
     *
     * @param onProgress 0..100 arası yüzde; henüz bilinmiyorsa `null`.
     * @param onSuccess Model indirildiğinde (veya zaten indirilmişse) çağrılır.
     * @param onFailure İndirme başarısız olduğunda çağrılır.
     */
    fun download(
        languageCode: String,
        onProgress: (Int?) -> Unit,
        onSuccess: () -> Unit,
        onFailure: (Exception) -> Unit
    ) {
        if (languageCode == TranslateLanguage.ENGLISH) {
            // İngilizce gömülü gelir; indirme isteği anlamsızdır.
            onProgress(100)
            onSuccess()
            return
        }

        cancelTracker(languageCode)
        onProgress(null)

        val tracker = scope.launch {
            while (isActive) {
                val percent = withContext(Dispatchers.IO) { queryProgress(languageCode) }
                if (percent != null) {
                    onProgress(percent)
                }
                delay(PROGRESS_POLL_MS)
            }
        }
        progressTrackers[languageCode] = tracker

        val model = TranslateRemoteModel.Builder(languageCode).build()
        val conditions = DownloadConditions.Builder().build()
        try {
            remoteModelManager.download(model, conditions)
                .addOnSuccessListener {
                    finishTracker(languageCode)
                    onProgress(100)
                    onSuccess()
                }
                .addOnFailureListener { exception ->
                    finishTracker(languageCode)
                    onFailure(exception)
                }
        } catch (exception: Exception) {
            // ML Kit çağrısı senkron hata verirse izleme işi sonsuza kadar kalmasın.
            finishTracker(languageCode)
            onFailure(exception)
        }
    }

    /** Verilen dilin indirilmiş modelini cihazdan siler. */
    fun delete(
        languageCode: String,
        onSuccess: () -> Unit,
        onFailure: (Exception) -> Unit
    ) {
        if (languageCode == TranslateLanguage.ENGLISH) {
            onFailure(IllegalStateException("Yerleşik dil modeli silinemez."))
            return
        }

        cancelTracker(languageCode)
        val model = TranslateRemoteModel.Builder(languageCode).build()
        try {
            remoteModelManager.deleteDownloadedModel(model)
                .addOnSuccessListener { onSuccess() }
                .addOnFailureListener { exception -> onFailure(exception) }
        } catch (exception: Exception) {
            onFailure(exception)
        }
    }

    /** Devam eden izleme işlerini ve coroutine kapsamını kapatır. */
    fun close() {
        progressTrackers.values.forEach { it.cancel() }
        progressTrackers.clear()
        scope.cancel()
    }

    private fun finishTracker(languageCode: String) {
        progressTrackers.remove(languageCode)?.cancel()
    }

    private fun cancelTracker(languageCode: String) {
        progressTrackers.remove(languageCode)?.cancel()
    }

    /**
     * DownloadManager kayıtlarında bu dilin model dosyasını arar ve
     * `indirilen / toplam` oranını yüzdeye çevirir.
     */
    private fun queryProgress(languageCode: String): Int? {
        val manager = downloadManager ?: return null
        val candidates = modelFileCandidates(languageCode)
        if (candidates.isEmpty()) return null

        return try {
            manager.query(DownloadManager.Query()).use { cursor ->
                val uriIndex = cursor.getColumnIndex(DownloadManager.COLUMN_URI)
                val downloadedIndex =
                    cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIndex = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                if (uriIndex < 0 || downloadedIndex < 0 || totalIndex < 0) {
                    return null
                }

                var latest: Int? = null
                while (cursor.moveToNext()) {
                    val uri = cursor.getString(uriIndex) ?: continue
                    if (candidates.none { uri.endsWith(it) }) continue

                    val total = cursor.getLong(totalIndex)
                    if (total <= 0L) continue
                    val downloaded = cursor.getLong(downloadedIndex).coerceIn(0L, total)
                    latest = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                }
                latest
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * ML Kit çeviri modelinin DownloadManager dosya adı adayları.
 * Modeller İngilizce ile eşleştirilir (ör. `en_tr.zip` veya `tr_en.zip`).
 * Yalnızca testlerden erişilebilir olması için `internal`.
 */
internal fun modelFileCandidates(languageCode: String): List<String> {
    if (languageCode == TranslateLanguage.ENGLISH) return emptyList()
    return listOf("en_$languageCode.zip", "${languageCode}_en.zip")
}
