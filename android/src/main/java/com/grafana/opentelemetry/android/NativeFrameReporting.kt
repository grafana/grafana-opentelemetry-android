package com.grafana.opentelemetry.android

import android.annotation.TargetApi
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.FrameMetrics
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import io.opentelemetry.android.Incubating
import io.opentelemetry.android.IncubatingOpenTelemetryRum
import io.opentelemetry.android.OpenTelemetryRum
import io.opentelemetry.android.internal.services.Services
import io.opentelemetry.android.session.Session
import io.opentelemetry.android.session.SessionObserver

@OptIn(ExperimentalGrafanaOtelApi::class)
internal fun GrafanaOtelUpstreamConfiguration.configureNativeFrameWindows(enabled: Boolean, apiLevel: Int): FrameSession? {
    if (!enabled || apiLevel < 26) return null
    var frames: FrameSession? = null
    session {
        // Custom providers have no session-boundary notifications.
        if (sessionProvider == null) frames = FrameSession().also { observers(it) }
    }
    if (frames != null) instrumentations { suppressing("slowrendering") }
    return frames
}

/** Session observers can run on a thread other than the UI thread. Never retain an old generation. */
internal class FrameSession : SessionObserver {
    class Owner(val id: String, val since: Long)

    @Volatile
    var owner: Owner? = null
        private set

    override fun onSessionStarted(newSession: Session, previousSession: Session) {
        owner = newSession.id.takeIf(String::isNotBlank)?.let { Owner(it, System.nanoTime()) }
    }

    override fun onSessionEnded(session: Session) {
        owner = null
    }
}

/** The opt-in runtime retains upstream session reset and releases the window listener on shutdown. */
@TargetApi(26)
@OptIn(Incubating::class)
internal fun withNativeFrameReporting(
    application: Application,
    rum: OpenTelemetryRum,
    session: FrameSession,
): OpenTelemetryRum {
    val upstream = rum as IncubatingOpenTelemetryRum
    val screens = Services.get(application).visibleScreenTracker
    val frames = NativeFrameReporting(application, rum, session) { screens.currentlyVisibleScreen }
    application.registerActivityLifecycleCallbacks(frames)
    return object : IncubatingOpenTelemetryRum by upstream {
        override fun shutdown() {
            frames.close()
            upstream.shutdown()
        }
    }
}

