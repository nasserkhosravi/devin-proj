# LogDetailDialog Compose Migration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace the XML/DialogFragment-based `LogDetailDialog` with a Jetpack Compose composable, backed by a new fresh (non-XML-bridged) `uikit/theme` token set (`DevinTheme`, `Spacing`, `Color`), as the first Compose screen in `present-app`.

**Architecture:** Add Compose tooling to `present-app`. Build a minimal `DevinTheme` + `Spacing` token set under `uikit/theme/`. Rewrite `LogDetailDialog.kt` in place as a `@Composable` function. Host it from the two plain-View `AppCompatActivity`s (`LogActivity`, `ImportLogActivity`) via a small shared `LogDetailDialogHost` class that owns a `ComposeView` + `mutableStateOf` visibility state. Delete the old `dialog_log_detail.xml`.

**Tech Stack:** Kotlin 1.9.0, Compose compiler 1.5.3, Compose BOM 2023.10.01, Compose Material3, existing Dagger/ViewBinding/FastAdapter stack (unchanged).

**Testing note:** No unit tests are added — this is pure UI, and per `AGENTS.md` tests/commits require your explicit go-ahead. Each task ends with a compile check; UI behavior is verified manually per the spec's Testing section. Commit points are called out but not executed — you run `git commit` yourself when ready.

---

### Task 1: Add Compose version catalog entries

**Files:**
- Modify: `gradle/libs.versions.toml`

- [ ] **Step 1: Add versions**

In the `[versions]` block, add:

```toml
composeBom = "2023.10.01"
composeCompiler = "1.5.3"
activityCompose = "1.7.2"
```

- [ ] **Step 2: Add library aliases**

In the `[libraries]` block, add:

```toml
compose-bom = { module = "androidx.compose:compose-bom", version.ref = "composeBom" }
compose-ui = { module = "androidx.compose.ui:ui" }
compose-ui-tooling-preview = { module = "androidx.compose.ui:ui-tooling-preview" }
compose-ui-tooling = { module = "androidx.compose.ui:ui-tooling" }
compose-material3 = { module = "androidx.compose.material3:material3" }
activity-compose = { module = "androidx.activity:activity-compose", version.ref = "activityCompose" }
```

- [ ] **Step 3: No build check yet** — a version catalog with unused entries doesn't break the build. Verification happens in Task 2 once the entries are consumed.

---

### Task 2: Enable Compose in `present-app`

**Files:**
- Modify: `present-app/build.gradle.kts`

- [ ] **Step 1: Enable the Compose build feature**

In the `android { }` block, inside `buildFeatures { ... }` (which already has `viewBinding = true` and `buildConfig = true`), add:

```kotlin
compose = true
```

So the block reads:

```kotlin
buildFeatures {
    viewBinding = true
    buildConfig = true
    compose = true
}
```

- [ ] **Step 2: Set the Compose compiler version**

Immediately after the `buildFeatures { ... }` block (still inside `android { }`), add:

```kotlin
composeOptions {
    kotlinCompilerExtensionVersion = libs.versions.composeCompiler.get()
}
```

- [ ] **Step 3: Add Compose dependencies**

In the `dependencies { }` block, after the existing `implementation(libs.gson)` line, add:

```kotlin
implementation(platform(libs.compose.bom))
implementation(libs.compose.ui)
implementation(libs.compose.ui.tooling.preview)
implementation(libs.compose.material3)
implementation(libs.activity.compose)
debugImplementation(libs.compose.ui.tooling)
```

- [ ] **Step 4: Verify the build picks up Compose**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. No source changed yet, so this only confirms the new plugin/deps/compiler-extension config resolves and doesn't break the existing build.

---

### Task 3: Create `Spacing.kt`

**Files:**
- Create: `present-app/src/main/java/com/khosravi/devin/present/uikit/theme/Spacing.kt`

- [ ] **Step 1: Write the file**

```kotlin
package com.khosravi.devin.present.uikit.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

data class Spacing(
    val xs: Dp = 4.dp,
    val small: Dp = 8.dp,
    val medium: Dp = 16.dp,
    val large: Dp = 24.dp,
    val xlarge: Dp = 32.dp,
)

val LocalSpacing = staticCompositionLocalOf { Spacing() }

val MaterialTheme.spacing: Spacing
    @Composable
    @ReadOnlyComposable
    get() = LocalSpacing.current
```

- [ ] **Step 2: Verify it compiles**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:compileDebugKotlin
```

Expected: `BUILD SUCCESSFUL`.

---

### Task 4: Create `Color.kt`

**Files:**
- Create: `present-app/src/main/java/com/khosravi/devin/present/uikit/theme/Color.kt`

- [ ] **Step 1: Write the file**

Fresh Material3 color schemes, independent of `colors.xml` (per the design decision — no XML bridging):

```kotlin
package com.khosravi.devin.present.uikit.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

