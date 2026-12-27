# Devin Shake

An optional module of the Devin Android logging framework. When the user shakes the device while
an Activity of the host app is in the foreground, the module asks the Devin App to record a QA
session. The Devin App shows Android's consent prompt, records the screen, and keeps the video.

The module only detects the shake and forwards the request. The host app adds no recording code,
no overlay and no permission.

## What it does

1. Listens to the accelerometer in the main process, and only while an Activity of the host app is resumed.
2. On a shake, checks that the Devin App is installed and has the parts that take a session request.
3. Sends one request to the Devin App's session provider and receives a session id.
4. Opens the Devin consent screen once, from the resumed Activity.
5. Ignores further shakes until the Devin App reports that the session is over.

The host app keeps working normally when the Devin App is not installed, when it is older than session recording, or when the device has no accelerometer. Each case is reported to the [listener](#listener), so the tester learns why a shake did nothing.

## Add the module

```kotlin
dependencies {
    implementation("io.github.nasserkhosravi.devin:shake:0.1.0")
}
```

Start it once, from `Application.onCreate`:

```kotlin
DevinShake.init(
    application,
    DevinShakeConfig(
        // Flavor and build type of this app. Devin stores it with the session.
        hostBuildLabel = "DevCloudQADebug",
        // Optional. Receives what the module does, for diagnostics. Never called on the main thread.
        listener = object : DevinShakeConfig.Listener {
            override fun onEvent(event: DevinShakeEvent) {
                // Handle diagnostics or show a message on the main thread when a shake is rejected.
            }
        },
    ),
)
```

Include the module only in the builds that may record sessions. An excluded build that has no
dependency on the module contains none of its code.

The module asks for no signing setup: it does not check which signing certificate the Devin App
was built with.

## Listener

A `DevinShakeConfig.Listener` receives `DevinShakeEvent` objects in `onEvent(event)` on the
module's own thread, never on the main thread:

| Event | Meaning |
|---|---|
| `ShakeDetected` | A shake was recognized while an Activity of the host app was in the foreground. |
| `SessionLaunched(requestId, sessionId)` | The Devin App accepted the request and its consent screen was opened. |
| `SessionState(state)` | The session the request became moved to `state`, one of the session states below. Sent once per state. |
| `RequestRejected(status, detail)` | The Devin App answered with a protocol status: one of the `STATUS_` constants of `DevinShakeEvent` (`DUPLICATE`, `EXPIRED`, `OUTDATED`, `UNAUTHORIZED`, `INVALID_REQUEST`, `NOT_FOUND`) or one added later, which is reported as it is named. No session was started. |
| `Failed(reason, detail)` | The request could not lead to a recording. `reason` is one of the constants of `DevinShakeEvent`: `devin_not_installed`, `devin_outdated`, `request_failed`, `host_not_in_foreground`, `devin_activity_missing`, `devin_activity_restricted`, `no_accelerometer`, `session_state_unavailable`. |

A session state and a protocol status are different things and are never reported as each other:
a status says what became of a request, a state says where a session is.

When the Devin App accepted a request but its consent screen did not open, the module gives the
request back and reports `devin_activity_missing` when there is no screen to open. When there is
one but it refused to open, it reports `devin_activity_restricted`: Android does not let the host
app start it, because it is not exported, is protected by a permission or is forbidden by a device
policy, or it failed to open in another way.

After a failure or a rejection the module waits 1.5 seconds, and after a `DUPLICATE` answer 3
seconds, before another shake can send a request. A session that is still active, in any state,
keeps further shakes from asking again until the Devin App reports that it is over.

## Rollback

Remove the dependency. The module merges one entry into the manifest (`<queries>`, which makes
the Devin App visible) and no permission, so nothing else needs to be undone.

## Compatibility

- The module has no dependency. It does not depend on `devin-write` and works with any version of it.
- It never initializes or re-initializes the writer, and it adds no interceptor.
- Its manifest entry is a `<package>` entry under `<queries>`. A `<provider>` entry there would fail the build of any host that also has `devin-write`, because the manifest merger treats all provider entries under `<queries>` as one element.
- It uses only the Android framework and the Kotlin standard library, so it changes no resolved version of another library.
- Minimum SDK 24.

## Contract with the Devin App

Both sides follow the same names, kept in `SessionContract` of this module and of the Devin App.

| Step | Call | Answer |
|---|---|---|
| Start | `startSession` with `protocol_version`, `request_id`, `host_run_id`, `created_at_utc_ms`, `created_at_elapsed_ms`, `host_package`, `host_version_code`, `host_version_name`, `host_build_label`, `sdk_version` | `status` and, with `OK`, `session_id` |
| Follow | `getSessionState` with `protocol_version`, `request_id`, `host_run_id` | `status` and `session_state` |
| Cancel | `cancelSession` with `protocol_version`, `request_id` | `status` |

Every key carries the prefix `devin.`. Status codes are `OK`, `EXPIRED`, `DUPLICATE`, `OUTDATED`,
`UNAUTHORIZED`, `NOT_FOUND` and `INVALID_REQUEST`; the module names every one but `OK` as a `STATUS_`
constant of `DevinShakeEvent`. Session states are `pending_consent`, `recording`, `finalizing`,
`ready`, `incomplete` and `cancelled`. A status always comes in `devin.status`; a session state
comes in `devin.session_state` and only with the status `OK`.

- A request is valid for 10 seconds, measured on the elapsed realtime clock that all processes on the device share.
- The Devin App identifies the caller by its binder UID, and accepts it only when exactly one of the UID's packages is an app that has written logs to Devin before. Nothing in the request is trusted as identity.
- The module checks the Devin App before it sends anything. A request is never sent to an app that only holds Devin's package name or provider authority.
- A Devin App without the session provider or the consent screen is reported as `devin_outdated`, and nothing is sent to it. The same goes for a consent screen that another app cannot open, because it is not exported, is disabled or is protected by a permission. A Devin App of a later protocol answers `OUTDATED` with `devin.min_protocol_version` and `devin.max_protocol_version`; the module reports it as a rejection.
- A session state the module does not know is reported as it is named.
