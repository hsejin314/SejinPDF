package com.sejin.pdfviewer

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

object AppSettings {
    private const val PREFS = "settings"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_NIGHT_PAGES = "night_pages"

    val THEME_MODES = intArrayOf(
        AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
        AppCompatDelegate.MODE_NIGHT_NO,
        AppCompatDelegate.MODE_NIGHT_YES,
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
}