private val Purple80 = Color(0xFFD0BCFF)
private val PurpleGrey80 = Color(0xFFCCC2DC)
private val Pink80 = Color(0xFFEFB8C8)

private val Purple40 = Color(0xFF6650a4)
private val PurpleGrey40 = Color(0xFF625b71)
private val Pink40 = Color(0xFF7D5260)

val LightColors = lightColorScheme(
    primary = Purple40,
    secondary = PurpleGrey40,
    tertiary = Pink40,
)

val DarkColors = darkColorScheme(
    primary = Purple80,
    secondary = PurpleGrey80,
    tertiary = Pink80,
)
```

- [ ] **Step 2: Verify it compiles**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:compileDebugKotlin
```

Expected: `BUILD SUCCESSFUL`.

---

### Task 5: Create `Theme.kt` (`DevinTheme`)

**Files:**
- Create: `present-app/src/main/java/com/khosravi/devin/present/uikit/theme/Theme.kt`

- [ ] **Step 1: Write the file**

```kotlin
package com.khosravi.devin.present.uikit.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider

@Composable
fun DevinTheme(content: @Composable () -> Unit) {
    val colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors
    CompositionLocalProvider(LocalSpacing provides Spacing()) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}
```

- [ ] **Step 2: Verify it compiles**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:compileDebugKotlin
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 3: Commit point** — `uikit/theme` foundation is complete and self-contained. Stop here; ask before running `git add`/`git commit` if you want a checkpoint before touching `LogDetailDialog`.

---

### Task 6: Rewrite `LogDetailDialog.kt` as a composable

**Files:**
- Modify: `present-app/src/main/java/com/khosravi/devin/present/present/LogDetailDialog.kt`

- [ ] **Step 1: Replace the entire file contents**

The current file is a `DialogFragment` class (`BaseDialog`, `newInstance`, `TAG`, view-binding). Replace it entirely with a composable function of the same name:

```kotlin
package com.khosravi.devin.present.present

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import com.khosravi.devin.present.log.TextLogItemData
import com.khosravi.devin.present.uikit.theme.spacing

@Composable
fun LogDetailDialog(data: TextLogItemData, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.medium) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(MaterialTheme.spacing.medium)
            ) {
                Text(data.tag, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(MaterialTheme.spacing.small))
                Text(data.text, style = MaterialTheme.typography.bodyMedium)
                data.meta?.let {
                    Spacer(Modifier.height(MaterialTheme.spacing.small))
                    Text(it.toString(), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
```

- [ ] **Step 2: Delete the old layout file**

```bash
rm present-app/src/main/res/layout/dialog_log_detail.xml
```

- [ ] **Step 3: Confirm nothing else references the deleted layout**

```bash
grep -rn "dialog_log_detail\|DialogLogDetailBinding" present-app/src/main
```

