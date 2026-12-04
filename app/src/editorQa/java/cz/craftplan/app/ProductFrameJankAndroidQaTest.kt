package cz.craftplan.app

import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class ProductFrameJankAndroidQaTest {
    @Test
    fun samplesAnActualLateAndroidFrameOnlyWhileRecording() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("craftplanDisposableQa") == "true")
        check(Build.HARDWARE in setOf("ranchu", "goldfish") && BuildConfig.DEBUG && BuildConfig.ENABLE_STRESS_TOOLS)
        val app = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        var subscription: AutoCloseable? = null
        try {
            val delivered = CountDownLatch(1)
            val warm = CountDownLatch(1)
            val offDrawn = CountDownLatch(1)
            val onDrawn = CountDownLatch(1)
            val detachedDrawn = CountDownLatch(1)
            val samples = AtomicInteger()
            val samplesAtDetach = AtomicInteger()
            var recording = false
            lateinit var view: View
            var controlledDraw: CountDownLatch? = null
            instrumentation.runOnMainSync {
                view = object : View(activity) {
                    override fun onDraw(canvas: Canvas) {
                        val target = controlledDraw
                        if (target != null) {
                            controlledDraw = null
                            // Debug QA, disposable emulator only. Delays a real window frame.
                            SystemClock.sleep(120)
                            target.countDown()
                        }
                        canvas.drawColor(Color.WHITE)
                        warm.countDown()
                    }
                }
                activity.addContentView(view, ViewGroup.LayoutParams(100, 100))
            }
            assertTrue("warm frame", warm.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                val sampler = ProductFrameJankSampler(System.nanoTime())
                sampler.markSaving(true, System.nanoTime())
                subscription = checkNotNull(observeProductLateFrames(
                    activity.window, sampler, isRecording = { recording && onDrawn.count == 0L },
                ) { event, _, timing ->
                    if (event == ProductEditorDiagnosticBuffer.Event.FRAME_LATE_DURING_SAVE) {
                        assertTrue(timing.deadlineNanos > 0)
                        assertTrue(timing.durationNanos > timing.deadlineNanos)
                        assertEquals(timing.durationNanos - timing.deadlineNanos, timing.overrunNanos)
                        samples.incrementAndGet()
                        delivered.countDown()
                    }
                })
                controlledDraw = offDrawn
                view.invalidate()
            }
            assertTrue("slow frame while OFF", offDrawn.await(5, TimeUnit.SECONDS))
            SystemClock.sleep(350)
            assertEquals(0, samples.get())
            instrumentation.runOnMainSync {
                recording = true
                // Focused phase: one invalidation and one actual Draw with a delay.
                controlledDraw = onDrawn
                view.invalidate()
            }
            assertTrue("slow frame while ON", onDrawn.await(5, TimeUnit.SECONDS))
            assertTrue("real Android frame-deadline miss recorded", delivered.await(5, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                subscription?.close()
                samplesAtDetach.set(samples.get())
                controlledDraw = detachedDrawn
                view.invalidate()
            }
            assertTrue("slow frame after detach", detachedDrawn.await(5, TimeUnit.SECONDS))
            SystemClock.sleep(350)
            assertEquals("detached monitor cannot report", samplesAtDetach.get(), samples.get())
        } finally {
            instrumentation.runOnMainSync {
                subscription?.close()
                activity.finish()
            }
            instrumentation.waitForIdleSync()
        }
    }
}
