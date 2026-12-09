package com.khosravi.devin.present.launcher

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import com.khosravi.devin.present.R
import java.util.UUID
import javax.inject.Inject

/** The selected client's installed metadata; either field is null when the client cannot be resolved. */
data class ShortcutClient(val label: String?, val icon: Bitmap?)

/**
 * The outcome of a pin request. [Requested] means the launcher accepted the request, not that the user placed the
 * shortcut on their home screen.
 */
sealed interface ShortcutRequestResult {
    data object Requested : ShortcutRequestResult
    data object Unsupported : ShortcutRequestResult
    data object Failed : ShortcutRequestResult
}

/**
 * Loads a client's metadata and submits launcher-owned pinned shortcuts that launch the client directly, without a
 * Devin screen. Holds no state and persists nothing.
 */
class HomeScreenShortcuts @Inject constructor(context: Context) {

    private val context: Context = context.applicationContext

    /** Blocking package-manager read; call from [kotlinx.coroutines.Dispatchers.IO]. */
    fun loadClient(packageId: String): ShortcutClient = try {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(packageId, 0)
        ShortcutClient(
            label = pm.getApplicationLabel(info).toString(),
            icon = info.loadIcon(pm)?.toSizedBitmap(),
        )
    } catch (_: PackageManager.NameNotFoundException) {
        ShortcutClient(label = null, icon = null)
    }

    /**
     * Submits a pin request. Called synchronously from the foreground confirmation action: although the API is
     * worker-thread capable, Android requires a foreground activity, so it must not be lost to coroutine scheduling.
     */
    fun requestPin(clientId: String, input: LaunchInput, name: String, client: ShortcutClient): ShortcutRequestResult =
        try {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
                ShortcutRequestResult.Unsupported
            } else {
                val accepted = ShortcutManagerCompat.requestPinShortcut(
                    context, buildShortcut(clientId, input, name, client), null
                )
                if (accepted) ShortcutRequestResult.Requested else ShortcutRequestResult.Unsupported
            }
        } catch (_: IllegalStateException) {
            ShortcutRequestResult.Failed
        } catch (_: SecurityException) {
            ShortcutRequestResult.Failed
        } catch (_: RuntimeException) {
            ShortcutRequestResult.Failed
        }

    /** The real shortcut payload, kept separate so it can be inspected without the framework's pin call. */
    internal fun buildShortcut(
        clientId: String,
        input: LaunchInput,
        name: String,
        client: ShortcutClient,
    ): ShortcutInfoCompat {
        val icon = (client.icon ?: devinFallbackIcon()).let { IconCompat.createWithBitmap(it) }
        return ShortcutInfoCompat.Builder(context, UUID.randomUUID().toString())
            .setShortLabel(name.trim())
            .setIntent(clientLaunchIntent(clientId, input))
            .setIcon(icon)
            .build()
    }

    private fun devinFallbackIcon(): Bitmap {
        val drawable = ContextCompat.getDrawable(context, R.drawable.ic_logo)
            ?: return Bitmap.createBitmap(iconSize(), iconSize(), Bitmap.Config.ARGB_8888)
        return drawable.toSizedBitmap()
    }

    private fun Drawable.toSizedBitmap(): Bitmap {
        val size = iconSize()
        return toBitmap(size, size)
    }

    /** The launcher's preferred icon edge on API 26+, else the historical 128 px. */
    private fun iconSize(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(ShortcutManager::class.java)
            val width = manager?.iconMaxWidth ?: 0
            val height = manager?.iconMaxHeight ?: 0
            if (width > 0 && height > 0) return minOf(width, height)
        }
        return FALLBACK_ICON_SIZE
    }

    private companion object {
        const val FALLBACK_ICON_SIZE = 128
    }
}
