# In-app logs and problem reports

With the real `devin-write` dependency, declare these providers inside the
`<application>` element of the monitoring variant's Android manifest.

```xml
<provider
    android:name="com.khosravi.devin.write.DevinInAppContentProvider"
    android:authorities="${applicationId}.devin"
    android:exported="false" />
<provider
    android:name="com.khosravi.devin.write.DevinReportFileProvider"
    android:authorities="${applicationId}.devin.reports"
    android:exported="false"
    android:grantUriPermissions="true">
    <meta-data
        android:name="android.support.FILE_PROVIDER_PATHS"
        android:resource="@xml/devin_report_paths" />
</provider>
```

Initialize before logging. Set `mirrorToPresenter = false` to keep logs only
in the client app. The default mirrors to a presenter available at
initialization. Pass `trustedPresenters` if mirroring must be limited to
specific presenter packages and signing certificates.

```kotlin
DevinTool.init(
    applicationContext,
    isEnable = true,
    inAppStore = InAppStoreConfig(mirrorToPresenter = false),
)
```

In the coroutine for your **Report a problem** menu action, prepare the
chooser with your app's preset and launch it from the activity.

```kotlin
val preset = LogReportPreset(tagWhitelist = setOf("crash", "dvn_okhttp"), upToDays = 1)
DevinTool.get()?.prepareLogReport(preset)?.let { startActivity(it) }
```

An empty whitelist includes all tags and the index. Retention removes
logs older than one day by default and can also enforce a count cap via
`InAppStoreConfig`. Put the provider declarations in the manifest for the
variant that uses real `devin-write`. The corresponding Kotlin calls also
compile with `devin-write-no-op`, where report preparation returns null.
