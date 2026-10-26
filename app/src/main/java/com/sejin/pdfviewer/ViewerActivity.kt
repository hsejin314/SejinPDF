package com.sejin.pdfviewer

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputLayout
import com.sejin.pdfviewer.pdf.PdfDocument
import com.sejin.pdfviewer.pdf.PdfDocumentView
import com.sejin.pdfviewer.pdf.PdfOpenException
import java.io.FileOutputStream
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

/** Shows one PDF. Opened from the home screen or from other apps ("Open with"). */
class ViewerActivity : AppCompatActivity(), PdfDocumentView.Listener {

    private lateinit var root: View
    private lateinit var pdfView: PdfDocumentView
    private lateinit var appBar: View
    private lateinit var toolbar: MaterialToolbar
    private lateinit var bottomBar: View
    private lateinit var pageLabel: TextView
    private lateinit var pageSlider: Slider
    private lateinit var pageBadge: TextView
    private lateinit var progress: View
    private lateinit var errorText: TextView
    private lateinit var thumbnailPanel: View
    private lateinit var thumbnailGrid: RecyclerView

    private lateinit var recentFiles: RecentFilesStore
    private lateinit var uri: Uri
    private var document: PdfDocument? = null
    private var thumbnailAdapter: ThumbnailAdapter? = null
    private var uiVisible = true
    private var sliderTracking = false
    private var gridPadding = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hidePageBadge = Runnable { pageBadge.animate().alpha(0f).setDuration(BADGE_FADE_MS).start() }
    private val closeThumbnailsOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showThumbnails(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val data = intent?.data
        if (data == null) {
            finish()
            return
        }
        uri = data
        recentFiles = RecentFilesStore(this)
        setContentView(R.layout.activity_viewer)

        root = findViewById(R.id.root)
        pdfView = findViewById(R.id.pdf_view)
        appBar = findViewById(R.id.app_bar)
        toolbar = findViewById(R.id.toolbar)
        bottomBar = findViewById(R.id.bottom_bar)
        pageLabel = findViewById(R.id.page_label)
        pageSlider = findViewById(R.id.page_slider)
        pageBadge = findViewById(R.id.page_badge)
        progress = findViewById(R.id.progress)
        errorText = findViewById(R.id.error_text)
        thumbnailPanel = findViewById(R.id.thumbnail_panel)
        thumbnailGrid = findViewById(R.id.thumbnail_grid)
        gridPadding = resources.getDimensionPixelSize(R.dimen.thumbnail_grid_padding)

        onBackPressedDispatcher.addCallback(this, closeThumbnailsOnBack)
        setUpToolbar()
        setUpInsets()
        setUpPageControls()
        thumbnailGrid.layoutManager = GridLayoutManager(this, thumbnailSpanCount())

        pdfView.listener = this
        pdfView.nightMode = AppSettings.nightPages(this)
        updateNightModeItem()

        val initialPage = savedInstanceState?.getInt(STATE_PAGE, -1)?.takeIf { it >= 0 }
            ?: recentFiles.find(uri)?.lastPage
            ?: 0
        loadDocument(initialPage)
    }

    override fun onPause() {
        super.onPause()
        val document = document ?: return
        recentFiles.updatePosition(uri, pdfView.currentPage, document.pageCount)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (document != null) outState.putInt(STATE_PAGE, pdfView.currentPage)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(hidePageBadge)
        if (::pdfView.isInitialized) pdfView.setDocument(null)
        document?.close()
        document = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        (thumbnailGrid.layoutManager as? GridLayoutManager)?.spanCount = thumbnailSpanCount()
    }

    override fun onPageChanged(page: Int, pageCount: Int) {
        val text = getString(R.string.page_indicator, page + 1, pageCount)
        pageLabel.text = text
        if (!sliderTracking && pageCount > 1) pageSlider.value = (page + 1).toFloat()
        thumbnailAdapter?.currentPage = page
        if (!uiVisible) {
            pageBadge.text = text
            pageBadge.animate().cancel()
            pageBadge.alpha = 1f
            mainHandler.removeCallbacks(hidePageBadge)
            mainHandler.postDelayed(hidePageBadge, BADGE_VISIBLE_MS)
        }
    }

    override fun onSingleTap() {
        if (document != null) setUiVisible(!uiVisible)
    }

