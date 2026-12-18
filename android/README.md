# Grafana OpenTelemetry Android

This Android library was extracted from the Grafana OpenTelemetry Android composition spike.
It is not published and is not yet a supported SDK. The standalone build uses a local Maven
repository to validate the package with a separate consumer application.

The module owns Grafana-oriented startup defaults and delegates all SDK behavior to
[`opentelemetry-android`](https://github.com/open-telemetry/opentelemetry-android). It returns the
upstream `OpenTelemetryRum` object, so application instrumentation continues to use standard
OpenTelemetry APIs.

## Requirements

- Android `minSdk` 24 or newer.
- The `opentelemetry-android` `1.9.0-alpha` BOM, which selects `android-agent` `1.9.0`.
- `compileSdk` 37, which `android-agent` `1.9.0` requires. Upstream documents Android Gradle Plugin
  8.12.0 as its minimum; this repository uses AGP 9.5.3 and Gradle 9.9.4.
- For applications with `minSdk` below 26, enable core-library desugaring and add
  `com.android.tools:desugar_jdk_libs` (the consumer uses `2.1.4`).
- With Android Gradle Plugin 8.3 or newer, set
  `android.useFullClasspathForDexingTransform=true` in `gradle.properties`.
- Automatic OkHttp spans remain application-owned. The QuickPizza app applies the Byte Buddy plugin
  and the upstream `okhttp3-agent`; this library does not add them.

```kotlin
val rum = GrafanaOtel.initialize(
    application = this,
    configuration = GrafanaOtelConfiguration(
        otlpEndpoint = "https://collector.example/otlp/app-key",
        serviceName = "my-android-app",
        serviceVersion = BuildConfig.VERSION_NAME,
    ),
)

val tracer = rum.openTelemetry.getTracer("com.example.app")
```

Call `initialize` from `Application.onCreate` on the main thread. Initialization is process-wide.
The first call creates the runtime; later calls return that same instance rather than installing a
second set of exporters and instrumentations. If startup fails, the library does not retry in
that process because upstream setup may already have registered lifecycle listeners. Restart the
process after correcting the configuration.

Treat the returned `OpenTelemetryRum` as process-lifetime. If the application calls its
`shutdown()` method, restart the process before initializing telemetry again. The package's
session writer and ownership lease also remain process-owned until exit; direct shutdown does
not make a second initialization in the same process supported.

## Native frame reporting in private preview

To report slow and frozen frames from a native Android activity window, set
`nativeFrameWindowsEnabled` before initialization. Kotlin callers opt in to
`ExperimentalGrafanaOtelApi`; Java callers can use `setNativeFrameWindowsEnabled(true)`.

```kotlin
@OptIn(ExperimentalGrafanaOtelApi::class)
fun Application.startTelemetry(endpoint: String) {
    val config = GrafanaOtelConfiguration(endpoint, "my-android-app").apply {
        nativeFrameWindowsEnabled = true
    }
    GrafanaOtel.initialize(this, config)
}
```

On API 26 and newer, the preview replaces the upstream slow-rendering reporter when using
the package's session manager. It observes a single resumed, focused, hardware-rendered
native activity and uses the upstream activity screen name. This includes `FragmentActivity`
and `AppCompatActivity` when the activity owns the screen. The SDK skips activity counts
while an AndroidX fragment has a view or is resumed, including during postponed transitions.
Reporting starts a fresh window when the activity regains focus and screen ownership.
If upstream still reports a fragment name, the SDK withholds counts until it sees the
activity name again. Leave the preview off if you need upstream reporting on fragment screens.

Multiple resumed activities and windows without stable session and screen attribution have
no preview coverage. Treat each view as an activity window. Compose destinations, React
Native screens and Flutter surfaces need separate source qualification. API 24–25,
custom session providers, and the default configuration continue to use upstream behavior.

The SDK measures each eligible frame from intended vsync to completion in nanoseconds.
It collects reports on a dedicated thread so a stalled UI can still be observed.
Overlapping UI and render-thread frames are assigned to windows by completion time.
A complete 30-second observation produces one slow-only record (over 16 ms through 700 ms)
and one frozen record (over 700 ms). The records share a window ID and timestamp. Positive
counts use `app.jank`; a measured zero uses `faro.jank.coverage`.

Both records share the same `faro.jank.total_frames`. It counts eligible frames, including
fast frames, that start and finish within the same focused activity, session and view.
A first draw with a measured start and end wholly inside foreground ownership counts
once, just like any other frame. A first callback alone does not establish ownership.
Android can also flag the first draw after a window layout change. The preview measures
rendering duration, not visible stutter, so it includes those draws even when a window
animation hides them. This differs from [Android's guidance for display jank](https://developer.android.com/reference/android/view/FrameMetrics#FIRST_DRAW_FRAME).

A frame already in progress when observation starts is excluded. If it takes
more than 16 ms, the SDK discards the overlapping window. Missing callbacks can invalidate
both sides of a reporting boundary. Incomplete observations at the end of a session, focus
loss or activity change are discarded.

Before opting in, update dashboards and alerts that query raw `app.jank` events.
At `app.jank.threshold = 0.016`, OpenTelemetry Android 1.9.0 counts all frames above
16 ms, including frozen frames. The preview sets `faro.jank.threshold_max = 0.7` on its
16 ms record and reports longer frames in a separate frozen record.
Select `faro.jank.contract_version = "1"` and
`faro.jank.timing_source = "android.frame_metrics.total_duration"` for preview queries.
Keep unversioned upstream events in a separate series.

## Private-preview sessions

The package starts a new session on each process launch. When the previous session record was
saved successfully, the new `session.start` event links to it through `session.previous_id`;
the old session is not restored. Session records live in the app's no-backup directory. Each
Android process owns an independent record and disk-buffer directory. Native crash instrumentation
is enabled only in the main process because upstream crash storage is shared across the app.
Native crash replay uses the last crash context persisted by upstream. Upstream updates that context
asynchronously after a session change, so a crash immediately after reset or expiry may replay
under the previous session ID.

The defaults are a 15-minute **background** timeout and a four-hour maximum lifetime. Returning
before the background timeout keeps the session unless it reached the maximum lifetime. Foreground
idle time alone does not trigger the 15-minute timeout. The broader foreground activity work is
tracked separately in [upstream #2088](https://github.com/open-telemetry/opentelemetry-android/pull/2088).

Manual linked reset uses the upstream incubating API returned by initialization:

```kotlin
@OptIn(io.opentelemetry.android.Incubating::class)
fun resetSession(rum: OpenTelemetryRum): Boolean {
    val resettable = checkNotNull(rum as? io.opentelemetry.android.IncubatingOpenTelemetryRum) {
        "Manual reset requires the incubating Android RUM implementation"
    }
    return resettable.startNewSession()
}
```

`false` means another session transition is in progress; it is not queued or retried. An observer
exception can occur after the in-memory session has changed, so check the current session before
retrying after an exception. With a custom session provider, upstream does not create its session
manager, and the manual reset call throws.

Private preview does not sample out traces or logs, including spans with an unsampled incoming
parent. Metric export remains disabled. Configurable cross-signal sampling is separate
work in [upstream #970](https://github.com/open-telemetry/opentelemetry-android/issues/970).
Storage writes are asynchronous and best effort. If storage is unavailable, telemetry continues
with an in-memory session. An abrupt process death or failed write can lose the latest pending
record. A later launch may then link to the last durable, older session, or have no link if none
was saved. These limits apply to this package integration; package release and hosted ingestion
still require their own validation.

The optional Kotlin-only `configureUpstream` block is applied after the Grafana defaults. It
exposes selected upstream instrumentation and SDK settings through
`GrafanaOtelUpstreamConfiguration`. Resource actions in that block are additive, and the configured
Grafana service attributes are applied last. The Kotlin compiler requires opt-in to
`ExperimentalGrafanaOtelApi` because the block follows an unstable upstream surface. Java callers
use the stable two-argument `initialize` method. The package applies its session storage,
process-specific disk-buffer directory and always-on preview trace sampler after this callback;
`configureUpstream` cannot override those package-owned choices. The package also suppresses
native-crash instrumentation in secondary processes after the callback.

Setting an upstream custom session provider opts out of this private-preview session contract.
Upstream then uses the custom provider instead of its session manager; the package's installed
storage is unused, so cold-start linking, the 15-minute and four-hour expiry rules, and manual
linked reset do not apply. The custom provider must supply the session behavior it needs.

Faro OTLP ingest currently accepts logs and traces, so this package disables the upstream periodic
metric exporter after applying `configureUpstream`. Configuring a metrics endpoint in that block has
no effect. Supporting metrics through another endpoint requires explicit per-signal routing.

## Configuration defaults

| Setting | Default |
| --- | --- |
| `headers` | Empty |
| `serviceNamespace` / `serviceVersion` | Not set |
| `resourceAttributes` | Empty |
| `diskBufferingEnabled` | `true` |
| `useLatestExperimentalSemanticConventions` | `true` |
| `sessionBackgroundInactivityTimeout` | 15 minutes |
| `sessionMaxLifetime` | 4 hours |

The semantic-convention default matches upstream Android `1.9.0`. Set
`useLatestExperimentalSemanticConventions = false` explicitly to keep legacy names such as
`device.crash` and `screen.name` instead of `app.crash` and `app.screen.name`. This compatibility
option does not mean that only stable semantic conventions are emitted. The experimental
`configureUpstream` block can still override this setting.

`otlpEndpoint` and `serviceName` are required. The endpoint must begin with lowercase `http://` or
`https://` and must not contain a query string or fragment. HTTP remains useful for emulator loopback
tests, while production endpoints should use HTTPS. Header names must use visible ASCII characters,
and header values may use tabs or visible ASCII characters.

The library exposes Java-callable configuration and a two-argument startup method. The
`:android:apiCheck` task checks the release AAR against the committed API snapshot. Both the
regular and experimental APIs are included; this baseline does not establish a released API contract.

See the [repository README](../README.md) for local publication, consumer validation and remaining
release gates.
