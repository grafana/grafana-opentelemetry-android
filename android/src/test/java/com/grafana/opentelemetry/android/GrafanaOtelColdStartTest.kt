package com.grafana.opentelemetry.android

import io.mockk.every
import io.mockk.mockk
import io.opentelemetry.android.Incubating
import io.opentelemetry.android.IncubatingOpenTelemetryRum
import io.opentelemetry.android.OpenTelemetryRum
import io.opentelemetry.android.agent.dsl.DiskBufferingConfigurationSpec
import io.opentelemetry.android.internal.services.Services
import io.opentelemetry.android.internal.services.applifecycle.AppLifecycle
import io.opentelemetry.android.session.Session
import io.opentelemetry.android.session.SessionObserver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@OptIn(Incubating::class, ExperimentalGrafanaOtelApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 35])
class GrafanaOtelColdStartTest {
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @Before
    fun setUp() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        val services = mockk<Services>(relaxed = true)
        every { services.appLifecycle } returns mockk<AppLifecycle>(relaxed = true)
        every { services.visibleScreenTracker } returns mockk(relaxed = true)
        Services.set(services)
    }

    @After
    fun tearDown() {
        Services.set(null)
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
    }

    @Test
    fun `cold start links the previous session and keeps its process buffer directory`() {
        val application = RuntimeEnvironment.getApplication()
        val processName = application.applicationInfo.processName
        val key = MessageDigest.getInstance("SHA-256")
            .digest(processName.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val root = File(application.noBackupFilesDir, "grafana-sessions")
        root.mkdirs()
        val record = File(root, "$key.json")
        val previousId = "a".repeat(32)
        record.writeText("""{"version":1,"id":"$previousId","startTimestamp":100}""")
        var observedPrevious: String? = null
        val observer = object : SessionObserver {
            override fun onSessionStarted(newSession: Session, previousSession: Session) {
                observedPrevious = previousSession.id
            }

            override fun onSessionEnded(session: Session) = Unit
        }
        lateinit var disk: DiskBufferingConfigurationSpec
        val cacheSize = 7 * 1024 * 1024
        val rum = GrafanaOtel.initialize(
            application,
            GrafanaOtelConfiguration("http://127.0.0.1:4318", "cold-start-test", diskBufferingEnabled = false),
        ) {
            session { observers(observer) }
            diskBuffering {
                disk = this
                telemetryStorageDir = File(application.cacheDir, "caller-buffer")
                maxCacheSize = cacheSize
            }
        }
        try {
            assertEquals(File(application.cacheDir, "grafana-signals/$key"), disk.telemetryStorageDir)
            assertEquals(cacheSize, disk.maxCacheSize)
            val first = rum.sessionProvider.getSessionId()
            assertNotEquals(previousId, first)
            assertEquals(previousId, observedPrevious)
            val incubating = rum as? IncubatingOpenTelemetryRum
            assertTrue(incubating != null)
            assertTrue(incubating!!.startNewSession())
            assertNotEquals(first, rum.sessionProvider.getSessionId())
            assertEquals(first, observedPrevious)
        } finally {
            rum.shutdown()
        }
    }

    @Test
    fun `unsupported rum implementations do not expose manual reset`() {
        val unsupported = mockk<OpenTelemetryRum>()
        assertNull(unsupported as? IncubatingOpenTelemetryRum)
    }
}
