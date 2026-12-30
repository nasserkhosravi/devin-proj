package com.khosravi.devin.write

import android.content.Context
import android.content.pm.ProviderInfo
import com.khosravi.devin.write.room.DevinDB
import java.io.File

/**
 * Declare this provider in the client manifest with authority `${applicationId}.devin`
 * and `android:exported="false"` when using [InAppStoreConfig].
 */
class DevinInAppContentProvider : DevinContentProvider() {
    override fun attachInfo(context: Context, info: ProviderInfo) {
        check(!info.exported && !info.grantUriPermissions && info.authority == authority(context)) {
            "DevinInAppContentProvider requires the app's Devin authority and private access"
        }
        super.attachInfo(context, info)
    }

    override fun providerAuthority(context: Context) = authority(context)
    override fun database(context: Context) = DevinDB.getInAppInstance(context)
    override fun contentDirectory(context: Context) = contentDirectoryFor(context)

    internal companion object {
        fun contentDirectoryFor(context: Context) = File(context.filesDir, "devin-in-app")

        fun authority(context: Context) = "${context.packageName}.devin"
    }
}