Expected: no output. (If `DialogLogDetailBinding` shows up anywhere outside the file you just rewrote, stop — something else depends on it that this plan didn't account for.)

- [ ] **Step 4: Verify it compiles**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:compileDebugKotlin
```

Expected: **FAIL** — `LogActivity.kt:518` and `ImportLogActivity.kt:132-133` still call `LogDetailDialog.newInstance(...).show(...)`, which no longer exists. This is expected; Task 8 and Task 9 fix the call sites. Confirm the failure is specifically about those two call sites (unresolved reference `newInstance`), not something else.

---

### Task 7: Create `LogDetailDialogHost.kt`

A small shared host so `LogActivity` and `ImportLogActivity` don't duplicate `ComposeView` + state boilerplate.

**Files:**
- Create: `present-app/src/main/java/com/khosravi/devin/present/uikit/compose/LogDetailDialogHost.kt`

- [ ] **Step 1: Write the file**

```kotlin
package com.khosravi.devin.present.uikit.compose

import android.content.Context
import android.view.ViewGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import com.khosravi.devin.present.log.TextLogItemData
import com.khosravi.devin.present.present.LogDetailDialog
import com.khosravi.devin.present.uikit.theme.DevinTheme

class LogDetailDialogHost(context: Context, root: ViewGroup) {

    private var current by mutableStateOf<TextLogItemData?>(null)

    init {
        val composeView = ComposeView(context).apply {
            setContent {
                DevinTheme {
                    current?.let { data ->
                        LogDetailDialog(data) { current = null }
                    }
                }
            }
        }
        root.addView(
            composeView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    fun show(data: TextLogItemData) {
        current = data
    }
}
```

- [ ] **Step 2: Verify it compiles**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:compileDebugKotlin
```

Expected: still **FAIL** with the same two unresolved-reference errors from Task 6 Step 4 (call sites not fixed yet) — but no new errors from this file itself. If `LogDetailDialogHost.kt` itself has an error, fix it before moving on.

---

### Task 8: Wire the host into `LogActivity`

**Files:**
- Modify: `present-app/src/main/java/com/khosravi/devin/present/present/LogActivity.kt:65-94,517-519`

- [ ] **Step 1: Add the import**

Near the top of the file, alongside the other `com.khosravi.devin.present.*` imports:

```kotlin
import com.khosravi.devin.present.uikit.compose.LogDetailDialogHost
```

- [ ] **Step 2: Add the host field**

In the class body (`class LogActivity : BaseActivity() { ... }`), near the other `private val`/`private var` fields (e.g. right after the `_binding`/`binding` pair around line 73-75), add:

```kotlin
private val logDetailDialogHost by lazy { LogDetailDialogHost(this, binding.root) }
```

- [ ] **Step 3: Replace the call site**

Change line 517-519 from:

```kotlin
    private fun onTextLogItemClick(item: TextLogItem) {
        LogDetailDialog.newInstance(item.data).show(supportFragmentManager, LogDetailDialog.TAG)
    }
```

to:

```kotlin
    private fun onTextLogItemClick(item: TextLogItem) {
        logDetailDialogHost.show(item.data)
    }
```

- [ ] **Step 4: Verify it compiles**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:compileDebugKotlin
```

Expected: still **FAIL** — only `ImportLogActivity.kt` should now report the unresolved-reference error. `LogActivity.kt` should compile clean.

---

### Task 9: Wire the host into `ImportLogActivity`

**Files:**
- Modify: `present-app/src/main/java/com/khosravi/devin/present/present/ImportLogActivity.kt:1-45,131-134`

- [ ] **Step 1: Add the import**

Alongside the other `com.khosravi.devin.present.*` imports:

```kotlin
import com.khosravi.devin.present.uikit.compose.LogDetailDialogHost
```

- [ ] **Step 2: Add the host field**

In the class body, near the other fields (e.g. right after the `_binding`/`binding` pair):

```kotlin
private val logDetailDialogHost by lazy { LogDetailDialogHost(this, binding.root) }
```

- [ ] **Step 3: Replace the call site**

Change:

```kotlin
    private fun onTextLogItemClick(item: TextLogItem) {
        LogDetailDialog.newInstance(item.data)
            .show(supportFragmentManager, LogDetailDialog.TAG)
    }
```

to:

```kotlin
    private fun onTextLogItemClick(item: TextLogItem) {
        logDetailDialogHost.show(item.data)
    }
```

- [ ] **Step 4: Verify the full module compiles**

Run:

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:assembleDebug
```

Expected: `BUILD SUCCESSFUL`. Both call sites are fixed, the old DialogFragment/XML are gone, and the APK builds.

- [ ] **Step 5: Commit point** — full migration compiles end-to-end. Stop here; ask before committing.

---

### Task 10: Manual verification — `LogActivity`

**Files:** none (manual testing only, per spec)

- [ ] **Step 1: Install and launch**

```bash
JAVA_HOME=/Users/nasser/Library/Java/JavaVirtualMachines/corretto-17.0.8.1/Contents/Home ./gradlew :present-app:installDebug
```

Launch the app, get to `LogActivity` with at least one text log visible (use `sample-app` to generate one if the log list is empty).

- [ ] **Step 2: Open the dialog**

Tap a text log item. Confirm: a dialog appears showing tag, message, and meta (if present) text — matching what the old XML dialog showed.

- [ ] **Step 3: Check scrolling**

Tap a log item with a long message (or temporarily log one long string from `sample-app` if none exists). Confirm the dialog content scrolls instead of overflowing off-screen.

- [ ] **Step 4: Check dismissal**

Confirm the dialog dismisses when tapping outside it, and when pressing the system back button.

- [ ] **Step 5: Check theme toggle**

In the app's theme setting, switch between light and dark. Reopen the dialog in each mode. Confirm text is legible in both (colors come from `DevinTheme`'s `LightColors`/`DarkColors`, not the XML theme — visual mismatch with the rest of the XML-based UI is expected and acceptable per the spec's Out of Scope).

---

### Task 11: Manual verification — `ImportLogActivity`

**Files:** none (manual testing only, per spec)

- [ ] **Step 1: Trigger an import**

From `LogActivity`, use the import-JSON-file action to open `ImportLogActivity` with a previously exported log file.

- [ ] **Step 2: Open the dialog**

Tap a text log item in the imported list. Confirm the same dialog behavior as Task 10 Steps 2-4 (content correct, scrolls, dismisses on outside-tap/back).

- [ ] **Step 3: Commit point** — manual verification passed on both screens. Stop here; ask before committing the final state.
