package com.grafana.opentelemetry.android

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.FrameMetrics
import android.view.View
import android.view.Window
import io.mockk.every
import io.mockk.mockk
import io.opentelemetry.android.OpenTelemetryRum
import io.opentelemetry.android.session.Session
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.Clock
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class NativeFrameReportingTest {
    private val events = mutableListOf<LogRecordData>()
    private val listeners = mutableListOf<Window.OnFrameMetricsAvailableListener>()
    private val handlers = mutableListOf<Handler>()
    private val session = FrameSession()
    private lateinit var reporting: NativeFrameReporting
    private lateinit var logs: SdkLoggerProvider
    private lateinit var activity: Activity
    private lateinit var window: Window
    private var currentSession = "first"
    private lateinit var screen: String

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        activity = mockk<Activity>()
        window = mockk<Window>()
        val decor = mockk<View>(relaxed = true)
        every { activity.window } returns window
        every { window.decorView } returns decor
        every { decor.hasWindowFocus() } returns true
        every { decor.isHardwareAccelerated } returns true
        every { window.addOnFrameMetricsAvailableListener(any(), any<Handler>()) } answers {
            listeners.add(firstArg())
            handlers.add(secondArg())
            Unit
        }
        every { window.removeOnFrameMetricsAvailableListener(any()) } returns Unit
        screen = activity.javaClass.simpleName

        val exporter = object : LogRecordExporter {
            override fun export(records: Collection<LogRecordData>): CompletableResultCode {
                events.addAll(records)
                return CompletableResultCode.ofSuccess()
            }
            override fun flush() = CompletableResultCode.ofSuccess()
            override fun shutdown() = CompletableResultCode.ofSuccess()
        }
        logs = SdkLoggerProvider.builder().addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter)).build()
        val rum = mockk<OpenTelemetryRum>()
        every { rum.openTelemetry } returns OpenTelemetrySdk.builder().setLoggerProvider(logs).build()
        every { rum.clock } returns Clock.getDefault()
        every { rum.sessionProvider.getSessionId() } answers { currentSession }
        setSession(currentSession)
        reporting = NativeFrameReporting(app, rum, session) { screen }
    }

    @After fun close() {
        reporting.close()
        logs.shutdown()
    }

    private fun setSession(id: String) {
        val next = mockk<Session>()
        every { next.id } returns id
        currentSession = id
        session.onSessionStarted(next, mockk())
    }

    private fun deliver(callback: Window.OnFrameMetricsAvailableListener, start: Long, duration: Long, drops: Int = 0, drainMain: Boolean = true) {
        val metrics = mockk<FrameMetrics>()
        every { metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP) } returns start
        every { metrics.getMetric(FrameMetrics.TOTAL_DURATION) } returns duration
        callback.onFrameMetricsAvailable(window, metrics, drops)
        if (drainMain) shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `frame reports can be collected while the main looper is blocked`() {
        reporting.onActivityResumed(activity)
        assertNotSame(Looper.getMainLooper(), handlers.single().looper)
    }

    @Test fun `completed windows queued before pause or session rotation are not exported`() {
        reporting.onActivityResumed(activity)
        fun queueWindow() {
            val start = System.nanoTime()
            val callback = listeners.last()
            val handler = handlers.last()
            handler.post {
                deliver(callback, start, 20_000_000, drainMain = false)
                deliver(callback, start + 31_000_000_000, 1, drainMain = false)
            }
            shadowOf(handler.looper).idle()
            assertTrue(events.isEmpty())
        }

        queueWindow()
        reporting.onActivityPaused(activity)
        reporting.onActivityResumed(activity)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.isEmpty())
        queueWindow()
        setSession("next")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(events.isEmpty())
        val thread = handlers.last().looper.thread
        reporting.close()
        thread.join(3_000)
        assertFalse("Frame delivery thread survived shutdown", thread.isAlive)
    }

    @Test fun `late callback after pause or shutdown cannot contaminate the new registration`() {
        reporting.onActivityResumed(activity)
        val old = listeners.single()
        reporting.onActivityPaused(activity)
        reporting.onActivityResumed(activity)
        val current = listeners.last()
        assertNotSame(old, current)
        val start = System.nanoTime()
        deliver(current, start, 16_000_001)
        deliver(old, start + 300_000_000, 900_000_000, 9)
        deliver(current, start + 31_000_000_000, 1)
        assertEquals(listOf("app.jank", "faro.jank.coverage"), events.map { it.eventName })
        val slow = events.first().attributes
        val frozen = events.last().attributes
        assertEquals(1L, slow.get(AttributeKey.longKey("app.jank.frame_count")))
        assertEquals(0L, frozen.get(AttributeKey.longKey("app.jank.frame_count")))
        assertEquals(1L, frozen.get(AttributeKey.longKey("faro.jank.total_frames")))
        assertEquals(0.000000001, slow.get(AttributeKey.doubleKey("faro.jank.delay"))!!, 0.0)
        assertEquals(0.016000001, slow.get(AttributeKey.doubleKey("faro.jank.max_duration"))!!, 0.0)
        assertNull(frozen.get(AttributeKey.doubleKey("faro.jank.max_duration")))
        assertEquals(0.7, slow.get(AttributeKey.doubleKey("faro.jank.threshold_max"))!!, 0.0)
        assertNull(frozen.get(AttributeKey.doubleKey("faro.jank.threshold_max")))
        assertEquals(events.first().timestampEpochNanos, events.last().timestampEpochNanos)
        assertEquals(screen, slow.get(AttributeKey.stringKey("app.screen.name")))
        assertEquals("first", slow.get(AttributeKey.stringKey("session.id")))
        assertEquals(slow.get(AttributeKey.stringKey("faro.jank.window_id")),
            frozen.get(AttributeKey.stringKey("faro.jank.window_id")))
        reporting.close()
        deliver(current, start + 65_000_000_000, 900_000_000)
        assertEquals(2, events.size)
    }

    @Test fun `session rotation and unavailable screen abandon pending counts`() {
        reporting.onActivityResumed(activity)
        val current = listeners.single()
        deliver(current, System.nanoTime(), 900_000_000)
        setSession("next")
        val rotatedStart = System.nanoTime()
        deliver(current, rotatedStart, 1)
        screen = "unknown"
        deliver(current, rotatedStart + 31_000_000_000, 1)
        assertTrue(events.isEmpty())

        // The first callback for the recovered screen can carry a frame that already ended.
        val delayedEnd = System.nanoTime() - 1
        screen = activity.javaClass.simpleName
        deliver(current, delayedEnd - 900_000_000, 900_000_000)
        assertTrue(events.isEmpty())

        val recoveredStart = System.nanoTime()
        deliver(current, recoveredStart, 1)
        deliver(current, recoveredStart + 31_000_000_000, 1)
        assertEquals(2, events.size)
        assertTrue(events.all { it.eventName == "faro.jank.coverage" })
        assertTrue(events.all { it.attributes.get(AttributeKey.stringKey("session.id")) == "next" })
        assertTrue(events.all { it.attributes.get(AttributeKey.longKey("faro.jank.total_frames")) == 1L })
    }
}
