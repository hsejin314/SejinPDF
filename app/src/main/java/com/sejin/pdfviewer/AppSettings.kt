package com.sejin.pdfviewer

import android.content.Context
import android.content.pm.ActivityInfo
import androidx.appcompat.app.AppCompatDelegate

object AppSettings {
    private const val PREFS = "settings"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_NIGHT_PAGES = "night_pages"
    private const val KEY_ORIENTATION = "orientation"
    private const val KEY_FILE_SORT = "file_sort"
    private const val KEY_SPREAD_MODE = "spread_mode"

    val THEME_MODES = intArrayOf(
        AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
        AppCompatDelegate.MODE_NIGHT_NO,
        AppCompatDelegate.MODE_NIGHT_YES,
    )

    /**
     * Screen orientations offered in the viewer: follow the device, portrait, landscape.
     * "Follow the device" uses the sensor even when the phone's auto-rotate is off (the Galaxy
     * default); otherwise a landscape screen could only be turned back with the rotate button
     * in the navigation bar, which is hidden while reading full screen.
     */
    val ORIENTATIONS = intArrayOf(
        ActivityInfo.SCREEN_ORIENTATION_SENSOR,
        ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,
    )

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun themeMode(context: Context): Int =
        prefs(context).getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

    fun setThemeMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_THEME_MODE, mode).apply()
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    /** Whether PDF pages are drawn with inverted colors. */
    fun nightPages(context: Context): Boolean = prefs(context).getBoolean(KEY_NIGHT_PAGES, false)

    fun setNightPages(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NIGHT_PAGES, enabled).apply()
    }

    /** One of [ORIENTATIONS]; values saved by older versions count as following the device. */
    fun orientation(context: Context): Int =
        prefs(context).getInt(KEY_ORIENTATION, ORIENTATIONS[0]).takeIf { it in ORIENTATIONS } ?: ORIENTATIONS[0]

    fun setOrientation(context: Context, orientation: Int) {
        prefs(context).edit().putInt(KEY_ORIENTATION, orientation).apply()
    }

    /** Index into the file manager's sort options. */
    fun fileSort(context: Context): Int = prefs(context).getInt(KEY_FILE_SORT, 0)

    fun setFileSort(context: Context, sort: Int) {
        prefs(context).edit().putInt(KEY_FILE_SORT, sort).apply()
    }

    /** Ordinal of the viewer's page arrangement (PdfDocumentView.SpreadMode); 0 is automatic. */
    fun spreadMode(context: Context): Int = prefs(context).getInt(KEY_SPREAD_MODE, 0).coerceIn(0, 3)

    fun setSpreadMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_SPREAD_MODE, mode).apply()
    }
}
