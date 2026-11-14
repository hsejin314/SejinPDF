package com.sejin.pdfviewer

import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.print.PrintManager
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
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
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputLayout
import com.sejin.pdfviewer.annot.AnnotationController
import com.sejin.pdfviewer.annot.AnnotationSettings
import com.sejin.pdfviewer.annot.AnnotationTool
import com.sejin.pdfviewer.pdf.PdfDocument
import com.sejin.pdfviewer.pdf.PdfDocumentView
import com.sejin.pdfviewer.pdf.PdfOpenException
import com.sejin.pdfviewer.viewer.DocumentSession
import com.sejin.pdfviewer.viewer.FlattenedExport
import com.sejin.pdfviewer.viewer.TabsStore
import java.io.FileOutputStream
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shows PDFs in tabs, with pen annotations saved back to the file.
 * Opened from the home screen or from other apps ("Open with").
 */
class ViewerActivity : AppCompatActivity(), PdfDocumentView.Listener, AnnotationController.Listener {

    private lateinit var root: View
    private lateinit var pdfView: PdfDocumentView
    private lateinit var appBar: View
    private lateinit var toolbar: MaterialToolbar
    private lateinit var tabLayout: TabLayout
    private lateinit var bottomContainer: View
    private lateinit var annotationBar: View
    private lateinit var pageBar: View
    private lateinit var pageLabel: TextView
    private lateinit var pageSlider: Slider
    private lateinit var pageBadge: TextView
    private lateinit var progress: View
    private lateinit var errorText: TextView
    private lateinit var thumbnailPanel: View
    private lateinit var thumbnailGrid: RecyclerView
    private lateinit var toolButtons: Map<AnnotationTool, ImageButton>
    private lateinit var styleButton: ImageButton
    private lateinit var fingerButton: ImageButton
    private lateinit var undoButton: ImageButton
    private lateinit var redoButton: ImageButton

    private lateinit var recentFiles: RecentFilesStore
    private lateinit var tabsStore: TabsStore
    private lateinit var annotationSettings: AnnotationSettings
    private lateinit var controller: AnnotationController

    private val sessions = ArrayList<DocumentSession>()
    private var active = -1
    private val activeSession: DocumentSession? get() = sessions.getOrNull(active)

