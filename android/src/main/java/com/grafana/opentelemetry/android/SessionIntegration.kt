package com.grafana.opentelemetry.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import io.opentelemetry.android.Incubating
import io.opentelemetry.android.OpenTelemetryRum
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

internal fun currentProcessName(application: Application): String {
    val platformName =
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                Application.getProcessName()
            } else {
                @Suppress("DEPRECATION")
                (application.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                    ?.runningAppProcesses
                    ?.firstOrNull { it.pid == Process.myPid() }
                    ?.processName
            }
        } catch (_: RuntimeException) {
            null
        }
    platformName?.takeIf(String::isNotBlank)?.let { return it }

    val procName =
        try {
            FileInputStream("/proc/self/cmdline").use(::readProcessName)
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    return procName ?: throw IllegalStateException("Cannot determine stable Android process name")
}

internal fun readProcessName(input: InputStream): String? {
    val bytes = ByteArray(256)
    var length = 0
    while (length < bytes.size) {
        val next = input.read()
        if (next < 0 || next == 0) break
        bytes[length++] = next.toByte()
    }
    if (length == 0 || length == bytes.size) return null
    return String(bytes, 0, length, Charsets.UTF_8).takeIf(String::isNotBlank)
}

@OptIn(ExperimentalGrafanaOtelApi::class, Incubating::class)
internal class SessionInstaller {
    private val initialization = SingleInitialization<SessionRuntime>()

    fun getOrNull(): SessionRuntime? = initialization.getOrNull()

    fun initialize(
        root: File,
        processName: String,
        initializeRum: (GrafanaOtelUpstreamConfiguration.() -> Unit) -> OpenTelemetryRum,
    ): SessionRuntime =
        initialization.getOrInitialize {
            var storage: ColdStartSessions? = null
            try {
                val rum = initializeRum {
                    check(storage == null) { "Session configuration ran more than once" }
                    val owner = ColdStartSessions(root, processName)
                    storage = owner
                    session { storage(owner) }
                }
                SessionRuntime(rum, checkNotNull(storage) { "Session setup was not configured" })
            } catch (failure: Throwable) {
                storage?.close()
                throw failure
            }
        }
}

@OptIn(ExperimentalGrafanaOtelApi::class)
internal fun GrafanaOtelUpstreamConfiguration.configureSessionProcess(
    application: Application,
    processName: String,
) {
    resource { put("process.title", processName) }
    diskBuffering {
        telemetryStorageDir =
            File(application.cacheDir, "grafana-signals/" +
                ColdStartSessions.recordFile(application.noBackupFilesDir, processName).nameWithoutExtension)
    }
    // Upstream native-crash storage is app-wide, so only the main process owns it.
    if (processName != application.applicationInfo.processName) {
        instrumentations { suppressing("native-crash") }
    }
}

internal class SessionRuntime(
    val rum: OpenTelemetryRum,
    private val storage: ColdStartSessions,
) : Closeable {
    @Volatile
    private var closed = false

    val storageFailure: String? get() = storage.failure

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            rum.shutdown()
        } finally {
            storage.close()
        }
    }
}
