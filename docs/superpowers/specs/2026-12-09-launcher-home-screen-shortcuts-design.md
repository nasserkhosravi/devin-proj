# Launcher Home-Screen Shortcuts Design

**Issue:** [nasserkhosravi/devin-proj#198](https://github.com/nasserkhosravi/devin-proj/issues/198)  
**Target release:** presenter 4.12.0  
**Feature branch:** `launcher-home-screen-shortcuts`, created from `presenter-release-4.12.0` at `main` commit `7bc4bc7`  
**Status:** design approved through the preceding brainstorming and issue #198; implementation not started

## Intent

Let QA/E2E users put a configured client deeplink on the Android home screen. One tap must open that client directly with the captured deeplink and optional String extra, without first opening Devin.

Repeatedly opening a configured launch currently requires navigating into Devin's Launcher. A home-screen shortcut makes frequent QA configurations one tap away.

## Goals

- Offer **Add to Home screen** for the current Launcher inputs and for every saved launch.
- Let the user name the shortcut and see the client icon before requesting it.
- Preserve the existing launch contract exactly: `ACTION_VIEW`, the deeplink URI, `setPackage(clientId)`, and the optional JSON object as a String extra under the entered key.
- Use Android's pinned-shortcut flow, including its user confirmation and launcher-dependent placement.
- Preserve Launcher inputs and saved launches when pinning is unsupported or fails.
- Keep pinned shortcuts independent snapshots of the launch values at pin time.

## Non-goals

- Do not open Devin's Launcher when the user taps the home-screen shortcut.
- Do not launch the client when the user requests the shortcut.
- Do not save a new launch entry or update `lastLaunchedAt` when pinning.
- Do not update, disable, or remove existing pinned shortcuts when saved launches are edited or deleted.
- Do not add an in-app shortcut manager or remove-shortcut workflow; the user removes home-screen items through their launcher.
- Do not add multiple extras, non-String extra types, a new storage format, or client-list Launcher navigation (#197).
- Do not change the presenter version or CHANGELOG on the feature branch; those belong to the release branch.

## Anti-goals

- Do not imply that a successful pinning request proves that the user placed the shortcut. The system launcher owns that outcome.
- Do not silently ignore an unsupported launcher or an exception raised while requesting a shortcut.
- Do not route shortcut taps through `StarterActivity`, login protection, update checks, or any other Devin screen.
- Do not duplicate the normal-launch intent construction in shortcut code.

## Constraints

- Component: `presenter` only. No changes to `devin-write`, its storage format, or `sample-app`.
- Android `minSdk` is 24; `targetSdk` and `compileSdk` are 36.
- Use `ShortcutManagerCompat`/`ShortcutInfoCompat` from the existing `androidx.core:core-ktx:1.9.0`; no new library dependency.
- API 26+ uses the platform pinned-shortcut request. Supporting API 24–25 through the compat library requires the normal-permission `com.android.launcher.permission.INSTALL_SHORTCUT` declaration, capped with `android:maxSdkVersion="25"`. API 26+ needs no new permission.
- API 24–25 support is explicitly **best effort through `ShortcutManagerCompat`**. No second hand-written legacy broadcast implementation, fallback shortcut activity, or OEM-specific workaround is in scope. A launcher ignoring the legacy request follows the normal unsupported/failure feedback path where the API reports it.
- Pinned-shortcut support is launcher-dependent. Check `ShortcutManagerCompat.isRequestPinShortcutSupported` before requesting. Acceptance requires correct shortcut construction plus an end-to-end check on an available stock Android launcher; it does not promise compatibility with every OEM launcher or justify adding a trampoline for launcher-specific intent-payload loss.
- `LaunchRepository` remains unchanged. Its `LaunchEntry.id` is available for saved-launch shortcut identity, but a new form launch has no saved ID.
- The existing one-extra contract remains: the optional value must be a JSON object and is delivered as a String. The existing `LaunchInput.of` normalization and `validateLaunchInput` rules apply.

## Approaches considered

### 1. Pinned shortcuts containing a direct client intent — chosen

The shortcut holds the same `ACTION_VIEW` intent used by `AppLauncher`, including package and extra. The client receives it directly from the Android launcher.

**Tradeoffs:** matches one-tap home-screen expectations, requires no trampoline activity or shortcut storage, and keeps pinned snapshots independent. It deliberately does not validate that a client activity can handle the deeplink before the pin request; the user can pin a configuration for later, and the client is responsible for handling it when tapped.

### 2. Pinned shortcuts opening a Devin trampoline activity

A Devin exported activity would receive a shortcut identifier, look up the saved launch, and start the client.

**Rejected for this feature:** adds an exported navigation surface and a persistent snapshot store, couples shortcuts to saved-entry lifecycle, and introduces a visible Devin routing hop without a requested benefit.

### 3. Open Devin's Launcher prefilled

The shortcut would open the Launcher for review and editing rather than launch immediately.

**Rejected by the user during brainstorming:** the desired behavior is direct client launch.

## Design

### Entry points and validation

Add an outlined **Add to Home screen** button below **Launch** in the Launcher form. Enable it only when a client is selected and `validateLaunchInput` returns null, matching Launch's validity rules. It remains usable independently of Launch; a successful pin request does not require a prior successful launch.

Add **Add to Home screen** to each saved launch card as an icon button with a visible tooltip and accessible content description. Keep **Relaunch**, **Edit**, and **Delete** unchanged. The icon avoids adding a fourth full-width text action to the existing row.

Both actions use a normalized `LaunchInput` snapshot: trimmed deeplink/key/value, no extra when the value is blank, and the original JSON text when present. Opening the naming dialog does not alter form fields, editing state, saved entries, or launch timestamps.

### Naming dialog

The dialog title is **Add to Home screen**. It contains:

- the client icon preview, or the deterministic Devin fallback icon;
- a single-line **Shortcut name** field initialized with the installed client's application label, falling back to its package ID when unavailable;
- explanatory text: **Your launcher will ask to add this shortcut.**;
- **Add to Home screen** confirmation and **Cancel**.

Trim the entered name. Disable confirmation while it is blank. Keep the dialog's draft and whether the user edited it in `LauncherViewModel`, so configuration changes preserve both and late metadata can update an untouched default deterministically. Cancel and dismissal issue no shortcut request.

### Shortcut payload and identity

Extract the existing intent construction into a single `clientLaunchIntent(packageId, input)` function used by both `launchClient` and shortcut creation.

Build each `ShortcutInfoCompat` with:

- a new random UUID for every pin request;
- the trimmed shortcut name as the short label;
- the direct client launch intent with `ACTION_VIEW`, package, URI, and optional String extra;
- the client's bitmap icon converted with `IconCompat.createWithBitmap`, otherwise Devin's `@drawable/ic_logo` bitmap; size each to the launcher's `ShortcutManager.getIconMaxWidth/Height` on API 26+, with the existing 128 px client-icon size as the pre-26/failure fallback;
- no `setActivity`, dynamic-shortcut publication, update, disable, or removal behavior.

A fresh UUID allows multiple independently named shortcuts for the same launch and prevents one request from overwriting another. Shortcut identity is not persisted in `LaunchEntry` or elsewhere in Devin.

### Metadata loading

Load the client application label and bitmap icon off the main thread, alongside the existing saved-entry/deeplink-suggestion initialization. Use `PackageManager` directly rather than `loadClientDisplayInfo`, which also counts logs and returns Compose `ImageBitmap`; shortcut creation needs an Android `Bitmap`.

The naming action remains available while metadata is loading. Its initial name falls back to the package ID and icon falls back to Devin until metadata arrives. While the dialog remains open, late-arriving metadata updates the icon and replaces the default package-ID name **only while the user has not edited the name**. Once the user edits the field, preserve that draft exactly; do not overwrite it when metadata arrives. Confirmation uses the latest displayed icon and the user's current trimmed name.

A missing/uninstalled client does not prevent creating a syntactically valid shortcut; tapping it later follows normal Android intent-resolution behavior.

### Request and feedback

`LauncherViewModel` owns the current pin-request snapshot (client ID, `LaunchInput`), the naming draft/edit state, and UI events. On confirmation, invoke a focused shortcut-request helper with application context, the immutable input snapshot, trimmed name, and selected icon/fallback.

The helper:

1. Checks launcher support.
2. Builds the shortcut with the shared direct-intent function.
3. Calls `ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)` on the main thread from the foreground confirmation action. Although the API is worker-thread capable, Android requires a foreground activity/service; keeping this short Binder request on the main thread avoids losing that guarantee to coroutine scheduling.
4. Returns a sealed result: `Requested`, `Unsupported`, or `Failed`.

`Requested` closes the dialog and shows **Shortcut request sent to your launcher**. This is deliberately not “Shortcut added.” `Unsupported` closes the dialog and shows **Your launcher doesn't support adding shortcuts**. `Failed` closes the dialog and shows **Couldn't request a home-screen shortcut**; unexpected runtime failures are contained rather than crashing the Launcher. All outcomes leave inputs and saved entries unchanged.

No callback is used because the feature needs only request acceptance, not a claim that the user placed the shortcut. Launcher cancellation is not a Devin error and needs no event.

## Files and responsibilities

- `launcher/AppLauncher.kt`: shared direct client intent factory plus existing launch execution.
- `launcher/HomeScreenShortcuts.kt`: client metadata loading, shortcut construction, support checks, and request result mapping.
- `launcher/LauncherViewModel.kt`: pin snapshots, metadata state, pin actions, and feedback events.
- `launcher/LauncherScreen.kt`: form button, saved-entry pin action, naming dialog, and snackbars.
- `di/ViewModelFactory.kt`: inject the shortcut helper into `LauncherViewModel`.
- `present-app/src/main/AndroidManifest.xml`: legacy pinning permission limited to API 24–25.
- `present-app/src/main/res/values/strings.xml`: new user-facing copy.
- `docs/superpowers/specs/2026-10-20-presenter-behaviour-inventory.md`: new observable Launcher behavior.
- Existing Launcher unit/E2E suites: extend only with the user's explicit permission required by `AGENTS.md`.

## Verification

Unit tests, once authorized, pin the shared intent's action/package/URI/String-extra behavior, generated shortcut identity and labels/icons, support and failure mapping, and ViewModel behavior: valid/invalid actions, input preservation, no launches, no repository writes, and no timestamp changes. No test should assert that Android's system launcher placed an item.

Device verification on a launcher supporting pinned shortcuts:

1. Pin a valid form launch with a JSON String extra and custom name; confirm Devin does not open the client or add a saved entry.
2. Complete Android's confirmation and tap the home-screen item; confirm the client receives the exact deeplink/package/extra without a Devin screen.
3. Pin a saved launch, edit/delete the saved entry, and confirm the home-screen item still launches the original values.
4. Cancel Android's confirmation; confirm Devin shows no success claim and no data changes.
5. Exercise the unsupported-launcher result and a request exception; confirm feedback and input preservation.
6. Check fallback naming/icon behavior and the API 24–25 legacy path if a compatible launcher/device is available.
7. Recheck Launch, Relaunch, Edit, Delete, and saved-list behavior for regressions.

## Builder discretion

- Exact Compose layout of the icon button, tooltip, dialog icon, and supporting text, following existing Material 3 patterns.
- Dagger constructor wiring and private helper names, provided the public/internal contracts above remain intact.
- Whether snackbar messages reuse a small mapper or a `when` in the screen, consistent with existing Launcher events.
- Exact Robolectric seam for shortcut support/failure, without mocking the framework just to echo calls.