    private fun setUpToolbar() {
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_thumbnails -> {
                    showThumbnails(!thumbnailPanel.isVisible)
                    true
                }
                R.id.action_night_mode -> {
                    toggleNightMode()
                    true
                }
                R.id.action_go_to_page -> {
                    showGoToPageDialog()
                    true
                }
                else -> false
            }
        }
    }

    private fun setUpInsets() {
        val barPadding = resources.getDimensionPixelSize(R.dimen.bottom_bar_padding)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            // Ignore visibility so the bars keep their size while the system bars are hidden.
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val left = max(bars.left, cutout.left)
            val right = max(bars.right, cutout.right)
            appBar.setPadding(left, bars.top, right, 0)
            bottomBar.setPadding(left + barPadding, barPadding, right + barPadding, bars.bottom + barPadding)
            thumbnailGrid.setPadding(
                left + gridPadding,
                thumbnailGrid.paddingTop,
                right + gridPadding,
                bars.bottom + gridPadding,
            )
            insets
        }
        val onBarLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateViewportInsets() }
        appBar.addOnLayoutChangeListener(onBarLayout)
        bottomBar.addOnLayoutChangeListener(onBarLayout)
    }

    private fun updateViewportInsets() {
        val bottom = if (bottomBar.visibility == View.GONE) 0 else bottomBar.height
        pdfView.setViewportInsets(appBar.height, bottom)
        val gridTop = appBar.height + gridPadding
        if (thumbnailGrid.paddingTop != gridTop) {
            thumbnailGrid.setPadding(thumbnailGrid.paddingLeft, gridTop, thumbnailGrid.paddingRight, thumbnailGrid.paddingBottom)
        }
    }

    private fun setUpPageControls() {
        pageSlider.setLabelFormatter { value -> value.roundToInt().toString() }
        pageSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) pdfView.goToPage(value.roundToInt() - 1)
        }
        pageSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                sliderTracking = true
            }

            override fun onStopTrackingTouch(slider: Slider) {
                sliderTracking = false
            }
        })
        pageLabel.setOnClickListener { showGoToPageDialog() }
    }

    private fun loadDocument(initialPage: Int) {
        progress.isVisible = true
        val appContext = applicationContext
        val uri = uri
        thread(name = "pdf-open") {
            val name = queryDisplayName(appContext, uri)
            val result = runCatching { PdfDocument.open(appContext, uri) }
            mainHandler.post {
                val document = result.getOrNull()
                if (isDestroyed) {
                    document?.close()
                    return@post
                }
                progress.isVisible = false
                if (document != null) {
                    onDocumentLoaded(document, name, initialPage)
                } else {
                    showError(result.exceptionOrNull())
                }
            }
        }
    }

    private fun onDocumentLoaded(document: PdfDocument, name: String, initialPage: Int) {
        this.document = document
        toolbar.title = name
        val page = initialPage.coerceIn(0, document.pageCount - 1)
        if (document.pageCount > 1) {
            pageSlider.valueTo = document.pageCount.toFloat()
            pageSlider.value = (page + 1).toFloat()
            bottomBar.isVisible = true
        } else {
            bottomBar.isVisible = false
        }
        updateViewportInsets()
        pdfView.setDocument(document, page)
        onPageChanged(page, document.pageCount)

        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            // Opened from another app without lasting access; it may not reopen from the recent list.
        }
        recentFiles.add(RecentFile(uri, name, page, document.pageCount, System.currentTimeMillis()))
        saveRecentThumbnail(document)
    }

    private fun showError(error: Throwable?) {
        val reason = (error as? PdfOpenException)?.reason ?: PdfOpenException.Reason.UNREADABLE
        errorText.setText(
            when (reason) {
                PdfOpenException.Reason.NO_ACCESS -> R.string.error_no_access
                PdfOpenException.Reason.NOT_FOUND -> R.string.error_not_found
                PdfOpenException.Reason.PASSWORD_PROTECTED -> R.string.error_password
                PdfOpenException.Reason.UNREADABLE -> R.string.error_unreadable
            },
        )
        errorText.isVisible = true
        bottomBar.isVisible = false
        val gone = reason == PdfOpenException.Reason.NO_ACCESS || reason == PdfOpenException.Reason.NOT_FOUND
        if (gone && intent.getBooleanExtra(EXTRA_FROM_RECENTS, false)) recentFiles.remove(uri)
    }

    private fun saveRecentThumbnail(document: PdfDocument) {
        val file = recentFiles.thumbnailFile(uri)
        document.execute {
            val width = RECENT_THUMBNAIL_WIDTH
            val height = (width * document.pageHeight(0) / document.pageWidth(0)).roundToInt().coerceIn(1, width * 3)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            document.renderPage(0, bitmap, null, null)
            file.parentFile?.mkdirs()
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun toggleNightMode() {
        val enabled = !pdfView.nightMode
        pdfView.nightMode = enabled
        thumbnailAdapter?.nightMode = enabled
        AppSettings.setNightPages(this, enabled)
        updateNightModeItem()
    }

    private fun updateNightModeItem() {
        val item = toolbar.menu.findItem(R.id.action_night_mode) ?: return
        val on = pdfView.nightMode
        item.setIcon(if (on) R.drawable.ic_night_on else R.drawable.ic_night_off)
        item.setTitle(if (on) R.string.night_mode_turn_off else R.string.night_mode_turn_on)
    }

    private fun setUiVisible(visible: Boolean) {
        if (uiVisible == visible) return
        uiVisible = visible
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (visible) {
            controller.show(WindowInsetsCompat.Type.systemBars())
            appBar.animate().translationY(0f).alpha(1f).setDuration(UI_ANIMATION_MS).start()
            bottomBar.animate().translationY(0f).alpha(1f).setDuration(UI_ANIMATION_MS).start()
            mainHandler.removeCallbacks(hidePageBadge)
            hidePageBadge.run()
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            appBar.animate().translationY(-appBar.height.toFloat()).alpha(0f).setDuration(UI_ANIMATION_MS).start()
            bottomBar.animate().translationY(bottomBar.height.toFloat()).alpha(0f).setDuration(UI_ANIMATION_MS).start()
        }
    }

    private fun showThumbnails(show: Boolean) {
        val document = document ?: return
        if (show) {
            setUiVisible(true)
            val adapter = thumbnailAdapter ?: createThumbnailAdapter(document).also {
                thumbnailAdapter = it
                thumbnailGrid.adapter = it
            }
            adapter.currentPage = pdfView.currentPage
            thumbnailPanel.isVisible = true
            (thumbnailGrid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(pdfView.currentPage, 0)
        } else {
            thumbnailPanel.isVisible = false
        }
        closeThumbnailsOnBack.isEnabled = show
    }

    private fun createThumbnailAdapter(document: PdfDocument): ThumbnailAdapter {
        val width = (resources.displayMetrics.widthPixels / thumbnailSpanCount()).coerceAtMost(MAX_THUMBNAIL_WIDTH)
        val adapter = ThumbnailAdapter(document, width) { page ->
            pdfView.goToPage(page)
            showThumbnails(false)
        }
        adapter.nightMode = pdfView.nightMode
        return adapter
    }

    private fun thumbnailSpanCount(): Int = max(3, resources.configuration.screenWidthDp / THUMBNAIL_COLUMN_DP)

    private fun showGoToPageDialog() {
        val document = document ?: return
        val view = layoutInflater.inflate(R.layout.dialog_go_to_page, null)
        val input = view.findViewById<EditText>(R.id.page_input)
        view.findViewById<TextInputLayout>(R.id.page_input_layout).hint =
            getString(R.string.go_to_page_hint, document.pageCount)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.go_to_page)
            .setView(view)
            .setPositiveButton(R.string.go) { _, _ ->
                input.text.toString().trim().toIntOrNull()?.let { pdfView.goToPage(it - 1) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
                true
            } else {
                false
            }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    companion object {
        const val EXTRA_FROM_RECENTS = "com.sejin.pdfviewer.FROM_RECENTS"
        private const val STATE_PAGE = "page"
        private const val UI_ANIMATION_MS = 200L
        private const val BADGE_VISIBLE_MS = 1200L
        private const val BADGE_FADE_MS = 250L
        private const val RECENT_THUMBNAIL_WIDTH = 200
        private const val MAX_THUMBNAIL_WIDTH = 480
        private const val THUMBNAIL_COLUMN_DP = 140

        private fun queryDisplayName(context: Context, uri: Uri): String {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) cursor.getString(index)?.let { return it }
                    }
                }
            } catch (e: Exception) {
                // Fall back to the last path segment.
            }
            return uri.lastPathSegment?.substringAfterLast('/') ?: context.getString(R.string.untitled)
        }
    }
}