    private var thumbnailAdapter: ThumbnailAdapter? = null
    private var uiVisible = true
    private var sliderTracking = false
    private var gridPadding = 0

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hidePageBadge = Runnable { pageBadge.animate().alpha(0f).setDuration(BADGE_FADE_MS).start() }
    private val clearSaveStatus = Runnable { toolbar.subtitle = null }
    private val autosave = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            for (session in sessions) {
                if (session.shouldAutosave(now)) save(session, quiet = true)
            }
            mainHandler.postDelayed(this, AUTOSAVE_CHECK_MS)
        }
    }

    private val backHandler = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            when {
                thumbnailPanel.isVisible -> showThumbnails(false)
                annotationBar.isVisible -> setAnnotating(false)
                else -> confirmUnsaved { finish() }
            }
        }
    }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            takePermission(uri)
            openTab(uri, fromRecents = false)
        }
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) loadImageForPlacement(uri)
    }

    private var saveAsSession: DocumentSession? = null
    private var afterSaveAs: (() -> Unit)? = null
    private var saveFlattenedSession: DocumentSession? = null
    private val saveFlattened = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val session = saveFlattenedSession
        saveFlattenedSession = null
        val document = session?.document
        if (uri == null || session == null || document == null) return@registerForActivityResult
        Toast.makeText(this, R.string.flattening, Toast.LENGTH_SHORT).show()
        FlattenedExport.create(applicationContext, document, flattenedName(session)) { file ->
            if (file == null) {
                Toast.makeText(this, R.string.flattened_failed, Toast.LENGTH_LONG).show()
                return@create
            }
            FlattenedExport.copyTo(applicationContext, file, uri) { ok ->
                file.parentFile?.deleteRecursively()
                Toast.makeText(this, if (ok) R.string.flattened_saved else R.string.flattened_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private val saveAs = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val session = saveAsSession
        val then = afterSaveAs
        saveAsSession = null
        afterSaveAs = null
        if (uri == null || session == null || session !in sessions) return@registerForActivityResult
        takePermission(uri)
        save(session, target = uri) { result ->
            if (result == DocumentSession.SaveResult.SAVED) {
                session.uri = uri
                session.saveTarget = uri
                session.name = DocumentSession.queryDisplayName(this, uri, session.name)
                session.document?.let { document ->
                    recentFiles.add(RecentFile(uri, session.name, session.page, document.pageCount, System.currentTimeMillis()))
                }
                refreshTabs()
                if (session === activeSession) toolbar.title = session.name
                then?.invoke()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        requestedOrientation = AppSettings.orientation(this)
        recentFiles = RecentFilesStore(this)
        tabsStore = TabsStore(this)
        annotationSettings = AnnotationSettings(this)
        setContentView(R.layout.activity_viewer)
        bindViews()

        controller = AnnotationController(pdfView, annotationSettings, this)
        pdfView.listener = this
        pdfView.inputHandler = controller
        pdfView.nightMode = AppSettings.nightPages(this)
        pdfView.spreadMode = PdfDocumentView.SpreadMode.entries[AppSettings.spreadMode(this)]
        onBackPressedDispatcher.addCallback(this, backHandler)

        setUpToolbar()
        setUpTabs()
        setUpInsets()
        setUpPageControls()
        setUpAnnotationBar()
        thumbnailGrid.layoutManager = GridLayoutManager(this, thumbnailSpanCount())
        updateNightModeItem()

        restoreTabs()
        val uri = intent?.data
        if (uri != null) {
            openTab(uri, intent.getBooleanExtra(EXTRA_FROM_RECENTS, false))
        } else if (sessions.isNotEmpty()) {
            activate(tabsStore.activeIndex().coerceIn(0, sessions.size - 1))
        }
        if (sessions.isEmpty()) finish()
    }

    override fun onResume() {
        super.onResume()
        mainHandler.removeCallbacks(autosave)
        mainHandler.postDelayed(autosave, AUTOSAVE_CHECK_MS)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(autosave)
        rememberActivePosition()
        for (session in sessions) {
            val document = session.document ?: continue
            recentFiles.updatePosition(session.uri, session.page, document.pageCount)
            if (session.writable && session.isDirty) save(session, quiet = true)
        }
        tabsStore.save(sessions, active)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(hidePageBadge)
        mainHandler.removeCallbacks(clearSaveStatus)
        mainHandler.removeCallbacks(autosave)
        if (::pdfView.isInitialized) {
            controller.attach(null, null)
            pdfView.setDocument(null)
        }
        // Sessions keep saving in the background after the activity is gone.
        for (session in sessions) session.close(applicationContext)
        sessions.clear()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        layoutThumbnailPanel()
    }

    /** Page keys, arrows, space and Home/End for tablets with a keyboard. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val document = activeSession?.document ?: return super.onKeyDown(keyCode, event)
        if (pdfView.document !== document) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN -> pdfView.scrollByScreen(PAGE_KEY_FRACTION)
            KeyEvent.KEYCODE_PAGE_UP -> pdfView.scrollByScreen(-PAGE_KEY_FRACTION)
            KeyEvent.KEYCODE_SPACE -> pdfView.scrollByScreen(if (event.isShiftPressed) -PAGE_KEY_FRACTION else PAGE_KEY_FRACTION)
            KeyEvent.KEYCODE_DPAD_DOWN -> pdfView.scrollByScreen(ARROW_KEY_FRACTION)
            KeyEvent.KEYCODE_DPAD_UP -> pdfView.scrollByScreen(-ARROW_KEY_FRACTION)
            KeyEvent.KEYCODE_MOVE_HOME -> pdfView.goToPage(0)
            KeyEvent.KEYCODE_MOVE_END -> pdfView.goToPage(document.pageCount - 1)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    // region Tabs

    private fun restoreTabs() {
        for (tab in tabsStore.load()) {
            sessions.add(DocumentSession(tab.uri, tab.name, tab.page, tab.rotation))
        }
    }

    private fun openTab(uri: Uri, fromRecents: Boolean) {
        val existing = sessions.indexOfFirst { it.uri == uri }
        if (existing >= 0) {
            activate(existing)
            return
        }
        val page = recentFiles.find(uri)?.lastPage ?: 0
        val session = DocumentSession(uri, "", page)
        session.fromRecents = fromRecents
        rememberActivePosition()
        sessions.add(session)
        if (sessions.size > MAX_TABS) {
            // Make room by closing the oldest tab that isn't on screen.
            val oldest = if (active == 0) 1 else 0
            sessions.removeAt(oldest).close(applicationContext)
            if (oldest < active) active--
        }
        refreshTabs()
        activate(sessions.size - 1)
    }

    private fun closeTab(index: Int) {
        val session = sessions.getOrNull(index) ?: return
        confirmUnsaved(listOf(session)) {
            val position = sessions.indexOf(session)
            if (position < 0) return@confirmUnsaved
            val wasActive = position == active
            if (wasActive) {
                controller.attach(null, null)
                pdfView.setDocument(null)
                active = -1
            } else if (position < active) {
                active--
            }
            sessions.removeAt(position)
            session.close(applicationContext)
            if (sessions.isEmpty()) {
                tabsStore.save(sessions, 0)
                finish()
                return@confirmUnsaved
            }
            refreshTabs()
            if (wasActive) activate(position.coerceAtMost(sessions.size - 1)) else tabsStore.save(sessions, active)
        }
    }

    private fun activate(index: Int) {
        val session = sessions.getOrNull(index) ?: return
        if (index != active) rememberActivePosition()
        active = index
        selectTab(index)
        toolbar.title = session.name.ifEmpty { getString(R.string.loading) }
        showThumbnails(false)
        thumbnailAdapter = null
        thumbnailGrid.adapter = null
        errorText.isVisible = false
        when (session.status) {
            DocumentSession.Status.LOADED -> show(session)
            DocumentSession.Status.NOT_LOADED -> load(session, null)
            DocumentSession.Status.LOADING -> showLoading()
            DocumentSession.Status.NEEDS_PASSWORD -> {
                showLoading()
                askPassword(session, wrong = false)
            }
            DocumentSession.Status.FAILED -> showError(session.error, session.errorDetail)
        }
        tabsStore.save(sessions, active)
    }

    private fun rememberActivePosition() {
        val session = activeSession ?: return
        if (session.status == DocumentSession.Status.LOADED && pdfView.document === session.document) {
            session.page = pdfView.currentPage.coerceAtLeast(0)
            session.rotation = pdfView.pageRotation
        }
    }

    private fun setUpTabs() {
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (!updatingTabs && tab.position != active) activate(tab.position)
            }

            override fun onTabUnselected(tab: TabLayout.Tab) {}

            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
    }

    private var updatingTabs = false

    private fun refreshTabs() {
        updatingTabs = true
        tabLayout.removeAllTabs()
        for (session in sessions) {
            val tab = tabLayout.newTab()
            val view = LayoutInflater.from(this).inflate(R.layout.item_tab, tabLayout, false)
            view.findViewById<TextView>(R.id.tab_title).text = session.name.ifEmpty { getString(R.string.loading) }
            view.findViewById<ImageButton>(R.id.tab_close).setOnClickListener {
                closeTab(sessions.indexOf(session))
            }
            tab.customView = view
            tabLayout.addTab(tab, false)
        }
        tabLayout.isVisible = sessions.size > 1
        updatingTabs = false
        if (active in sessions.indices) selectTab(active)
    }

    private fun selectTab(index: Int) {
        if (tabLayout.tabCount != sessions.size) refreshTabs()
        val tab = tabLayout.getTabAt(index) ?: return
        if (!tab.isSelected) tabLayout.selectTab(tab)
    }

    // endregion

    // region Loading

    private fun load(session: DocumentSession, password: String?) {
        session.status = DocumentSession.Status.LOADING
        if (session === activeSession) showLoading()
        val appContext = applicationContext
        thread(name = "pdf-open") {
            if (session.name.isEmpty()) {
                session.name = DocumentSession.queryDisplayName(appContext, session.uri, appContext.getString(R.string.untitled))
            }
            val result = runCatching {
                val file = session.workingFile ?: PdfDocument.copyToWorkingFile(appContext, session.uri)
                session.workingFile = file
                PdfDocument.open(file, password)
            }
            val target = if (result.isSuccess) DocumentSession.writableTarget(appContext, session.uri) else null
            mainHandler.post {
                val document = result.getOrNull()
                if (isDestroyed || session !in sessions) {
                    document?.close()
                    if (document == null) session.workingFile?.delete()
                    return@post
                }
                refreshTabs()
                if (document != null) {
                    session.workingFile = null
                    session.document = document
                    session.saveTarget = target
                    session.page = session.page.coerceIn(0, document.pageCount - 1)
                    session.status = DocumentSession.Status.LOADED
                    takePermission(session.uri)
                    recentFiles.add(RecentFile(session.uri, session.name, session.page, document.pageCount, System.currentTimeMillis()))
                    saveRecentThumbnail(session.uri, document)
                    if (session === activeSession) show(session)
                    return@post
                }
                val error = result.exceptionOrNull()
                val reason = (error as? PdfOpenException)?.reason ?: PdfOpenException.Reason.UNREADABLE
                if (reason == PdfOpenException.Reason.PASSWORD_REQUIRED) {
                    session.status = DocumentSession.Status.NEEDS_PASSWORD
                    if (session === activeSession) askPassword(session, wrong = password != null)
                } else {
                    session.workingFile = null
                    session.status = DocumentSession.Status.FAILED
                    session.error = reason
                    session.errorDetail = describeError(error)
                    Log.w(TAG, "Opening ${session.uri} failed", error)
                    val gone = reason == PdfOpenException.Reason.NO_ACCESS || reason == PdfOpenException.Reason.NOT_FOUND
                    if (gone && session.fromRecents) recentFiles.remove(session.uri)
                    if (session === activeSession) showError(reason, session.errorDetail)
                }
            }
        }
    }

    private fun showLoading() {
        controller.attach(null, null)
        pdfView.setDocument(null)
        progress.isVisible = true
        errorText.isVisible = false
        bottomContainer.visibility = View.INVISIBLE
    }

    private fun show(session: DocumentSession) {
        val document = session.document ?: return
        progress.isVisible = false
        errorText.isVisible = false
        toolbar.title = session.name
        val pageCount = document.pageCount
        if (pageCount > 1) {
            pageSlider.valueTo = pageCount.toFloat()
            pageSlider.value = (session.page + 1).toFloat()
        }
        pageSlider.isVisible = pageCount > 1
        bottomContainer.visibility = View.VISIBLE
        updateViewportInsets()
        pdfView.setDocument(document, session.page, session.rotation)
        controller.attach(document, session.annotations)
        onPageChanged(session.page, pageCount)
    }

    /** Shows why a document didn't open, with [detail] in small print for bug reports. */
    private fun showError(reason: PdfOpenException.Reason?, detail: String?) {
        controller.attach(null, null)
        pdfView.setDocument(null)
        progress.isVisible = false
        bottomContainer.visibility = View.INVISIBLE
        val message = getString(
            when (reason) {
                PdfOpenException.Reason.NO_ACCESS -> R.string.error_no_access
                PdfOpenException.Reason.NOT_FOUND -> R.string.error_not_found
                else -> R.string.error_unreadable
            },
        )
        errorText.text = if (detail.isNullOrEmpty()) {
            message
        } else {
            SpannableStringBuilder(message).append("\n\n").append(
                getString(R.string.error_detail, detail),
                RelativeSizeSpan(0.75f),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        errorText.isVisible = true
    }

    private fun askPassword(session: DocumentSession, wrong: Boolean) {
        val view = layoutInflater.inflate(R.layout.dialog_text_input, null)
        val layout = view.findViewById<TextInputLayout>(R.id.text_input_layout)
        val input = view.findViewById<EditText>(R.id.text_input)
        layout.hint = getString(R.string.password)
        if (wrong) layout.error = getString(R.string.password_wrong)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.password_title, session.name))
            .setView(view)
            .setCancelable(false)
            .setPositiveButton(R.string.open) { _, _ -> load(session, input.text.toString()) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> closeTab(sessions.indexOf(session)) }
            .show()
        input.requestFocus()
    }

    private fun saveRecentThumbnail(uri: Uri, document: PdfDocument) {
        val file = recentFiles.thumbnailFile(uri)
        document.execute {
            val width = RECENT_THUMBNAIL_WIDTH
            val height = (width * document.pageHeight(0) / document.pageWidth(0)).roundToInt().coerceIn(1, width * 3)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            document.renderWhole(0, bitmap)
            file.parentFile?.mkdirs()
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun takePermission(uri: Uri) {
        if (uri.scheme != "content") return
        val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            contentResolver.takePersistableUriPermission(uri, readWrite)
        } catch (e: SecurityException) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // Opened by another app without lasting access; it may not reopen later.
            }
        }
    }

    // endregion

    // region Saving

    private fun save(
        session: DocumentSession,
        target: Uri? = session.saveTarget,
        quiet: Boolean = false,
        onDone: ((DocumentSession.SaveResult) -> Unit)? = null,
    ) {
        if (session.document == null || session.saving) return
        if (!quiet && session === activeSession) setSaveStatus(R.string.saving, clearAfter = false)
        session.save(this, target) { result ->
            if (!isDestroyed && session === activeSession) {
                when (result) {
                    DocumentSession.SaveResult.SAVED -> if (!quiet) setSaveStatus(R.string.saved, clearAfter = true)
                    DocumentSession.SaveResult.FAILED -> setSaveStatus(R.string.save_failed, clearAfter = true)
                    DocumentSession.SaveResult.READ_ONLY -> {
                        session.saveTarget = null
                        toolbar.subtitle = null
                        warnReadOnly(session)
                    }
                }
            }
            onDone?.invoke(result)
        }
    }

    private fun setSaveStatus(text: Int, clearAfter: Boolean) {
        mainHandler.removeCallbacks(clearSaveStatus)
        toolbar.setSubtitle(text)
        if (clearAfter) mainHandler.postDelayed(clearSaveStatus, SAVE_STATUS_MS)
    }

    private fun warnReadOnly(session: DocumentSession) {
        if (session.warnedReadOnly || isDestroyed) return
        session.warnedReadOnly = true
        Snackbar.make(root, R.string.read_only_file, Snackbar.LENGTH_LONG)
            .setAction(R.string.save_as) { startSaveAs(session) }
            .show()
    }

    /** The name of a copy with the handwriting merged into the pages. */
    private fun flattenedName(session: DocumentSession): String =
        getString(R.string.flattened_name, session.name.removeSuffix(".pdf").removeSuffix(".PDF"))

    /** Prints with the annotations merged into the pages, so they reach paper with every printer. */
    private fun printDocument() {
        val session = activeSession ?: return
        val document = session.document ?: return
        val printManager = getSystemService(PrintManager::class.java) ?: return
        val adapter = FlattenedExport.PrintAdapter(applicationContext, document, flattenedName(session))
        printManager.print(session.name, adapter, null)
    }

    /** Shares a copy with the handwriting merged in, which every viewer shows. */
    private fun shareFlattened() {
        val session = activeSession ?: return
        val document = session.document ?: return
        Toast.makeText(this, R.string.flattening, Toast.LENGTH_SHORT).show()
        FlattenedExport.create(applicationContext, document, flattenedName(session)) { file ->
            if (isDestroyed) return@create
            if (file == null) {
                Toast.makeText(this, R.string.flattened_failed, Toast.LENGTH_LONG).show()
                return@create
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val send = Intent(Intent.ACTION_SEND)
                .setType("application/pdf")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, getString(R.string.share_flattened)))
        }
    }

    private fun startSaveAs(session: DocumentSession, then: (() -> Unit)? = null) {
        saveAsSession = session
        afterSaveAs = then
        val base = session.name.removeSuffix(".pdf").removeSuffix(".PDF")
        saveAs.launch(getString(R.string.save_as_name, base))
    }

    /** Runs [then], first asking what to do with annotations that can't be saved in place. */
    private fun confirmUnsaved(targets: List<DocumentSession> = sessions, then: () -> Unit) {
        val unsaved = targets.firstOrNull { it.document != null && it.isDirty && !it.writable }
        if (unsaved == null) {
            then()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.unsaved_title, unsaved.name))
            .setMessage(R.string.unsaved_message)
            .setPositiveButton(R.string.save_as) { _, _ -> startSaveAs(unsaved) { confirmUnsaved(targets, then) } }
            .setNegativeButton(R.string.discard) { _, _ ->
                unsaved.discardEdits()
                confirmUnsaved(targets, then)
            }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    override fun onEdited(document: PdfDocument) {
        val session = sessions.firstOrNull { it.document === document } ?: return
        session.markEdited()
        if (!session.writable && session === activeSession) warnReadOnly(session)
    }

    // endregion

    // region Toolbar and menus

    private fun bindViews() {
        root = findViewById(R.id.root)
        pdfView = findViewById(R.id.pdf_view)
        appBar = findViewById(R.id.app_bar)
        toolbar = findViewById(R.id.toolbar)
        tabLayout = findViewById(R.id.tab_layout)
        bottomContainer = findViewById(R.id.bottom_container)
        annotationBar = findViewById(R.id.annotation_bar)
        pageBar = findViewById(R.id.page_bar)
        pageLabel = findViewById(R.id.page_label)
        pageSlider = findViewById(R.id.page_slider)
        pageBadge = findViewById(R.id.page_badge)
        progress = findViewById(R.id.progress)
        errorText = findViewById(R.id.error_text)
        thumbnailPanel = findViewById(R.id.thumbnail_panel)
        thumbnailGrid = findViewById(R.id.thumbnail_grid)
        gridPadding = resources.getDimensionPixelSize(R.dimen.thumbnail_grid_padding)
        toolButtons = mapOf(
            AnnotationTool.PEN to findViewById<ImageButton>(R.id.tool_pen),
            AnnotationTool.HIGHLIGHTER to findViewById<ImageButton>(R.id.tool_highlighter),
            AnnotationTool.ERASER to findViewById<ImageButton>(R.id.tool_eraser),
            AnnotationTool.HIGHLIGHT to findViewById<ImageButton>(R.id.tool_highlight),
            AnnotationTool.UNDERLINE to findViewById<ImageButton>(R.id.tool_underline),
            AnnotationTool.STRIKEOUT to findViewById<ImageButton>(R.id.tool_strikeout),
            AnnotationTool.RECTANGLE to findViewById<ImageButton>(R.id.tool_rectangle),
            AnnotationTool.ELLIPSE to findViewById<ImageButton>(R.id.tool_ellipse),
            AnnotationTool.LINE to findViewById<ImageButton>(R.id.tool_line),
            AnnotationTool.ARROW to findViewById<ImageButton>(R.id.tool_arrow),
            AnnotationTool.NOTE to findViewById<ImageButton>(R.id.tool_note),
        )
        styleButton = findViewById(R.id.tool_style)
        fingerButton = findViewById(R.id.tool_finger)
        undoButton = findViewById(R.id.tool_undo)
        redoButton = findViewById(R.id.tool_redo)
    }

    private fun setUpToolbar() {
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        toolbar.menu.findItem(R.id.action_pen_draws)?.isChecked = annotationSettings.penAlwaysDraws
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_annotate -> setAnnotating(!annotationBar.isVisible)
                R.id.action_thumbnails -> showThumbnails(!thumbnailPanel.isVisible)
                R.id.action_night_mode -> toggleNightMode()
                R.id.action_open_file -> openDocument.launch(arrayOf("application/pdf"))
                R.id.action_go_to_page -> showGoToPageDialog()
                R.id.action_rotate_pages -> rotatePages()
                R.id.action_orientation -> showOrientationDialog()
                R.id.action_page_layout -> showPageLayoutDialog()
                R.id.action_full_screen -> setUiVisible(false)
                R.id.action_save -> activeSession?.let { session ->
                    if (session.writable) save(session) else startSaveAs(session)
                }
                R.id.action_save_as -> activeSession?.let { startSaveAs(it) }
                R.id.action_print -> printDocument()
                R.id.action_save_flattened -> activeSession?.let { session ->
                    if (session.document != null) {
                        saveFlattenedSession = session
                        saveFlattened.launch(flattenedName(session))
                    }
                }
                R.id.action_share_flattened -> shareFlattened()
                R.id.action_pen_draws -> {
                    annotationSettings.penAlwaysDraws = !annotationSettings.penAlwaysDraws
                    item.isChecked = annotationSettings.penAlwaysDraws
                }
                else -> return@setOnMenuItemClickListener false
            }
            true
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

    private fun rotatePages() {
        val session = activeSession ?: return
        if (session.status != DocumentSession.Status.LOADED) return
        session.rotation = (pdfView.pageRotation + 90) % 360
        pdfView.rotatePages(session.rotation)
    }

    private fun showPageLayoutDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.page_layout)
            .setSingleChoiceItems(R.array.page_layout_options, pdfView.spreadMode.ordinal) { dialog, which ->
                dialog.dismiss()
                AppSettings.setSpreadMode(this, which)
                pdfView.spreadMode = PdfDocumentView.SpreadMode.entries[which]
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showOrientationDialog() {
        val current = AppSettings.ORIENTATIONS.indexOf(AppSettings.orientation(this)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.orientation)
            .setSingleChoiceItems(R.array.orientation_options, current) { dialog, which ->
                dialog.dismiss()
                val orientation = AppSettings.ORIENTATIONS[which]
                AppSettings.setOrientation(this, orientation)
                requestedOrientation = orientation
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
            bottomContainer.setPadding(left, 0, right, bars.bottom)
            pageBar.setPadding(barPadding, barPadding, barPadding, barPadding)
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
        bottomContainer.addOnLayoutChangeListener(onBarLayout)
    }

    private fun updateViewportInsets() {
        val bottom = if (bottomContainer.visibility == View.GONE) 0 else bottomContainer.height
        pdfView.setViewportInsets(appBar.height, bottom)
        val gridTop = appBar.height + gridPadding
        if (thumbnailGrid.paddingTop != gridTop) {
            thumbnailGrid.setPadding(thumbnailGrid.paddingLeft, gridTop, thumbnailGrid.paddingRight, thumbnailGrid.paddingBottom)
        }
    }

    private fun setUiVisible(visible: Boolean) {
        if (uiVisible == visible) return
        uiVisible = visible
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (visible) {
            controller.show(WindowInsetsCompat.Type.systemBars())
            appBar.animate().translationY(0f).alpha(1f).setDuration(UI_ANIMATION_MS).start()
            bottomContainer.animate().translationY(0f).alpha(1f).setDuration(UI_ANIMATION_MS).start()
            mainHandler.removeCallbacks(hidePageBadge)
            hidePageBadge.run()
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            appBar.animate().translationY(-appBar.height.toFloat()).alpha(0f).setDuration(UI_ANIMATION_MS).start()
            bottomContainer.animate().translationY(bottomContainer.height.toFloat()).alpha(0f).setDuration(UI_ANIMATION_MS).start()
        }
    }

    override fun onSingleTap() {
        if (activeSession?.document != null) setUiVisible(!uiVisible)
    }

    // endregion

    // region Pages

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

    override fun onPageChanged(page: Int, pageCount: Int) {
        val text = getString(R.string.page_indicator, page + 1, pageCount)
        pageLabel.text = text
        if (!sliderTracking && pageCount > 1 && pageSlider.valueTo >= page + 1) pageSlider.value = (page + 1).toFloat()
        thumbnailAdapter?.currentPage = page
        activeSession?.page = page
        if (!uiVisible) {
            pageBadge.text = text
            pageBadge.animate().cancel()
            pageBadge.alpha = 1f
            mainHandler.removeCallbacks(hidePageBadge)
            mainHandler.postDelayed(hidePageBadge, BADGE_VISIBLE_MS)
        }
    }

    private fun showThumbnails(show: Boolean) {
        val document = activeSession?.document
        if (show && document != null) {
            setUiVisible(true)
            val adapter = thumbnailAdapter ?: createThumbnailAdapter(document).also {
                thumbnailAdapter = it
                thumbnailGrid.adapter = it
            }
            adapter.currentPage = pdfView.currentPage
            layoutThumbnailPanel()
            thumbnailPanel.isVisible = true
            (thumbnailGrid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(pdfView.currentPage, 0)
        } else {
            thumbnailPanel.isVisible = false
        }
    }

    /** Large screens show page thumbnails in a side panel next to the document. */
    private fun usesSidePanel(): Boolean = resources.configuration.screenWidthDp >= SIDE_PANEL_MIN_WIDTH_DP

    private fun layoutThumbnailPanel() {
        val side = usesSidePanel()
        val density = resources.displayMetrics.density
        val params = thumbnailPanel.layoutParams as FrameLayout.LayoutParams
        params.width = if (side) (SIDE_PANEL_WIDTH_DP * density).roundToInt() else ViewGroup.LayoutParams.MATCH_PARENT
        params.gravity = Gravity.START
        thumbnailPanel.layoutParams = params
        thumbnailPanel.elevation = if (side) SIDE_PANEL_ELEVATION_DP * density else 0f
        (thumbnailGrid.layoutManager as? GridLayoutManager)?.spanCount = thumbnailSpanCount()
    }

    private fun createThumbnailAdapter(document: PdfDocument): ThumbnailAdapter {
        val panelWidth = if (usesSidePanel()) {
            SIDE_PANEL_WIDTH_DP * resources.displayMetrics.density
        } else {
            resources.displayMetrics.widthPixels.toFloat()
        }
        val width = (panelWidth / thumbnailSpanCount()).roundToInt().coerceAtMost(MAX_THUMBNAIL_WIDTH)
        val adapter = ThumbnailAdapter(document, width) { page ->
            pdfView.goToPage(page)
            // The side panel stays open, like a table of contents beside the page.
            if (usesSidePanel()) thumbnailAdapter?.currentPage = page else showThumbnails(false)
        }
        adapter.nightMode = pdfView.nightMode
        return adapter
    }

    private fun thumbnailSpanCount(): Int =
        if (usesSidePanel()) SIDE_PANEL_COLUMNS else max(3, resources.configuration.screenWidthDp / THUMBNAIL_COLUMN_DP)

    private fun showGoToPageDialog() {
        val document = activeSession?.document ?: return
        val view = layoutInflater.inflate(R.layout.dialog_text_input, null)
        val input = view.findViewById<EditText>(R.id.text_input)
        view.findViewById<TextInputLayout>(R.id.text_input_layout).hint =
            getString(R.string.go_to_page_hint, document.pageCount)
        input.inputType = InputType.TYPE_CLASS_NUMBER
        input.imeOptions = EditorInfo.IME_ACTION_GO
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

    // endregion

    // region Annotations

    private fun setUpAnnotationBar() {
        for ((tool, button) in toolButtons) {
            button.setOnClickListener {
                if (controller.tool == tool && tool.hasColor) {
                    showStyleDialog(tool)
                } else {
                    controller.tool = tool
                    controller.cancelImagePlacement()
                    updateToolButtons()
                }
            }
            button.setOnLongClickListener {
                if (tool.hasColor) showStyleDialog(tool)
                true
            }
        }
        findViewById<ImageButton>(R.id.tool_image).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        styleButton.setOnClickListener { showStyleDialog(controller.tool) }
        fingerButton.setOnClickListener {
            annotationSettings.fingerDraws = !annotationSettings.fingerDraws
            updateToolButtons()
            Toast.makeText(
                this,
                if (annotationSettings.fingerDraws) R.string.finger_draws_on else R.string.finger_draws_off,
                Toast.LENGTH_SHORT,
            ).show()
        }
        undoButton.setOnClickListener { controller.undo() }
        redoButton.setOnClickListener { controller.redo() }
        findViewById<ImageButton>(R.id.tool_close).setOnClickListener { setAnnotating(false) }
        updateToolButtons()
    }

    private fun setAnnotating(on: Boolean) {
        annotationBar.isVisible = on
        controller.annotating = on
        if (on) setUiVisible(true)
        if (!on) controller.cancelImagePlacement()
        toolbar.menu.findItem(R.id.action_annotate)?.setIcon(if (on) R.drawable.ic_pen_filled else R.drawable.ic_pen)
        updateToolButtons()
    }

    private fun updateToolButtons() {
        for ((tool, button) in toolButtons) button.isSelected = tool == controller.tool
        val tool = controller.tool
        styleButton.isEnabled = tool.hasColor
        styleButton.imageTintList = android.content.res.ColorStateList.valueOf(
            if (tool.hasColor) annotationSettings.color(tool) or 0xFF000000.toInt() else Color.GRAY,
        )
        fingerButton.isActivated = annotationSettings.fingerDraws
        undoButton.isEnabled = controller.canUndo
        redoButton.isEnabled = controller.canRedo
        undoButton.alpha = if (controller.canUndo) 1f else 0.38f
        redoButton.alpha = if (controller.canRedo) 1f else 0.38f
    }

    override fun onHistoryChanged() = updateToolButtons()

    private fun showStyleDialog(tool: AnnotationTool) {
        if (!tool.hasColor) return
        val density = resources.displayMetrics.density
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * density).roundToInt()
            setPadding(padding, (8 * density).roundToInt(), padding, 0)
        }
        var color = annotationSettings.color(tool)
        val alpha = if (tool.translucent) color ushr 24 else 0xFF
        val swatchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val swatches = ArrayList<Pair<View, Int>>()
        fun paintSwatches() {
            for ((swatch, swatchColor) in swatches) {
                val selected = (swatchColor and 0xFFFFFF) == (color and 0xFFFFFF)
                (swatch.background as GradientDrawable).setStroke(
                    ((if (selected) 3 else 1) * density).roundToInt(),
                    if (selected) Color.GRAY else Color.LTGRAY,
                )
            }
        }
        val size = (32 * density).roundToInt()
        for (paletteColor in AnnotationSettings.PALETTE) {
            val swatch = View(this)
            swatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(paletteColor)
            }
            swatch.layoutParams = LinearLayout.LayoutParams(size, size).apply {
                val margin = (4 * density).roundToInt()
                setMargins(margin, margin, margin, margin)
            }
            swatch.setOnClickListener {
                color = (alpha shl 24) or (paletteColor and 0xFFFFFF)
                paintSwatches()
            }
            swatches.add(swatch to paletteColor)
            swatchRow.addView(swatch)
        }
        paintSwatches()
        content.addView(swatchRow)

        var width = annotationSettings.width(tool)
        if (tool.hasWidth) {
            val label = TextView(this).apply {
                setText(R.string.stroke_width)
                setPadding(0, (16 * density).roundToInt(), 0, 0)
            }
            val slider = Slider(this).apply {
                valueFrom = 0.5f
                valueTo = 24f
                stepSize = 0.5f
                value = width.coerceIn(0.5f, 24f).let { (it * 2).roundToInt() / 2f }
                addOnChangeListener { _, value, _ -> width = value }
            }
            content.addView(label)
            content.addView(slider, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.style_title, getString(toolNames.getValue(tool))))
            .setView(content)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                annotationSettings.setColor(tool, color)
                if (tool.hasWidth) annotationSettings.setWidth(tool, width)
                controller.tool = tool
                updateToolButtons()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onNoteRequested(page: Int, x: Float, y: Float) {
        showNoteDialog(getString(R.string.note_new), "") { text ->
            if (text.isNotBlank()) controller.addNote(page, x, y, text)
        }
    }

    override fun onNoteTapped(page: Int, annotation: Int, text: String) {
        showNoteDialog(getString(R.string.note), text, onDelete = { controller.deleteNote(page, annotation) }) { newText ->
            if (newText != text) controller.updateNote(page, annotation, newText)
        }
    }

    private fun showNoteDialog(title: String, text: String, onDelete: (() -> Unit)? = null, onSave: (String) -> Unit) {
        val view = layoutInflater.inflate(R.layout.dialog_text_input, null)
        val input = view.findViewById<EditText>(R.id.text_input)
        view.findViewById<TextInputLayout>(R.id.text_input_layout).hint = getString(R.string.note_hint)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        input.minLines = 3
        input.gravity = Gravity.TOP or Gravity.START
        input.setText(text)
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ -> onSave(input.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null)
        if (onDelete != null) builder.setNeutralButton(R.string.delete) { _, _ -> onDelete() }
        val dialog = builder.create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    private fun loadImageForPlacement(uri: Uri) {
        val appContext = applicationContext
        thread(name = "image-decode") {
            val bitmap = decodeImage(appContext, uri)
            mainHandler.post {
                if (isDestroyed) return@post
                if (bitmap == null) {
                    Toast.makeText(this, R.string.image_failed, Toast.LENGTH_SHORT).show()
                    return@post
                }
                controller.beginImagePlacement(bitmap)
                Toast.makeText(this, R.string.image_place_hint, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onImagePlaced() = updateToolButtons()

    // endregion

    companion object {
        const val EXTRA_FROM_RECENTS = "com.sejin.pdfviewer.FROM_RECENTS"
        private const val TAG = "ViewerActivity"
        private const val MAX_TABS = 8
        private const val AUTOSAVE_CHECK_MS = 2_000L
        private const val SAVE_STATUS_MS = 2_000L
        private const val UI_ANIMATION_MS = 200L
        private const val BADGE_VISIBLE_MS = 1200L
        private const val BADGE_FADE_MS = 250L
        private const val RECENT_THUMBNAIL_WIDTH = 200
        private const val MAX_THUMBNAIL_WIDTH = 480
        private const val THUMBNAIL_COLUMN_DP = 140
        private const val SIDE_PANEL_MIN_WIDTH_DP = 840
        private const val SIDE_PANEL_WIDTH_DP = 320
        private const val SIDE_PANEL_ELEVATION_DP = 6f
        private const val SIDE_PANEL_COLUMNS = 2
        private const val PAGE_KEY_FRACTION = 0.9f
        private const val ARROW_KEY_FRACTION = 0.1f
        private const val MAX_IMAGE_SIDE = 2048

        private val toolNames = mapOf(
            AnnotationTool.PEN to R.string.tool_pen,
            AnnotationTool.HIGHLIGHTER to R.string.tool_highlighter,
            AnnotationTool.ERASER to R.string.tool_eraser,
            AnnotationTool.HIGHLIGHT to R.string.tool_highlight,
            AnnotationTool.UNDERLINE to R.string.tool_underline,
            AnnotationTool.STRIKEOUT to R.string.tool_strikeout,
            AnnotationTool.RECTANGLE to R.string.tool_rectangle,
            AnnotationTool.ELLIPSE to R.string.tool_ellipse,
            AnnotationTool.LINE to R.string.tool_line,
            AnnotationTool.ARROW to R.string.tool_arrow,
            AnnotationTool.NOTE to R.string.tool_note,
        )

        /** The chain of causes of [error], short enough to read out in a bug report. */
        private fun describeError(error: Throwable?): String? {
            if (error == null) return null
            val parts = generateSequence(error) { it.cause }
                .take(4)
                .map { cause -> cause.javaClass.simpleName + (cause.message?.let { ": $it" } ?: "") }
                .toList()
            return parts.joinToString(" ← ").take(300)
        }

        /** Decodes a picked image as a software ARGB bitmap no larger than [MAX_IMAGE_SIDE]. */
        private fun decodeImage(context: android.content.Context, uri: Uri): Bitmap? = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_SIDE) sample *= 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }
}
