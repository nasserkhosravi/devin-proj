# Launcher Home-Screen Shortcuts Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let a presenter user pin a named Android home-screen shortcut that directly launches a client with a captured deeplink and optional JSON-object String extra.

**Architecture:** Reuse the existing client-intent factory for normal launches and `ShortcutInfoCompat`. A focused `HomeScreenShortcuts` class loads client metadata and submits launcher-owned pinned shortcuts; no Devin activity, persisted shortcut record, or shortcut lifecycle manager is added. `LauncherViewModel` owns immutable pin snapshots and naming-dialog state, while `LauncherScreen` adds the two entry points, naming dialog, and honest request feedback.

**Tech Stack:** Kotlin, Android API 24–36, AndroidX Core `ShortcutManagerCompat`/`ShortcutInfoCompat`, Jetpack Compose Material 3, Dagger, coroutines/StateFlow, JUnit 4 + Robolectric 4.12.2.

**Spec:** [`docs/superpowers/specs/2026-12-09-launcher-home-screen-shortcuts-design.md`](../specs/2026-12-09-launcher-home-screen-shortcuts-design.md), implementing [issue #198](https://github.com/nasserkhosravi/devin-proj/issues/198).

## Global Constraints

- Feature branch `launcher-home-screen-shortcuts` was created from `presenter-release-4.12.0` at `main` commit `7bc4bc7`; merge it back only to that release branch, never directly to `main`.
- **Do not commit and do not add or modify tests until the user explicitly authorizes each.** Commit steps below are conditional on that future instruction. Existing tests may be run without modification.
- Feature work is confined to `present-app` plus presenter documentation. No client-library, storage-format, `sample-app`, version, or CHANGELOG changes.
- Preserve the existing single optional extra: JSON-object text passed as a String; `LaunchInput.of` and `validateLaunchInput` remain the normalization/validation rules.
- Direct shortcut payload: `Intent.ACTION_VIEW`, `Uri.parse(input.deeplink)`, `setPackage(clientId)`, and `putExtra(key, jsonText)` only when both key and value exist.
- Use existing `androidx.core:core-ktx:1.9.0`; no new dependency, exported activity, shortcut callback, dynamic shortcut, shortcut update/disable/remove behavior, or OEM-specific fallback.
- Declare `com.android.launcher.permission.INSTALL_SHORTCUT` with `android:maxSdkVersion="25"`; legacy support is best effort through `ShortcutManagerCompat` only.
- Pinning must not call `launchClient`, write `LaunchRepository`, change form/editing state, or update `lastLaunchedAt`.
- Use a fresh UUID per pin request. Never claim that `requestPinShortcut == true` means the user placed the shortcut.
- Gradle commands require JDK 17: prefix with `JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home`.
- Work in `/Users/nasser/AndroidStudioProjects/DevinProj-launcher-home-screen-shortcuts`. Leave copied untracked `.idea/` and `.worktrees/` artifacts untouched. Never stage them or any build outputs.
- Baseline already observed before implementation: `:present-app:testDebugUnitTest` passed; no baseline test files were changed.

## Review Focus

1. **Unsupported or throwing launcher API** → show the specified feedback and preserve all form/repository state; Task 2 `request maps support, false and exceptions` and Task 3 `failed request preserves Launcher state`.
2. **Name metadata arrives while dialog is open** → untouched fallback name/icon update, user draft never changes; Task 3 `late metadata respects the naming draft`.
3. **Missing client metadata** → package-ID default name and Devin bitmap fallback still produce a syntactically valid request; Task 2 `missing metadata uses stable fallbacks`.
4. **Same launch pinned twice with different names** → independent fresh IDs, no saved-entry updates or overwrites; Task 2 `each request has an independent shortcut ID`.
5. **Client has no current handler or is uninstalled** → still allow pinning a syntactically valid launch without attempting to start it; Task 3 `pinning never launches or records` and Task 4 manual check.
6. **User cancels the system confirmation** → Devin has already said only “request sent,” with no false added state; Task 4 manual check.

---

### Task 1: Share the exact client launch intent

**Files:**
- Modify: `present-app/src/main/java/com/khosravi/devin/present/launcher/AppLauncher.kt`
- Test, only after authorization: `present-app/src/test/java/com/khosravi/devin/present/launcher/AppLauncherTest.kt`

**Interfaces:**
- Produces: `fun clientLaunchIntent(packageId: String, input: LaunchInput): Intent`.
- Consumes: existing `LaunchInput`, `LaunchResult`, and `launchClient(context, packageId, input)`; the latter keeps its current signature and failure behavior.
- Later tasks consume only `clientLaunchIntent`; they must not rebuild the URI/package/extra payload.

- [ ] **Step 1: Authorize any new test before writing it.** Without authorization, skip Steps 2–3 and 5; do not edit `LauncherViewModelTest` to fit the refactor.

- [ ] **Step 2: Write the failing intent-contract test (authorized only).**

Create `AppLauncherTest` with Robolectric and assert that:

```kotlin
val intent = clientLaunchIntent(
    "app.client",
    LaunchInput("myapp://checkout", "payload", """{"qa":true}"""),
)

assertEquals(Intent.ACTION_VIEW, intent.action)
assertEquals("myapp://checkout", intent.dataString)
assertEquals("app.client", intent.`package`)
assertEquals("""{"qa":true}""", intent.getStringExtra("payload"))
```

Add a second case using `LaunchInput("myapp://home", null, null)` and assert `intent.extras == null`. Expect compilation failure until the new function exists.

- [ ] **Step 3: Run the new test and observe the expected failure.**

Run: `JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:testDebugUnitTest --tests "*AppLauncherTest"`  
Expected: FAIL with unresolved `clientLaunchIntent`.

- [ ] **Step 4: Extract the factory without changing normal launching.**

Add `clientLaunchIntent(packageId, input)` to `AppLauncher.kt`. Move the existing `Intent(ACTION_VIEW, Uri.parse(...)).setPackage(...)` and conditional String-extra construction there; make `launchClient` call it before the existing `try`/`catch`. Do not add flags, components, categories, or validation.

- [ ] **Step 5: Run existing launcher behavior tests plus the authorized new test.**

Run: `JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:testDebugUnitTest --tests "*LaunchInputTest" --tests "*LauncherViewModelTest"` and, when present, `--tests "*AppLauncherTest"`.  
Expected: PASS; existing launch/relaunch tests prove the extracted factory did not change normal behavior.

- [ ] **Step 6: Commit only after explicit authorization.**

```bash
git add present-app/src/main/java/com/khosravi/devin/present/launcher/AppLauncher.kt
# Add AppLauncherTest.kt only if the user authorized it.
git commit -m "Refactor client launch intent construction"
```

### Task 2: Build and submit launcher-owned shortcuts

**Files:**
- Create: `present-app/src/main/java/com/khosravi/devin/present/launcher/HomeScreenShortcuts.kt`
- Modify: `present-app/src/main/AndroidManifest.xml`
- Test, only after authorization: `present-app/src/test/java/com/khosravi/devin/present/launcher/HomeScreenShortcutsTest.kt`

**Interfaces:**
- Produces:
  - `data class ShortcutClient(val label: String?, val icon: Bitmap?)`.
  - `sealed interface ShortcutRequestResult { data object Requested; data object Unsupported; data object Failed }`.
  - `class HomeScreenShortcuts @Inject constructor(private val context: Context)` using the application context.
  - `fun loadClient(packageId: String): ShortcutClient` — blocking package-manager metadata load for `Dispatchers.IO`; application label/icon when available, null fields otherwise.
  - `fun requestPin(clientId: String, input: LaunchInput, name: String, client: ShortcutClient): ShortcutRequestResult` — call synchronously from the foreground confirmation action.
- Consumes: Task 1 `clientLaunchIntent(packageId, input)`.
- Test seam: keep request construction as a distinct internal function if Robolectric cannot exercise `ShortcutManagerCompat` directly. It must expose the real `ShortcutInfoCompat`, not replace it with a copied payload model.

- [ ] **Step 1: Write failing shortcut tests (authorized only).**

`HomeScreenShortcutsTest` must cover these externally meaningful results:

- `request maps support, false and exceptions`: unsupported API → `Unsupported`; supported request returning false → `Unsupported`; `IllegalStateException`/`SecurityException` from support or request → `Failed`; true → `Requested`.
- `shortcut contains the exact direct launch`: real `ShortcutInfoCompat` has the trimmed name and Task 1's `ACTION_VIEW`/package/URI/String-extra intent.
- `each request has an independent shortcut ID`: two requests for identical values produce different, nonblank IDs.
- `missing metadata uses stable fallbacks`: null client label/icon leads the caller-visible fallback policy (package ID at Task 3; Devin bitmap here), without throwing.
- `icon is launcher-sized`: API 26+ uses `ShortcutManager.getIconMaxWidth/Height` when positive; pre-26 or unavailable dimensions use 128 px.

Do not add mock-echo tests, source-text assertions, or tests that assert Android actually placed a home-screen item.

- [ ] **Step 2: Run the test and observe the expected failure.**

Run: `JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:testDebugUnitTest --tests "*HomeScreenShortcutsTest"`  
Expected: FAIL because the shortcut class/functions do not exist. Skip when tests are not authorized.

- [ ] **Step 3: Implement metadata and fallback conversion.**

In `HomeScreenShortcuts.kt`, load `ApplicationInfo` using the existing package-visibility contract; catch `PackageManager.NameNotFoundException`. Convert the client icon with `androidx.core.graphics.drawable.toBitmap`. Add a private Devin fallback using `ContextCompat.getDrawable(context, R.drawable.ic_logo)` converted to a bitmap. Query launcher icon dimensions on API 26+ and fall back to 128 px for pre-26 or unavailable/nonpositive dimensions. All bitmap conversion happens off the main thread via Task 3's metadata load.

- [ ] **Step 4: Implement request creation and result mapping.**

`requestPin` first checks `ShortcutManagerCompat.isRequestPinShortcutSupported(context)`. Build `ShortcutInfoCompat.Builder(context, UUID.randomUUID().toString())` with `.setShortLabel(name.trim())`, `.setIntent(clientLaunchIntent(clientId, input))`, and `.setIcon(IconCompat.createWithBitmap(...))`. Call `ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)` directly on the caller's foreground main thread. Map true to `Requested`, false to `Unsupported`, and runtime launcher/API failures to `Failed`. Do not persist the ID, publish a dynamic shortcut, or launch the input.

- [ ] **Step 5: Add only the legacy permission.**

Add beside the existing permissions in `present-app/src/main/AndroidManifest.xml`:

```xml
<uses-permission
    android:name="com.android.launcher.permission.INSTALL_SHORTCUT"
    android:maxSdkVersion="25" />
```

No runtime permission request or API 26+ shortcut permission is needed.

- [ ] **Step 6: Verify the production seam.**

Run the authorized `HomeScreenShortcutsTest` when present, then run:  
`JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:assembleDebug`  
Expected: PASS/BUILD SUCCESSFUL. Inspect only the merged manifest if a device/API-level check needs permission confirmation; do not add a source-text test.

- [ ] **Step 7: Commit only after explicit authorization.**

```bash
git add present-app/src/main/java/com/khosravi/devin/present/launcher/HomeScreenShortcuts.kt present-app/src/main/AndroidManifest.xml
# Add HomeScreenShortcutsTest.kt only if the user authorized it.
git commit -m "Add direct-launch home-screen shortcut requests"
```

### Task 3: Add Launcher pin state and request behavior

**Files:**
- Modify: `present-app/src/main/java/com/khosravi/devin/present/launcher/LauncherViewModel.kt`
- Modify: `present-app/src/main/java/com/khosravi/devin/present/di/ViewModelFactory.kt`
- Modify: `present-app/src/main/java/com/khosravi/devin/present/di/ViewModelModule.kt`
- Test, only after authorization: `present-app/src/test/java/com/khosravi/devin/present/launcher/LauncherViewModelTest.kt`

**Interfaces:**
- Produces:
  - `data class ShortcutDialogState(val input: LaunchInput, val name: String, val nameEdited: Boolean = false)`.
  - `LauncherUiState` additions: `clientId: String?`, `clientLabel: String?`, `clientIcon: Bitmap?`, `shortcutDialog: ShortcutDialogState? = null`.
  - `LauncherEvent.ShortcutRequested`, `ShortcutUnsupported`, `ShortcutFailed` one-shot events.
  - Actions: `pinCurrentInput()`, `pinSavedLaunch(entry: LaunchEntry)`, `onShortcutNameChange(value: String)`, `dismissShortcutDialog()`, `requestShortcutPin()`.
- Consumes: Task 2 `HomeScreenShortcuts`, `ShortcutClient`, and `ShortcutRequestResult`.
- Existing `LauncherUiState` constructor compatibility: new fields have defaults; current `hasClient`, input, entries, suggestions, and edit behavior keep their meanings.

- [ ] **Step 1: Add failing ViewModel behavior tests (authorized only).**

Extend `LauncherViewModelTest` using a small injectable request/metadata fake at the Task 2 class boundary, not a mocked Android `ShortcutManager`. Cover:

- `pin current input snapshots normalized values`: after `pinCurrentInput`, subsequent form edits do not mutate `shortcutDialog.input`.
- `pin saved launch snapshots its values and client`: saved deeplink/extra are used without changing form fields or `editingId`.
- `invalid or clientless input has no dialog`: missing scheme, missing key, invalid JSON, and no selected client each produce no request/dialog.
- `blank name cannot request`: whitespace-only draft disables/is rejected by `requestShortcutPin`.
- `late metadata respects the naming draft`: an untouched package-ID name changes to the arriving client label; after `onShortcutNameChange("mine")`, the same arrival leaves `"mine"` unchanged; icon state updates in both cases.
- `requested, unsupported and failed results close the dialog and emit their matching event`.
- `failed request preserves Launcher state`: form, saved entries, `editingId`, and stored timestamps are unchanged.
- `pinning never launches or records`: `shadowOf(activity).nextStartedActivity` remains null and repository contents/timestamps remain identical for form and saved-entry pins.
- `two saved-launch pins are independent`: opening/confirming twice uses separate requests, with no edit/delete or saved-entry ID reuse.

- [ ] **Step 2: Run the ViewModel tests and observe the expected failure.**

Run: `JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:testDebugUnitTest --tests "*LauncherViewModelTest"`  
Expected: FAIL on the new state/actions; existing tests remain unchanged in behavior. Skip only the test edits when not authorized; still run the unchanged suite.

- [ ] **Step 3: Add metadata and naming state transitions.**

Inject `HomeScreenShortcuts` into `LauncherViewModel`. Expose selected `clientId` and default metadata fields without changing `hasClient`. On `Dispatchers.IO`, load `ShortcutClient`; update label/icon state and, only when `shortcutDialog.nameEdited == false`, replace the untouched fallback name with `label ?: clientId`. Preserve an edited draft byte-for-byte.

Implement both pin actions by copying normalized current/saved `LaunchInput` into `ShortcutDialogState`. Initialize name from the currently available label or package ID, with `nameEdited = false`. `onShortcutNameChange` sets `nameEdited = true`; dismissal clears only the dialog state. No action touches the launch repository or activity context.

- [ ] **Step 4: Submit the captured request on the foreground caller.**

`requestShortcutPin` returns immediately for a null dialog or blank trimmed name. Capture dialog input/name, current client ID, and current icon before clearing the dialog; call `homeScreenShortcuts.requestPin(...)` synchronously from this foreground UI action with `ShortcutClient(clientLabel, clientIcon)`. Map the Task 2 result to the matching one-shot event. Do not launch a new coroutine for the Binder request. The package-ID name is used when no client label loaded.

- [ ] **Step 5: Update Dagger construction.**

Add `HomeScreenShortcuts` to `ViewModelFactory`, pass it to `LauncherViewModel`, and thread the binding through `ViewModelModule.viewModelFactory`. Rely on its `@Inject` application-context constructor; no new module/scope abstraction.

- [ ] **Step 6: Verify existing and new state behavior.**

Run: `JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:testDebugUnitTest --tests "*LauncherViewModelTest" --tests "*LaunchRepositoryTest"`  
Expected: PASS for all unchanged tests plus authorized new cases. If tests were not authorized, run the unchanged suite and defer behavior proof to Task 4's actual UI.

- [ ] **Step 7: Commit only after explicit authorization.**

```bash
git add present-app/src/main/java/com/khosravi/devin/present/launcher/LauncherViewModel.kt present-app/src/main/java/com/khosravi/devin/present/di/ViewModelFactory.kt present-app/src/main/java/com/khosravi/devin/present/di/ViewModelModule.kt
# Add LauncherViewModelTest.kt only if the user authorized test edits.
git commit -m "Add home-screen shortcut requests to Launcher"
```

### Task 4: Expose the naming UI and verify real launcher behavior

**Files:**
- Modify: `present-app/src/main/java/com/khosravi/devin/present/launcher/LauncherScreen.kt`
- Modify: `present-app/src/main/res/values/strings.xml`
- Modify: `docs/superpowers/specs/2026-10-20-presenter-behaviour-inventory.md`
- Test, only after authorization: `present-app/src/androidTest/java/com/khosravi/devin/present/e2e/LauncherE2eTest.kt`

**Interfaces:**
- Consumes: all Task 3 state/actions/events; no new ViewModel API in this task.
- Exact strings:
  - `launcher_add_to_home_screen`: **Add to Home screen**
  - `launcher_shortcut_name`: **Shortcut name**
  - `launcher_shortcut_explanation`: **Your launcher will ask to add this shortcut.**
  - `launcher_shortcut_requested`: **Shortcut request sent to your launcher**
  - `launcher_shortcut_unsupported`: **Your launcher doesn't support adding shortcuts**
  - `launcher_shortcut_failed`: **Couldn't request a home-screen shortcut**
  - Reuse `android.R.string.cancel` for **Cancel**.

- [ ] **Step 1: Add failing UI coverage (authorized only).**

Extend existing `LauncherE2eTest` without adding mocking libraries:

- Both the form action and saved-entry action expose **Add to Home screen**.
- Invalid form input disables the form action; a saved entry remains pinnable independently.
- The dialog shows the client/package fallback name and rejects a blank name; Cancel causes no `ACTION_VIEW` and no saved-entry change.
- Confirmation closes the dialog and either reaches the real system pin UI or shows the honest unsupported/failure result; never require a shortcut-placement success in a generic emulator test.
- A form pin does not call the existing `IntentStubs` `ACTION_VIEW` path, add a saved card, or update saved timestamps.
- Existing Launch/Relaunch/Edit/Delete tests remain unchanged and passing.

Do not write a test that requires controlling a third-party launcher or declares an item added based solely on `requestPinShortcut` returning true.

- [ ] **Step 2: Implement the form and saved-entry actions.**

Add an `OutlinedButton` below **Launch**, enabled by the same `state.hasClient && state.inputError == null` rule, invoking `viewModel.pinCurrentInput()`. Add an add-home Material icon button to each saved card, invoking `viewModel.pinSavedLaunch(entry)`. Use the same **Add to Home screen** string for content description and Material 3 tooltip. Keep existing text actions and their callbacks intact.

- [ ] **Step 3: Implement the naming dialog and feedback.**

Render `AlertDialog` when `state.shortcutDialog != null`: title/action **Add to Home screen**, icon preview using the current client bitmap converted with `asImageBitmap()` or `@drawable/ic_logo` fallback, single-line **Shortcut name**, and the exact explanation. Bind the field to `onShortcutNameChange`; disable confirmation for `name.trim().isEmpty()`; bind dismissal/Cancel to `dismissShortcutDialog` and confirmation to `requestShortcutPin`.

Map the three Task 3 events to their exact snackbar strings in the existing `LaunchedEffect`. Do not display “Shortcut added,” and do not clear form fields.

- [ ] **Step 4: Update the behavior inventory.**

Add `LAUNCH-06 — Home-screen shortcuts` after LAUNCH-05. Record both entry points, validation/naming/metadata behavior, direct payload, request-only feedback, independent snapshot lifecycle, legacy compat permission, and which checks are device/manual versus authorized E2E coverage. Do not mark unrun cases as verified.

- [ ] **Step 5: Build and run the existing verification suite.**

Run: `JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:assembleDebug :present-app:testDebugUnitTest`  
Expected: BUILD SUCCESSFUL with no existing test modifications unless explicitly authorized.

Run the authorized E2E additions using the repository's documented connected-device task/command. Report the actual device/API and any system-launcher interaction limits; do not claim E2E coverage when no device was available.

- [ ] **Step 6: Smoke-test the actual Android surface.**

Install/run the debug presenter on an available stock Android launcher with an installed client that handles a test deeplink. Observe all of the following:

1. A valid form configuration opens the naming dialog; custom trimmed name and client icon are visible.
2. Complete Android's add flow. Devin remains in Launcher, shows **Shortcut request sent to your launcher**, does not start the client, and does not create/reorder saved entries.
3. Tap the resulting home-screen item. The client opens directly with the exact deeplink and String extra; no Devin screen appears.
4. Pin a saved entry, then edit/delete that entry. The existing shortcut still carries its original values.
5. Cancel the system add flow; no success/added claim or Launcher data change appears.
6. Verify blank-name rejection, late-label preservation of an edited draft, and fallback name/icon with unavailable metadata.
7. Where available, check API 24–25 best-effort legacy pinning and an unsupported launcher. Record unsupported OEM/legacy behavior rather than silently expanding scope.
8. Recheck Launch, Relaunch, Edit, Delete, and undo for regressions.

If no connected device/client can prove a step, report that exact unverified step and the evidence gathered; never substitute a unit test for the real home-screen behavior.

- [ ] **Step 7: Commit only after explicit authorization.**

```bash
git add present-app/src/main/java/com/khosravi/devin/present/launcher/LauncherScreen.kt present-app/src/main/res/values/strings.xml docs/superpowers/specs/2026-10-20-presenter-behaviour-inventory.md
# Add LauncherE2eTest.kt only if the user authorized test edits.
git commit -m "Expose home-screen shortcuts in Launcher"
```

## Execution Handoff

No production implementation has started. Before executing, review the spec and this plan, choose the execution method, and explicitly authorize any test additions/modifications or commits required by that execution.
