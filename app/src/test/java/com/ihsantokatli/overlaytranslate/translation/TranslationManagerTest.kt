package com.ihsantokatli.overlaytranslate.translation

import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translator
import com.ihsantokatli.overlaytranslate.model.TextEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TranslationManagerTest {

    /**
     * Testler için kontrol edilebilir sahte (fake) Translator implementasyonu.
     */
    private class FakeTranslator(
        var translationDelayMs: Long = 0L,
        var shouldThrow: Boolean = false,
        var exceptionToThrow: Exception = RuntimeException("Çeviri hatası"),
        var downloadSuccess: Boolean = true,
        var downloadException: Exception = IOException("Ağ bağlantısı koptu")
    ) : Translator {
        var isClosed = false
        val translatedCalls = mutableListOf<String>()

        override fun translate(text: String): Task<String> {
            translatedCalls.add(text)
            if (shouldThrow) {
                return Tasks.forException(exceptionToThrow)
            }
            if (translationDelayMs > 0) {
                // Zaman aşımı simülasyonu için tamamlanmayan bir task döndür
                val deferred = CompletableDeferred<String>()
                // Tamamlanmayan Task simülasyonu
                val taskCompletionSource = com.google.android.gms.tasks.TaskCompletionSource<String>()
                Thread {
                    Thread.sleep(translationDelayMs)
                    taskCompletionSource.setResult("TR: $text")
                }.start()
                return taskCompletionSource.task
            }
            return Tasks.forResult("TR: $text")
        }

        override fun downloadModelIfNeeded(conditions: DownloadConditions): Task<Void> {
            return if (downloadSuccess) {
                Tasks.forResult(null)
            } else {
                Tasks.forException(downloadException)
            }
        }

        override fun close() {
            isClosed = true
        }
    }

    /**
     * Test yöneticisi üretici yardımcısı.
     */
    private fun createTestManager(
        fakeTranslator: FakeTranslator = FakeTranslator(),
        sourceLang: String = TranslateLanguage.ENGLISH,
        targetLang: String = TranslateLanguage.TURKISH
    ): TranslationManager {
        val manager = TranslationManager(sourceLang, targetLang)
        manager.translatorFactory = { _, _ -> fakeTranslator }
        // Başlangıçta sahte çevirici ile yeniden ilklendir
        manager.updateLanguages(sourceLang, targetLang)
        return manager
    }

    @Test
    fun testInitialStateIsIdle() {
        val manager = createTestManager()
        assertEquals(TranslationState.Idle, manager.state.value)
        assertEquals(TranslateLanguage.ENGLISH, manager.getSourceLanguage())
        assertEquals(TranslateLanguage.TURKISH, manager.getTargetLanguage())
    }

    @Test
    fun testSuccessfulTranslationUpdatesStateFlow() = runBlocking {
        val fake = FakeTranslator()
        val manager = createTestManager(fake)

        val result = manager.translate("Hello")
        assertEquals("TR: Hello", result)

        val entities = listOf(
            TextEntity("Save Game", boundingBox = Rect(0, 0, 100, 50)),
            TextEntity("Quit", boundingBox = Rect(0, 60, 100, 110))
        )

        val translatedList = manager.translateEntities(entities)
        assertEquals(2, translatedList.size)
        assertEquals("Save Game", translatedList[0].original)
        assertEquals("TR: Save Game", translatedList[0].translated)
        assertEquals(Rect(0, 0, 100, 50), translatedList[0].rect)

        assertTrue(manager.state.value is TranslationState.Success)
        val successState = manager.state.value as TranslationState.Success
        assertEquals(2, successState.itemCount)
    }

    @Test
    fun testLruCachePreventsDuplicateTranslatorCalls() = runBlocking {
        val fake = FakeTranslator()
        val manager = createTestManager(fake)

        val first = manager.translate("Settings")
        val second = manager.translate("Settings")

        assertEquals("TR: Settings", first)
        assertEquals("TR: Settings", second)
        // FakeTranslator yalnızca 1 kez çağrılmış olmalı, 2. çağrı LRU önbellekten gelmeli
        assertEquals(1, fake.translatedCalls.size)
        assertTrue(manager.isCached("Settings"))
        assertEquals(1, manager.getCacheSize())
    }

    @Test
    fun testNetworkFailureDuringModelDownloadEmitsNetworkErrorState() = runBlocking {
        val fake = FakeTranslator(
            downloadSuccess = false,
            downloadException = IOException("No internet connection - network unreachable")
        )
        val manager = createTestManager(fake)

        val downloadResult = runCatching { manager.downloadModelIfNeeded() }
        assertTrue(downloadResult.isFailure)

        val currentState = manager.state.value
        assertTrue(currentState is TranslationState.Error)
        val errorState = currentState as TranslationState.Error
        assertEquals(TranslationErrorType.NETWORK_UNAVAILABLE, errorState.errorType)
    }

    @Test
    fun testTimeoutHandlingInTranslateWithTimeout() = runBlocking {
        // 5 saniye geciken sahte çevirici (zaman aşımı simülasyonu)
        val fake = FakeTranslator(translationDelayMs = 5000L)
        val manager = createTestManager(fake)

        // 300 ms zaman aşımı ile çağır
        val result = manager.translateWithTimeout("Heavy Text Scene", timeoutMs = 300L)
        assertNull("Zaman aşımında null dönmeli", result)

        val currentState = manager.state.value
        assertTrue(currentState is TranslationState.Error)
        val errorState = currentState as TranslationState.Error
        assertEquals(TranslationErrorType.TIMEOUT, errorState.errorType)
    }

    @Test
    fun testTimeoutInTranslateEntitiesPreservesOriginalTextWithoutCrashing() = runBlocking {
        // 5 saniye geciken sahte çevirici
        val fake = FakeTranslator(translationDelayMs = 5000L)
        val manager = createTestManager(fake)

        val entities = listOf(
            TextEntity("Rapid Scene 1", boundingBox = Rect(10, 10, 50, 50)),
            TextEntity("Rapid Scene 2", boundingBox = Rect(10, 60, 50, 100))
        )

        // 250 ms zaman aşımı ile çağır
        val list = manager.translateEntities(entities, timeoutMs = 250L)

        // Akışın kopmaması için orijinal metinler korunarak liste dönmeli
        assertEquals(2, list.size)
        assertEquals("Rapid Scene 1", list[0].original)
        assertEquals("Rapid Scene 1", list[0].translated)
        assertEquals(Rect(10, 10, 50, 50), list[0].rect)

        val currentState = manager.state.value
        assertTrue(currentState is TranslationState.Error)
        val errorState = currentState as TranslationState.Error
        assertEquals(TranslationErrorType.TIMEOUT, errorState.errorType)
    }

    @Test
    fun testCancelOngoingTranslationsCancelsInFlightCallbacks() {
        val fake = FakeTranslator(translationDelayMs = 10000L)
        val manager = createTestManager(fake)

        var errorReceived: Exception? = null
        manager.translate(
            text = "Pending Text",
            onSuccess = {},
            onError = { ex -> errorReceived = ex }
        )

        manager.cancelOngoingTranslations()

        assertNotNull(errorReceived)
        assertTrue(errorReceived is java.util.concurrent.CancellationException)
    }

    @Test
    fun testFlowTranslationWithTimeoutAndChaining() = runBlocking {
        val fake = FakeTranslator()
        val manager = createTestManager(fake)

        val sourceFlow = flowOf(
            listOf(
                TextEntity("Play", boundingBox = Rect(0, 0, 50, 20)),
                TextEntity("Options", boundingBox = Rect(0, 30, 50, 50))
            )
        )

        val translatedResult = sourceFlow.translateWith(manager).first()
        assertEquals(2, translatedResult.size)
        assertEquals("TR: Play", translatedResult[0].translated)
        assertEquals("TR: Options", translatedResult[1].translated)
    }

    @Test
    fun testCloseManagerEvictsCacheAndCancelsWaiters() {
        val fake = FakeTranslator()
        val manager = createTestManager(fake)

        manager.translate("Cached", onSuccess = {})
        manager.close()

        assertTrue(fake.isClosed)
        assertEquals(0, manager.getCacheSize())
        assertEquals(TranslationState.Idle, manager.state.value)
    }
}
