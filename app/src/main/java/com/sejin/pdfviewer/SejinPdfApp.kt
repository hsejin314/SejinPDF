package com.sejin.pdfviewer

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.color.DynamicColors
import com.sejin.pdfviewer.pdf.PdfDocument

class SejinPdfApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(AppSettings.themeMode(this))
        DynamicColors.applyToActivitiesIfAvailable(this)
        PdfDocument.deleteLeftoverCopies(this)
    }
}