@TargetApi(26)
internal class NativeFrameReporting(
    private val application: Application,
    private val rum: OpenTelemetryRum,
    private val session: FrameSession,
    private val registrationTime: () -> Long = { System.nanoTime() },
    private val visibleScreen: () -> String,
) : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val logger = rum.openTelemetry.logsBridge.get("com.grafana.opentelemetry.android.frames")
    private val resumed = mutableSetOf<Activity>()
    private var watched: Surface? = null
    private var frameThread: HandlerThread? = null

    @Volatile private var closed = false

    override fun onActivityResumed(activity: Activity) {
        if (!closed && resumed.add(activity)) selectSurface()
    }
    override fun onActivityPaused(activity: Activity) {
        if (resumed.remove(activity)) selectSurface()
    }
    override fun onActivityStopped(activity: Activity) = onActivityPaused(activity)
    override fun onActivityDestroyed(activity: Activity) = onActivityPaused(activity)
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    private fun selectSurface() {
        val selected = resumed.singleOrNull()
        if (watched?.activity === selected) return
        watched?.remove()
        watched = null
        if (selected != null) {
            val surface = Surface(selected)
            watched = surface
            surface.add()
        }
    }

    fun close() {
        closed = true
        application.unregisterActivityLifecycleCallbacks(this)
        val remove = Runnable {
            resumed.clear()
            watched?.remove()
            watched = null
            frameThread?.quitSafely()
            frameThread = null
        }
        if (Looper.myLooper() == main.looper) remove.run() else main.post(remove)
    }

    private inner class Surface(val activity: Activity) :
        FragmentManager.FragmentLifecycleCallbacks(), ViewTreeObserver.OnWindowFocusChangeListener {
        private val window = activity.window
        private val decor = window.decorView
        private val view = activity.javaClass.simpleName
        private val fragmentManager = (activity as? FragmentActivity)?.supportFragmentManager
        private val fragmentsWithViews = mutableSetOf<Fragment>()
        @Volatile private var listener: Frames? = null

        fun add() {
            fragmentManager?.fragments?.filterTo(fragmentsWithViews) { it.view != null }
            fragmentManager?.registerFragmentLifecycleCallbacks(this, false)
            decor.viewTreeObserver.addOnWindowFocusChangeListener(this)
            onWindowFocusChanged(decor.hasWindowFocus())
        }

        // During a postponed enter or exit, neither fragment needs to be resumed.
        // The outgoing fragment can also leave the manager's added list before its view is gone.
        override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, state: Bundle?) {
            fragmentsWithViews.add(f)
            detach()
        }

        override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
            if (fragmentsWithViews.remove(f)) onWindowFocusChanged(decor.hasWindowFocus())
        }

        override fun onFragmentResumed(fm: FragmentManager, f: Fragment) = detach()

        override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
            onWindowFocusChanged(decor.hasWindowFocus())
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            if (closed || watched !== this) return
            if (!hasFocus || fragmentsWithViews.isNotEmpty() || fragmentManager?.fragments?.any { it.isResumed } == true) {
                detach()
            } else if (listener == null && view.isNotBlank() && decor.isHardwareAccelerated) {
                var frames: Frames? = null
                try {
                    // Initialize the ordinary upstream session before registering the listener.
                    rum.sessionProvider.getSessionId()
                    val thread = frameThread ?: HandlerThread("Grafana frame metrics").also {
                        it.start()
                        frameThread = it
                    }
                    frames = Frames()
                    // Let a reentrant pause detach this exact listener during registration.
                    listener = frames
                    frames.install(Handler(thread.looper))
                } catch (_: RuntimeException) {
                    // A failed installation must not detach a newer listener.
                    if (listener === frames) detach()
                }
            }
        }

        fun remove() {
            fragmentManager?.unregisterFragmentLifecycleCallbacks(this)
            fragmentsWithViews.clear()
            if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnWindowFocusChangeListener(this)
            detach()
        }

        private fun detach() {
            val old = listener ?: return
            listener = null
            try {
                window.removeOnFrameMetricsAvailableListener(old)
            } catch (_: RuntimeException) {
                // Android may already have removed the renderer during teardown.
            }
        }

        private inner class Frames : Window.OnFrameMetricsAvailableListener {
            @Volatile private var since = Long.MAX_VALUE
            private var owner: FrameSession.Owner? = null
            @Volatile private var accumulator: NativeFrameWindow? = null
            private var viewUnavailable = visibleScreen() != view

            // Android can post to the frame thread before registration returns.
            // Hold the lock from before attachment, but start ownership only after it.
            @Synchronized
            fun install(handler: Handler) {
                window.addOnFrameMetricsAvailableListener(this, handler)
                since = registrationTime()
            }

            override fun onFrameMetricsAvailable(source: Window?, metrics: FrameMetrics, dropped: Int) {
                if (since == Long.MAX_VALUE) {
                    // After install releases the lock, an unset timestamp means it failed.
                    synchronized(this) { if (since == Long.MAX_VALUE) return }
                }
                // Count on Android's delivery thread so a busy UI cannot fill its frame-report buffer.
                // The session owner and the upstream visible-screen tracker support off-main reads.
                if (closed || listener !== this || source !== window) return
                val current = session.owner
                if (current == null || visibleScreen() != view) {
                    accumulator = null
                    owner = null
                    viewUnavailable = true
                    return
                }
                if (current !== owner) {
                    owner = current
                    if (viewUnavailable) {
                        since = System.nanoTime()
                        viewUnavailable = false
                    }
                    val start = maxOf(since, current.since)
                    val epoch = rum.clock.now() - (System.nanoTime() - start)
                    accumulator = NativeFrameWindow(start, epoch)
                }
                val active = accumulator ?: return
                val complete = active.accept(
                    metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP),
                    metrics.getMetric(FrameMetrics.TOTAL_DURATION),
                    dropped,
                ) ?: return
                // Only completed windows move to main. Serialize publication with activity/focus
                // changes and recheck ownership because getting the upstream ID can expire it.
                main.post {
                    if (closed || listener !== this || session.owner !== current) return@post
                    try {
                        if (rum.sessionProvider.getSessionId() == current.id && session.owner === current &&
                            !closed && listener === this && visibleScreen() == view && accumulator === active
                        ) complete.emit(logger, current.id, view)
                    } catch (_: RuntimeException) {
                        // A partial pair must not be retried. Discard queued work for this registration.
                        if (!closed && listener === this) {
                            detach()
                            onWindowFocusChanged(decor.hasWindowFocus())
                        }
                    }
                }
            }
        }
    }
}
