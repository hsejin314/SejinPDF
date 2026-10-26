package com.sejin.pdfviewer.files

import android.content.Context
import android.content.pm.PackageManager

/**
 * Google Drive reaches the system file picker through the Drive app's document provider, so
 * Drive only shows up there when that app is installed, enabled and signed in.
 */
object GoogleDrive {
    const val PACKAGE = "com.google.android.apps.docs"
    private const val PROVIDER_AUTHORITY = "com.google.android.apps.docs.storage"

    enum class Status {
        /** The Drive app's provider is available to the system picker. */
        READY,
        NOT_INSTALLED,
        DISABLED,

        /** Installed and enabled, but its provider isn't registered (often: never signed in). */
        NO_PROVIDER,
    }

    fun status(context: Context): Status {
        val packageManager = context.packageManager
        val info = try {
            packageManager.getApplicationInfo(PACKAGE, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return Status.NOT_INSTALLED
        }
        if (!info.enabled) return Status.DISABLED
        @Suppress("DEPRECATION")
        val provider = packageManager.resolveContentProvider(PROVIDER_AUTHORITY, 0)
        return if (provider == null) Status.NO_PROVIDER else Status.READY
    }
}
