/*
 * Itur © 2025 by Max Noé <code@itur.cat>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package cat.itur.app.feature.map.ui.components.qrscan

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.common.InputImage
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class QrCameraPerformanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun measuresProviderBindingAndFramePipeline() {
        val runtime = RecordingRuntime(PROVIDER_DELAY_MILLIS)
        val lifecycleOwner = RecordingLifecycleOwner()
        val preview = AtomicReference<PreviewView>()
        instrumentation.runOnMainSync {
            lifecycleOwner.moveTo(Lifecycle.State.STARTED)
            preview.set(PreviewView(ApplicationProvider.getApplicationContext()))
        }
        val session = QrCameraSession(runtime, lifecycleOwner)

        val mainWaitNanos = AtomicLong()
        instrumentation.runOnMainSync {
            val started = SystemClock.elapsedRealtimeNanos()
            repeat(RECOMPOSITIONS) {
                session.start(preview.get()) { }
            }
            mainWaitNanos.set(SystemClock.elapsedRealtimeNanos() - started)
        }
        check(runtime.analysisProbe.await(5, TimeUnit.SECONDS)) { "Analysis executor probe timed out" }
        check(runtime.bindLatch.await(5, TimeUnit.SECONDS)) { "Camera binding timed out" }

        val analysisExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "perf-5b6b-analysis")
        }
        val decoder = RecordingDecoder(analysisExecutor)
        val delivered = AtomicInteger()
        val current = AtomicReference(true)
        val analyzer = QrFrameAnalyzer(decoder, { delivered.incrementAndGet() }, current::get)
        val frames = (1..FRAME_COUNT).map { RecordingFrame(hasImage = true) }
        val nullFrame = RecordingFrame(hasImage = false)
        val analysisThread = AtomicReference<String>()
        val analysisDone = CountDownLatch(1)
        val decodeStarted = SystemClock.elapsedRealtimeNanos()
        analysisExecutor.execute {
            analysisThread.set(Thread.currentThread().name)
            frames.forEach(analyzer::analyze)
            nullFrame.let(analyzer::analyze)
            current.set(false)
            analysisDone.countDown()
        }
        check(analysisDone.await(5, TimeUnit.SECONDS)) { "Frame submission timed out" }
        check(decoder.completed.await(5, TimeUnit.SECONDS)) { "Frame decoding timed out" }
        val firstDecodeMillis = (decoder.firstDecodeNanos.get() - decodeStarted) / NANOS_PER_MILLI

        val closedFrames = frames.sumOf { it.closeCount.get() } + nullFrame.closeCount.get()
        check(runtime.providerCount.get() == 1)
        check(runtime.prepareCount.get() == 1)
        check(runtime.bindCount.get() == 1)
        check(closedFrames == frames.size + 1)
        check(delivered.get() == 0) { "A stale decoded frame was delivered" }
        check(runtime.preparationThread.get() != "main")
        check(runtime.analysisThread.get() != "main")
        Log.i(
            TAG,
            "PERF_5B6B_METRICS " +
                "main_thread_wait_ms=${format(mainWaitNanos.get() / NANOS_PER_MILLI)} " +
                "provider_count=${runtime.providerCount.get()} " +
                "prepare_count=${runtime.prepareCount.get()} " +
                "bind_count=${runtime.bindCount.get()} " +
                "frame_count=${frames.size + 1} " +
                "decode_count=${decoder.processCount.get()} " +
                "close_count=$closedFrames " +
                "callback_count=${delivered.get()} " +
                "first_decode_ms=${format(firstDecodeMillis)} " +
                "preparation_thread=${runtime.preparationThread.get()} " +
                "session_analysis_thread=${runtime.analysisThread.get()} " +
                "frame_analysis_thread=${analysisThread.get()}",
        )

        instrumentation.runOnMainSync(session::dispose)
        val analyzerClosed = CountDownLatch(1)
        analysisExecutor.execute { analyzer.close(analyzerClosed::countDown) }
        check(analyzerClosed.await(5, TimeUnit.SECONDS)) { "Analyzer close timed out" }
        analysisExecutor.shutdown()
        runtime.close()
    }

    @Test
    fun cancellationBeforeProviderReadinessNeverBinds() {
        val runtime = RecordingRuntime(PROVIDER_DELAY_MILLIS * 4)
        val owner = RecordingLifecycleOwner()
        val preview = AtomicReference<PreviewView>()
        instrumentation.runOnMainSync {
            owner.moveTo(Lifecycle.State.STARTED)
            preview.set(PreviewView(ApplicationProvider.getApplicationContext()))
        }
        val session = QrCameraSession(runtime, owner)
        instrumentation.runOnMainSync {
            session.start(preview.get()) { error("Cancelled scanner delivered a result") }
            session.dispose()
        }

        check(runtime.providerCallback.await(5, TimeUnit.SECONDS)) { "Provider callback timed out" }
        check(runtime.bindCount.get() == 0)
        check(runtime.camera.closeLatch.await(5, TimeUnit.SECONDS)) { "Cancelled camera close timed out" }
        runtime.close()
    }

    @Test
    fun rotationAndReopenEachBindOnlyOnce() {
        repeat(2) {
            val runtime = RecordingRuntime(0)
            val owner = RecordingLifecycleOwner()
            val preview = AtomicReference<PreviewView>()
            instrumentation.runOnMainSync {
                owner.moveTo(Lifecycle.State.STARTED)
                preview.set(PreviewView(ApplicationProvider.getApplicationContext()))
            }
            val session = QrCameraSession(runtime, owner)
            instrumentation.runOnMainSync {
                repeat(RECOMPOSITIONS) { session.start(preview.get()) {} }
            }
            check(runtime.bindLatch.await(5, TimeUnit.SECONDS)) { "Camera binding timed out" }
            check(runtime.bindCount.get() == 1)
            instrumentation.runOnMainSync(session::dispose)
            check(runtime.camera.closeLatch.await(5, TimeUnit.SECONDS)) { "Camera close timed out" }
            check(runtime.unbindCount.get() == 1)
            runtime.close()
        }
    }

    private class RecordingLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle = registry

        fun moveTo(state: Lifecycle.State) {
            registry.currentState = state
        }
    }

    private class RecordingRuntime(providerDelayMillis: Long) : QrCameraRuntime {
        private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
        private val request = DelayedProviderRequest(scheduler, providerDelayMillis)
        val camera = RecordingCamera()
        override val mainExecutor: Executor = ContextCompat.getMainExecutor(
            ApplicationProvider.getApplicationContext(),
        )
        val providerCount = AtomicInteger()
        val prepareCount = AtomicInteger()
        val bindCount = AtomicInteger()
        val unbindCount = AtomicInteger()
        val preparationThread = AtomicReference<String>()
        val analysisThread = AtomicReference<String>()
        val analysisProbe = CountDownLatch(1)
        val bindLatch = CountDownLatch(1)
        val providerCallback = request.callbackDispatched

        override fun requestProvider(): QrCameraProviderRequest {
            providerCount.incrementAndGet()
            return request
        }

        override fun prepare(
            analysisExecutor: Executor,
            onScanSuccess: (String) -> Unit,
            isCurrent: () -> Boolean,
        ): QrPreparedCamera {
            prepareCount.incrementAndGet()
            preparationThread.set(Thread.currentThread().name)
            analysisThread.set(Thread.currentThread().name)
            analysisProbe.countDown()
            return camera
        }

        override fun bind(
            provider: QrCameraProvider,
            lifecycleOwner: LifecycleOwner,
            camera: QrPreparedCamera,
            previewView: PreviewView,
        ) {
            bindCount.incrementAndGet()
            bindLatch.countDown()
        }

        override fun unbind(provider: QrCameraProvider, camera: QrPreparedCamera) {
            camera.stopAnalysis()
            unbindCount.incrementAndGet()
        }

        fun close() = scheduler.shutdownNow()
    }

    private class DelayedProviderRequest(
        private val scheduler: ScheduledExecutorService,
        private val delayMillis: Long,
    ) : QrCameraProviderRequest {
        private val ready = CountDownLatch(1)
        private val provider = object : QrCameraProvider {}
        val callbackDispatched = CountDownLatch(1)

        init {
            scheduler.schedule(ready::countDown, delayMillis, TimeUnit.MILLISECONDS)
        }

        override fun await(): QrCameraProvider {
            check(ready.await(5, TimeUnit.SECONDS)) { "Provider timed out" }
            return provider
        }

        override fun onReady(
            executor: Executor,
            onSuccess: (QrCameraProvider) -> Unit,
            onFailure: (Throwable) -> Unit,
        ) {
            scheduler.schedule(
                {
                    executor.execute {
                        runCatching { onSuccess(provider) }
                            .onFailure(onFailure)
                        callbackDispatched.countDown()
                    }
                },
                delayMillis,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private class RecordingCamera : QrPreparedCamera {
        val closeLatch = CountDownLatch(1)

        override fun stopAnalysis() = Unit

        override fun close(onClosed: () -> Unit) {
            onClosed()
            closeLatch.countDown()
        }
    }

    private class RecordingFrame(hasImage: Boolean) : QrFrame {
        private val input = if (hasImage) {
            InputImage.fromBitmap(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888), 0)
        } else {
            null
        }
        val closeCount = AtomicInteger()

        override fun inputImage(): InputImage? = input

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class RecordingDecoder(private val executor: Executor) : QrDecoder {
        val processCount = AtomicInteger()
        val completed = CountDownLatch(FRAME_COUNT)
        val firstDecodeNanos = AtomicLong()

        override fun process(
            frame: QrFrame,
            onSuccess: (String?) -> Unit,
            onComplete: () -> Unit,
        ) {
            processCount.incrementAndGet()
            executor.execute {
                firstDecodeNanos.compareAndSet(0L, SystemClock.elapsedRealtimeNanos())
                onSuccess("https://itur.cat/a/test")
                onComplete()
                completed.countDown()
            }
        }

        override fun close() = Unit
    }

    companion object {
        private const val TAG = "PERF-5B6B"
        private const val PROVIDER_DELAY_MILLIS = 75L
        private const val RECOMPOSITIONS = 4
        private const val FRAME_COUNT = 12
        private const val NANOS_PER_MILLI = 1_000_000.0

        private fun format(value: Double): String = String.format(Locale.US, "%.3f", value)
    }
}
