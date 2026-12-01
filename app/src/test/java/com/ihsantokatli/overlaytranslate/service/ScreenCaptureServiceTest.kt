package com.ihsantokatli.overlaytranslate.service

import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Surface
import com.ihsantokatli.overlaytranslate.overlay.OverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.util.ReflectionHelpers

/**
 * Exercises the real service, receiver, notifications and coroutine cancellation. Only the three
 * capture framework objects are replaced: these tests need neither a screen-sharing prompt nor
 * ML Kit model downloads or native graphics support on the host operating system.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [CaptureReaderShadow::class, CaptureDisplayShadow::class, CaptureProjectionShadow::class]
)
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ScreenCaptureServiceTest {
    private lateinit var service: ScreenCaptureService
    private lateinit var power: ShadowPowerManager
    private lateinit var notifications: NotificationManager
    private lateinit var reader: ImageReader
    private lateinit var display: VirtualDisplay
    private lateinit var projection: MediaProjection
    private lateinit var readerShadow: CaptureReaderShadow
    private lateinit var displayShadow: CaptureDisplayShadow
    private lateinit var projectionShadow: CaptureProjectionShadow

    @Before
    fun setUp() {
        service = Robolectric.buildService(ScreenCaptureService::class.java).create().get()
        power = shadowOf(service.getSystemService(PowerManager::class.java))
        power.setIsPowerSaveMode(false)
        notifications = service.getSystemService(NotificationManager::class.java)
        shadowOf(notifications).setNotificationsEnabled(true)
        setField("overlayManager", OverlayManager(service))
        setField("modelStatus", "Hazır")

        reader = Shadow.newInstanceOf(ImageReader::class.java)
        readerShadow = Shadow.extract(reader)
        display = Shadow.newInstanceOf(VirtualDisplay::class.java)
        displayShadow = Shadow.extract(display)
        projection = Shadow.newInstanceOf(MediaProjection::class.java)
        projectionShadow = Shadow.extract(projection)
        reader.setOnImageAvailableListener({}, Handler(Looper.getMainLooper()))
        display.surface = reader.surface
        projection.registerCallback(projectionCallback(), Handler(Looper.getMainLooper()))
        setField("imageReader", reader)
        setField("virtualDisplay", display)
        setField("mediaProjection", projection)
        setField("captureWidth", 32)
        setField("captureHeight", 32)
        setField("captureDensityDpi", 160)
        ReflectionHelpers.getStaticField<MutableStateFlow<Boolean>>(
            ScreenCaptureService::class.java, "_isRunning"
        ).value = true
        invoke("registerPowerReceiver")
        service.startForeground(
            1001,
            Notification.Builder(service, "screen_capture_channel")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        )
        idle()
    }

    @After
    fun tearDown() {
        service.onDestroy()
        idle()
    }

    @Test
    fun screenOffDetachesCaptureAndScreenOnReusesTheSession() {
        field<MutableMap<String, String>>("translationCache")["hello"] = "merhaba"

        power.turnScreenOn(false)
        idle()

        assertTrue(field("isCapturePaused"))
        assertNull(display.surface)
        assertNull(readerShadow.listener)
        assertTrue(ScreenCaptureService.isRunning.value)
        assertTrue(ScreenCaptureService.statusMessage.value!!.contains("Ekran kapalı"))
        assertEquals("Ekran çevirisi duraklatıldı", notification(1001)!!.extras.getString(Notification.EXTRA_TITLE))

        power.turnScreenOn(true)
        idle()

        assertFalse(field("isCapturePaused"))
        assertSame(display, field("virtualDisplay"))
        assertSame(reader, field("imageReader"))
        assertSame(projection, field("mediaProjection"))
        assertSame(reader.surface, display.surface)
        assertNotNull(readerShadow.listener)
        assertEquals(0, displayShadow.releaseCalls)
        assertEquals(0, readerShadow.closeCalls)
        assertEquals("merhaba", field<Map<String, String>>("translationCache")["hello"])
        assertEquals("Hazır", ScreenCaptureService.statusMessage.value)
    }

    @Test
    fun screenOnDoesNotResumeWhileBatterySaverIsEnabled() {
        power.turnScreenOn(false)
        idle()
        setBatterySaver(true)

        power.turnScreenOn(true)
        idle()

        assertTrue(field("isCapturePaused"))
        assertNull(display.surface)
        assertTrue(ScreenCaptureService.statusMessage.value!!.contains("Pil tasarrufu"))

        setBatterySaver(false)

        assertFalse(field("isCapturePaused"))
        assertSame(reader.surface, display.surface)
    }

    @Test
    fun disablingBatterySaverDoesNotResumeWhileTheScreenIsOff() {
        setBatterySaver(true)
        power.turnScreenOn(false)
        idle()

        setBatterySaver(false)

        assertTrue(field("isCapturePaused"))
        assertNull(display.surface)

        power.turnScreenOn(true)
        idle()

        assertFalse(field("isCapturePaused"))
        assertSame(reader.surface, display.surface)
    }

    @Test
    fun duplicatePowerEventsDoNotDiscardAdditionalFramesOrReleaseResources() {
        setBatterySaver(true)
        val generation = field<Long>("captureGeneration")

        setBatterySaver(true)
        service.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle()

        assertEquals(generation, field<Long>("captureGeneration"))
        assertTrue(field("isCapturePaused"))
        assertEquals(0, displayShadow.releaseCalls)
        assertEquals(0, readerShadow.closeCalls)
    }

    @Test
    fun pauseCancelsTranslationAndDiscardsPendingFramesAndTimeouts() {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val translation = Job()
        setField("translationJob", translation)
        val oldGeneration = field<Long>("captureGeneration")
        enqueueFrame(bitmap)
        val handler = field<Handler>("mainHandler")
        val finishHiding = field<Runnable>("finishHiding")
        val timeout = field<Runnable>("captureTimeout")
        handler.postDelayed(finishHiding, 120)
        handler.postDelayed(timeout, 600)

        // Deliver before the coroutine queued by trySend can consume the bitmap.
        field<BroadcastReceiver>("powerReceiver").onReceive(service, Intent(Intent.ACTION_SCREEN_OFF))
        idle()

        assertTrue(bitmap.isRecycled)
        assertTrue(translation.isCancelled)
        assertFalse(handler.hasCallbacks(finishHiding))
        assertFalse(handler.hasCallbacks(timeout))
        assertEquals("IDLE", field<Enum<*>>("captureState").name)
        assertFalse(isCurrentFrame(oldGeneration))

        field<BroadcastReceiver>("powerReceiver").onReceive(service, Intent(Intent.ACTION_SCREEN_ON))
        idle()

        assertFalse(isCurrentFrame(oldGeneration))
        assertTrue(isCurrentFrame(field("captureGeneration")))
    }

    @Test
    fun frameAlreadyDeliveredBeforePauseIsRejectedAfterRapidResume() {
        // Replace the service's only receiver with an observer of its public frame flow. This
        // isolates frame delivery from ML Kit while retaining the real channel and filtering.
        field<CoroutineScope>("scope").cancel()
        idle()
        val observerScope = CoroutineScope(Dispatchers.Main + Job())
        val delivered = mutableListOf<Bitmap>()
        observerScope.launch {
            service.frames.collect { bitmap ->
                delivered.add(bitmap)
                bitmap.recycle()
            }
        }
        idle()

        try {
            val staleBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            enqueueFrame(staleBitmap)
            // The bitmap has left the buffer, but its receiver has not run yet. Draining the
            // channel during pause alone cannot discard this frame.
            assertTrue(channel().tryReceive().isFailure)
            val receiver = field<BroadcastReceiver>("powerReceiver")
            receiver.onReceive(service, Intent(Intent.ACTION_SCREEN_OFF))
            receiver.onReceive(service, Intent(Intent.ACTION_SCREEN_ON))
            setCaptureState("PROCESSING")

            idle()

            assertTrue(staleBitmap.isRecycled)
            assertTrue(delivered.isEmpty())
            assertEquals("PROCESSING", field<Enum<*>>("captureState").name)
            assertFalse(field("isCapturePaused"))

            val freshBitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            enqueueFrame(freshBitmap)
            idle()

            assertEquals(1, delivered.size)
            assertSame(freshBitmap, delivered.single())
        } finally {
            observerScope.cancel()
        }
    }

    @Test
    fun resizeWhilePausedDefersTheLatestDimensionsWithoutReattachingCapture() {
        setBatterySaver(true)

        projectionCallback().onCapturedContentResize(1280, 720)
        projectionCallback().onCapturedContentResize(1920, 1080)
        idle()

        val pending = field<Any>("pendingCaptureSize")
        assertEquals(1920, ReflectionHelpers.getField<Int>(pending, "width"))
        assertEquals(1080, ReflectionHelpers.getField<Int>(pending, "height"))
        assertEquals(32, field<Int>("captureWidth"))
        assertEquals(32, field<Int>("captureHeight"))
        assertTrue(field("isCapturePaused"))
        assertNull(display.surface)
        assertNull(readerShadow.listener)
        assertSame(display, field("virtualDisplay"))
        assertSame(reader, field("imageReader"))
        assertEquals(0, displayShadow.releaseCalls)
        assertEquals(0, readerShadow.closeCalls)
    }

    @Test
    fun systemStopCleansUpImmediatelyAndKeepsOneActionableNotification() {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        enqueueFrame(bitmap)

        projectionCallback().onStop()
        val generationAfterStop = field<Long>("captureGeneration")
        projectionCallback().onStop()
        service.onDestroy()
        service.onDestroy()
        idle()

        assertFalse(ScreenCaptureService.isRunning.value)
        assertTrue(field("isShuttingDown"))
        assertFalse(field("powerReceiverRegistered"))
        assertNull(field("mediaProjection"))
        assertNull(field("virtualDisplay"))
        assertNull(field("imageReader"))
        assertEquals(1, displayShadow.releaseCalls)
        assertEquals(1, readerShadow.closeCalls)
        assertEquals(1, projectionShadow.unregisterCalls)
        assertEquals(0, projectionShadow.stopCalls)
        assertTrue(bitmap.isRecycled)
        assertFalse(field<CoroutineScope>("scope").coroutineContext[Job]!!.isActive)
        assertEquals(generationAfterStop, field<Long>("captureGeneration"))
        assertNull(notification(1001))
        val stopped = notification(1002)!!
        assertNotNull(stopped.contentIntent)
        assertEquals(0, stopped.flags and Notification.FLAG_ONGOING_EVENT)
        assertEquals("screen_capture_alerts", stopped.channelId)
        assertTrue(stopped.extras.getString(Notification.EXTRA_TEXT)!!.contains("yeniden izin"))
        assertTrue(ScreenCaptureService.statusMessage.value!!.contains("yeniden izin"))

        service.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        projectionCallback().onCapturedContentResize(1920, 1080)
        idle()

        assertNull(field("pendingCaptureSize"))
        assertEquals(generationAfterStop, field<Long>("captureGeneration"))
        assertSame(stopped, notification(1002))
    }

    @Test
    fun normalDestroyDoesNotWarnEvenIfAStopCallbackArrivesLate() {
        service.onDestroy()
        projectionCallback().onStop()
        service.onDestroy()
        idle()

        assertEquals(1, projectionShadow.stopCalls)
        assertEquals(1, projectionShadow.unregisterCalls)
        assertEquals(1, displayShadow.releaseCalls)
        assertEquals(1, readerShadow.closeCalls)
        assertNull(notification(1002))
        assertNull(ScreenCaptureService.statusMessage.value)
        assertFalse(ScreenCaptureService.isRunning.value)
    }

    @Test
    fun aReleaseFailureDoesNotPreventOtherCleanupOrTheWarning() {
        displayShadow.failOnRelease = true

        projectionCallback().onStop()
        idle()

        assertEquals(1, displayShadow.releaseCalls)
        assertEquals(1, readerShadow.closeCalls)
        assertNull(readerShadow.listener)
        assertFalse(field("powerReceiverRegistered"))
        assertNull(field("mediaProjection"))
        assertNotNull(notification(1002))
        assertFalse(ScreenCaptureService.isRunning.value)
    }

    @Test
    fun deniedNotificationsStillCleanUpAndExposeTheReasonInTheApp() {
        shadowOf(notifications).setNotificationsEnabled(false)

        projectionCallback().onStop()
        idle()

        assertNull(notification(1002))
        assertTrue(ScreenCaptureService.statusMessage.value!!.contains("yeniden izin"))
        assertEquals(1, readerShadow.closeCalls)
        assertFalse(ScreenCaptureService.isRunning.value)
    }

    private fun setBatterySaver(enabled: Boolean) {
        power.setIsPowerSaveMode(enabled)
        service.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
        idle()
    }

    private fun notification(id: Int): Notification? = shadowOf(notifications).getNotification(id)

    private fun projectionCallback(): MediaProjection.Callback = field("projectionCallback")

    private fun channel(): Channel<Any> = field("frameChannel")

    private fun enqueueFrame(bitmap: Bitmap) {
        val frameClass = ScreenCaptureService::class.java.declaredClasses.single {
            it.simpleName == "CapturedFrame"
        }
        val frame = frameClass.getDeclaredConstructor(Bitmap::class.java, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .newInstance(bitmap, field<Long>("captureGeneration"))
        assertTrue(channel().trySend(frame).isSuccess)
    }

    private fun setCaptureState(name: String) {
        val stateClass = ScreenCaptureService::class.java.declaredClasses.single {
            it.simpleName == "CaptureState"
        }
        setField("captureState", checkNotNull(stateClass.enumConstants).single { (it as Enum<*>).name == name })
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun <T> field(name: String): T = ReflectionHelpers.getField(service, name)

    private fun setField(name: String, value: Any) = ReflectionHelpers.setField(service, name, value)

    private fun invoke(name: String) {
        ScreenCaptureService::class.java.getDeclaredMethod(name).apply {
            isAccessible = true
        }.invoke(service)
    }

    private fun isCurrentFrame(generation: Long): Boolean =
        ScreenCaptureService::class.java.getDeclaredMethod("isCurrentFrame", Long::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(service, generation) as Boolean
}

@Implements(ImageReader::class)
class CaptureReaderShadow {
    // Identity-only object: no constructor/native surface is allocated or released.
    val outputSurface: Surface = Shadow.newInstanceOf(Surface::class.java)
    var listener: ImageReader.OnImageAvailableListener? = null
    var closeCalls = 0

    @Implementation
    fun getSurface(): Surface = outputSurface

    @Implementation
    fun setOnImageAvailableListener(listener: ImageReader.OnImageAvailableListener?, handler: Handler?) {
        this.listener = listener
    }

    @Implementation
    fun acquireLatestImage(): Image? = null

    @Implementation
    fun close() {
        closeCalls++
    }
}

@Implements(VirtualDisplay::class)
class CaptureDisplayShadow {
    private var currentSurface: Surface? = null
    var releaseCalls = 0
    var failOnRelease = false

    @Implementation
    fun setSurface(surface: Surface?) {
        currentSurface = surface
    }

    @Implementation
    fun getSurface(): Surface? = currentSurface

    @Implementation
    fun release() {
        releaseCalls++
        if (failOnRelease) throw IllegalStateException("Display was already revoked by the system")
        currentSurface = null
    }
}

@Implements(MediaProjection::class)
class CaptureProjectionShadow {
    private val callbacks = mutableSetOf<MediaProjection.Callback>()
    var unregisterCalls = 0
    var stopCalls = 0

    @Implementation
    fun registerCallback(callback: MediaProjection.Callback, handler: Handler?) {
        callbacks.add(callback)
    }

    @Implementation
    fun unregisterCallback(callback: MediaProjection.Callback) {
        unregisterCalls++
        callbacks.remove(callback)
    }

    @Implementation
    fun stop() {
        stopCalls++
        callbacks.toList().forEach { it.onStop() }
    }
}
