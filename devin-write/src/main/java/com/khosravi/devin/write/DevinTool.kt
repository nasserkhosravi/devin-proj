package com.khosravi.devin.write

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import com.khosravi.devin.api.DevinImageLogger
import com.khosravi.devin.api.DevinLogger
import com.khosravi.devin.read.DevinUriHelper
import com.khosravi.devin.write.api.DevinLogCore
import com.khosravi.devin.write.room.DevinDB
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class DevinTool private constructor(
    val logger: DevinLogger?,
    val imageLogger: DevinImageLogger?,
    private val logCore: LogCore? = null,
    private val isInstalledDevinContentProvider: Boolean?,
    private val inAppContext: Context? = null,
) {

    /**
     * Whether a Devin presenter application (one hosting the Devin `ContentProvider`, e.g. the
     * present-app) was reachable when [init] ran. Call this after [init] to learn if logs are
     * actually being consumed somewhere:
     * - `true`: a presenter is installed - this app registered itself as a client and written
     *   logs can be read by it.
     * - `false`: Devin did not register with a presenter. The in-app store can still receive logs.
     * - `null`: the state is unknown because Devin was initialized with `isEnable = false`, in
     *   which case no attempt was made to reach a provider.
     *
     * The result is a snapshot taken once during [init]; installing a presenter app afterwards
     * is not detected until the process restarts and [init] runs again.
     */
    fun isProviderInstalled(): Boolean? = isInstalledDevinContentProvider

    /**
     * Give available [DevinLogCore] instance.
     */
    fun connectPlugin(action: (logCore: DevinLogCore) -> Unit) {
        logCore?.let { action.invoke(it) }
    }

    /** Prepares the Android share chooser for the client menu to launch. */
    suspend fun prepareLogReport(preset: LogReportPreset): Intent? {
        val context = inAppContext ?: return null
        return withContext(Dispatchers.IO) {
            logCore?.awaitPendingWrites(1_000)
            InAppLogReport.prepare(context, preset)
        }
    }

    /**
     * Builds the [JSONObject] passed as `presenterConfig` to [DevinTool.init], without hand-nesting
     * [JSONObject]/[JSONArray] calls. Keep this class's public API (method names/signatures)
     * identical to the `devin-write-no-op` module's version so call sites compile unchanged across
     * build variants - the no-op module's bodies are empty, like every other method there.
     */
    class PresenterConfigBuilder {
        private var logPassword: String? = null
        private val whitelistGroups = mutableListOf<GroupSpec>()
        private var uncategorizedGroup: GroupSpec? = null

        fun logPassword(password: String) = apply {
            this.logPassword = password
        }

        /**
         * Adds a notification group restricted to specific tags, titled with [name]: the
         * presenter posts a notification whenever a log whose tag is one of [tags] arrives.
         * Call this once per group, e.g. `putNotificationWhitelistGroup("Errors", "crash",
         * "http_5xx")` and `putNotificationWhitelistGroup("Network", "dvn_okhttp")`.
         *
         * A log's tag is checked against every whitelist group in the order this method was
         * called - the first group whose tags contain it wins, so listing the same tag in two
         * groups only ever notifies under the first one. A tag not listed in any whitelist
         * group, and not covered by [setNotificationUncategorizedGroup], produces no
         * notification - that's the default for every tag you don't mention here.
         *
         * [color], if given, is a `"#RRGGBB"`/`"#AARRGGBB"` hex string tinting that group's
         * notification (e.g. `color = "#FF0000"` for red) - an invalid hex string is ignored
         * (no tint), not an error.
         */
        fun putNotificationWhitelistGroup(name: String, vararg tags: String, color: String? = null) = apply {
            whitelistGroups.add(GroupSpec(name, tags.toList(), color))
        }

        /**
         * Sets the single catch-all notification group, titled with [name], for tags not
         * claimed by any [putNotificationWhitelistGroup] group, e.g.
         * `setNotificationUncategorizedGroup("Others")`. Calling this again replaces the
         * previous uncategorized group rather than adding another one - only one catch-all
         * makes sense.
         *
         * This group is always checked last, after every whitelist group, regardless of call
         * order relative to [putNotificationWhitelistGroup] - it never "steals" a tag a
         * whitelist group would have claimed. Don't call this if you don't want a catch-all;
         * tags outside every whitelist group will then simply produce no notification.
         *
         * [color] works the same as on [putNotificationWhitelistGroup].
         */
        fun setNotificationUncategorizedGroup(name: String, color: String? = null) = apply {
            uncategorizedGroup = GroupSpec(name, listOf(WILDCARD_TAG), color)
        }

        fun build(): JSONObject {
            val json = JSONObject()
            logPassword?.let { json.put(KEY_LOG_PASSWORD, it) }
            addNotificationGroups(json)
            return json
        }

        private fun addNotificationGroups(json: JSONObject) {
            if (whitelistGroups.isNotEmpty() || uncategorizedGroup != null) {
                val groups = JSONArray()
                whitelistGroups.forEach { groups.put(it.toJson()) }
                uncategorizedGroup?.let { groups.put(it.toJson()) }
                json.put(
                    KEY_LOG_NOTIFICATIONS,
                    JSONObject().put(KEY_ENABLED, true).put(KEY_GROUPS, groups)
                )
            }
        }

        private fun GroupSpec.toJson(): JSONObject = JSONObject()
            .put(KEY_NAME, name)
            .put(KEY_TAGS, JSONArray(tags))
            .apply { color?.let { put(KEY_COLOR, it) } }

        private data class GroupSpec(
            val name: String,
            val tags: List<String>,
            val color: String?,
        )

        private companion object {
            const val KEY_LOG_PASSWORD = "logPassword"
            const val KEY_LOG_NOTIFICATIONS = "logNotifications"
            const val KEY_ENABLED = "enabled"
            const val KEY_GROUPS = "groups"
            const val KEY_NAME = "name"
            const val KEY_TAGS = "tags"
            const val KEY_COLOR = "color"
            const val WILDCARD_TAG = "*"
        }
    }

    companion object {
        //sync API to no-op version
        private const val TAG = "DevinTool"

        @Volatile
        private var instance: DevinTool? = null


        private fun create(
            appContext: Context,
            isEnable: Boolean,
            presenterConfig: JSONObject?,
            trustedPresenters: List<TrustedPresenter>,
            inAppStore: InAppStoreConfig?,
        ): DevinTool {
            val packageName = appContext.packageName
            if (!isEnable) {
                disableComponent(appContext, packageName, DevinContentProvider::class.java.name)
                return DevinTool(null, null, null, null)
            }

            val localAuthority = inAppStore?.let {
                val authority = DevinInAppContentProvider.authority(appContext)
                val provider = appContext.packageManager.resolveContentProvider(authority, 0)
                check(provider?.packageName == packageName &&
                    provider.name == DevinInAppContentProvider::class.java.name && !provider.exported) {
                    "Declare DevinInAppContentProvider with authority $authority and android:exported=false"
                }
                val reportAuthority = DevinReportFileProvider.authority(appContext)
                val reportProvider = appContext.packageManager.resolveContentProvider(
                    reportAuthority,
                    PackageManager.GET_META_DATA,
                )
                check(
                    reportProvider?.packageName == packageName &&
                        reportProvider.name == DevinReportFileProvider::class.java.name &&
                        !reportProvider.exported &&
                        reportProvider.grantUriPermissions &&
                        reportProvider.metaData?.containsKey(DevinReportFileProvider.META_DATA_FILE_PROVIDER_PATHS) == true
                ) {
                    "Declare DevinReportFileProvider with authority $reportAuthority, android:exported=false, " +
                        "android:grantUriPermissions=true, and ${DevinReportFileProvider.META_DATA_FILE_PROVIDER_PATHS} meta-data"
                }
                authority
            }
            val registrationUri = DevinUriHelper.getClientListUri()
            if (inAppStore != null && localAuthority != null) {
                startRetention(appContext, localAuthority, inAppStore)
            }

            val verifier = trustedPresenters.takeIf { it.isNotEmpty() }?.let { PresenterVerifier(appContext, it) }
            val hasPresenter = (inAppStore?.mirrorToPresenter != false) &&
                verifier?.isAllowed() != false && try {
                    appContext.contentResolver.insert(
                        registrationUri,
                        DevinContentProvider.contentValuePutClient(packageName, presenterConfig),
                    )
                    true
                } catch (e: Exception) {
                    Log.d(TAG, "Devin presenter registration failed", e)
                    false
                }

            val presenterCore = if (hasPresenter) LogCore(appContext, true, verifier) else null
            val logCore = localAuthority?.let { LogCore(appContext, true, authority = it, mirror = presenterCore) }
                ?: presenterCore
                ?: return DevinTool(null, null, null, false)
            return DevinTool(LoggerImpl(logCore), DevinImageLoggerImpl(logCore), logCore, hasPresenter, appContext.takeIf { localAuthority != null })
        }

        private fun startRetention(appContext: Context, authority: String, config: InAppStoreConfig) {
            CoroutineScope(Dispatchers.IO).launch {
                val prefs = appContext.getSharedPreferences("devin-in-app", Context.MODE_PRIVATE)
                val contentDir = DevinInAppContentProvider.contentDirectoryFor(appContext)
                var registered = false
                while (isActive) {
                    try {
                        if (!registered) {
                            val uri = DevinUriHelper.getClientListUri().buildUpon().authority(authority).build()
                            val values = DevinContentProvider.contentValuePutClient(appContext.packageName, null)
                            checkNotNull(appContext.contentResolver.insert(uri, values))
                            registered = true
                        }
                        val db = DevinDB.getInAppInstance(appContext).openHelper.writableDatabase
                        val result = RetentionCleaner(db, contentDir).trim(
                            config.maxAgeDays, config.maxLogCount, prefs.getLong("lastVacuumAt", 0L),
                        )
                        if (result.vacuumed) {
                            prefs.edit().putLong("lastVacuumAt", System.currentTimeMillis()).apply()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "In-app log retention failed", e)
                    }
                    delay(TimeUnit.MINUTES.toMillis(5))
                }
            }
        }

        fun get(): DevinTool? = instance

        fun init(context: Context) {
            if (instance == null) {
                init(context, null)
            }
        }

        fun init(context: Context, isEnable: Boolean? = null, presenterConfig: JSONObject? = null) {
            init(context, isEnable, presenterConfig, trustedPresenters = emptyList())
        }

        /**
         * Like [init], but logs are only sent to one of [trustedPresenters]: the app holding Devin's provider must
         * match one entry's package name and be signed with one of its certificates. Otherwise nothing is sent,
         * not even this app's registration and [presenterConfig], [logger] and [imageLogger] are `null`,
         * [isProviderInstalled] is `false`, and a warning is logged once. The check runs again whenever a new
         * connection to the presenter is made, so a presenter replaced while the app runs is caught too.
         *
         * An empty list accepts any presenter, which is the behavior of the other [init] overloads.
         */
        fun init(context: Context, isEnable: Boolean?, presenterConfig: JSONObject?, trustedPresenters: List<TrustedPresenter>) {
            init(context, isEnable, presenterConfig, trustedPresenters, inAppStore = null)
        }

        /** Opts into client-owned storage. Set [isEnable] to true in a non-debuggable build. */
        @Synchronized
        fun init(
            context: Context,
            isEnable: Boolean? = null,
            presenterConfig: JSONObject? = null,
            trustedPresenters: List<TrustedPresenter> = emptyList(),
            inAppStore: InAppStoreConfig?,
        ) {
            if (instance == null) {
                val enabled = isEnable ?: context.isDebuggable()
                instance = create(context.applicationContext, enabled, presenterConfig, trustedPresenters, inAppStore)
            }
        }

        private fun Context.isDebuggable() = ((applicationContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)

        private fun disableComponent(context: Context, packageName: String, componentClassName: String) {
            try {
                val componentName = ComponentName(packageName, componentClassName)
                context.applicationContext.packageManager.setComponentEnabledSetting(
                    componentName, PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            } catch (e: kotlin.Exception) {
                Log.e(TAG, "Error in disabling $componentClassName")
            }

        }
    }
}