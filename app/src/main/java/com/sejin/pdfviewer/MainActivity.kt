package com.sejin.pdfviewer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputLayout
import com.sejin.pdfviewer.files.FileBrowser
import com.sejin.pdfviewer.files.FileBrowserAdapter
import com.sejin.pdfviewer.files.FileEntry
import com.sejin.pdfviewer.files.GoogleDrive
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Home screen: recently opened files, a file manager for the phone's storage, and a button to open a PDF. */
class MainActivity : AppCompatActivity() {

    private lateinit var recentFiles: RecentFilesStore
    private lateinit var recentAdapter: RecentFilesAdapter
    private lateinit var fileAdapter: FileBrowserAdapter
    private lateinit var recentList: RecyclerView
    private lateinit var emptyView: View
    private lateinit var filesPanel: View
    private lateinit var pathBar: View
    private lateinit var folderPath: TextView
    private lateinit var filesList: RecyclerView
    private lateinit var filesEmpty: View
    private lateinit var permissionCard: View
    private lateinit var homeTabs: TabLayout

    /** The folder being browsed, or null for the list of storage volumes. */
    private var currentFolder: File? = null
    private var currentRoot: FileEntry.Root? = null
    private var listRequest = 0
    private val fileLoader = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            takeLastingPermission(uri)
            openViewer(uri, fromRecents = false)
        }
    }

    /** Picks straight from the Drive app, for when Drive is missing from the system picker. */
    private val pickFromDrive = registerForActivityResult(
        object : ActivityResultContracts.GetContent() {
            override fun createIntent(context: Context, input: String): Intent =
                super.createIntent(context, input)
                    .setPackage(GoogleDrive.PACKAGE)
                    .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        },
    ) { uri ->
        if (uri != null) {
            takeLastingPermission(uri)
            openViewer(uri, fromRecents = false)
        }
    }

    private val requestLegacyStorage = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        loadFolder()
    }

    private val browseBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goUp()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        recentFiles = RecentFilesStore(this)

        val root = findViewById<View>(R.id.root)
        val appBar = findViewById<View>(R.id.app_bar)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        val openButton = findViewById<ExtendedFloatingActionButton>(R.id.open_button)
        recentList = findViewById(R.id.recent_list)
        emptyView = findViewById(R.id.empty_view)
        filesPanel = findViewById(R.id.files_panel)
        pathBar = findViewById(R.id.path_bar)
        folderPath = findViewById(R.id.folder_path)
        filesList = findViewById(R.id.files_list)
        filesEmpty = findViewById(R.id.files_empty)
        permissionCard = findViewById(R.id.permission_card)
        homeTabs = findViewById(R.id.home_tabs)

        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_theme -> {
                    showThemeDialog()
                    true
                }
                R.id.action_clear_recent -> {
                    confirmClearRecents()
                    true
                }
                R.id.action_licenses -> {
                    showLicenses()
                    true
                }
                else -> false
            }
        }

        recentAdapter = RecentFilesAdapter(
            recentFiles,
            onClick = { openViewer(it.uri, fromRecents = true) },
            onLongClick = { view, file -> showRecentMenu(view, file) },
        )
        // Wide screens (tablets, landscape) show the lists in several columns.
        recentList.layoutManager = GridLayoutManager(this, listColumns())
        recentList.adapter = recentAdapter

        fileAdapter = FileBrowserAdapter(onClick = ::onEntryClicked, onMore = ::showEntryMenu)
        filesList.layoutManager = GridLayoutManager(this, listColumns())
        filesList.adapter = fileAdapter
        findViewById<View>(R.id.folder_up).setOnClickListener { goUp() }
        findViewById<View>(R.id.sort_button).setOnClickListener { showSortDialog() }
        findViewById<View>(R.id.permission_button).setOnClickListener { requestStorageAccess() }

        val shrinkOnScroll = object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) openButton.shrink() else if (dy < 0) openButton.extend()
            }
        }
        recentList.addOnScrollListener(shrinkOnScroll)
        filesList.addOnScrollListener(shrinkOnScroll)
        openButton.setOnClickListener { openDocument.launch(arrayOf("application/pdf")) }

        homeTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showTab(tab.position)

            override fun onTabUnselected(tab: TabLayout.Tab) {}

            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        onBackPressedDispatcher.addCallback(this, browseBack)

        savedInstanceState?.getString(STATE_FOLDER)?.let { currentFolder = File(it) }
        val tab = savedInstanceState?.getInt(STATE_TAB) ?: 0
        homeTabs.getTabAt(tab)?.select()
        showTab(tab)

        val fabMargin = resources.getDimensionPixelSize(R.dimen.fab_margin)
        val listBottomPadding = resources.getDimensionPixelSize(R.dimen.list_bottom_padding)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            appBar.setPadding(bars.left, bars.top, bars.right, 0)
            recentList.setPadding(bars.left, 0, bars.right, listBottomPadding + bars.bottom)
            filesList.setPadding(bars.left, 0, bars.right, listBottomPadding + bars.bottom)
            pathBar.setPadding(bars.left, 0, bars.right, 0)
            openButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = fabMargin + bars.bottom
                rightMargin = fabMargin + bars.right
            }
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRecents()
        // The storage permission may have just been granted in Settings.
        if (filesPanel.isVisible) loadFolder()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, homeTabs.selectedTabPosition.coerceAtLeast(0))
        currentFolder?.let { outState.putString(STATE_FOLDER, it.path) }
    }

    override fun onDestroy() {
        super.onDestroy()
        recentAdapter.shutdown()
        fileLoader.shutdownNow()
    }

    private fun listColumns(): Int = maxOf(1, resources.configuration.screenWidthDp / LIST_COLUMN_MIN_DP)

    private fun showTab(position: Int) {
        val files = position == 1
        recentList.isVisible = !files
        filesPanel.isVisible = files
        if (files) {
            emptyView.isVisible = false
            loadFolder()
        } else {
            refreshRecents()
        }
        updateBrowseBack()
    }

    private fun refreshRecents() {
        val files = recentFiles.load()
        recentAdapter.submit(files)
        emptyView.isVisible = files.isEmpty() && recentList.isVisible
    }

    /**
     * Keeps access across restarts, with write access where the provider allows it, so
     * annotations can be saved back (Google Drive then uploads the change).
     */
    private fun takeLastingPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        } catch (e: SecurityException) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // The provider doesn't offer lasting access; the file still opens this time.
            }
        }
    }

    private fun openViewer(uri: Uri, fromRecents: Boolean) {
        val intent = Intent(this, ViewerActivity::class.java)
            .setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            .putExtra(ViewerActivity.EXTRA_FROM_RECENTS, fromRecents)
        startActivity(intent)
    }

    // region File manager

    private fun hasStorageAccess(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestLegacyStorage.launch(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            )
        }
    }

    private fun loadFolder() {
        val granted = hasStorageAccess()
        permissionCard.isVisible = !granted
        val folder = currentFolder
        pathBar.isVisible = granted && folder != null
        if (!granted) {
            fileAdapter.submit(listOf(FileEntry.Drive))
            filesEmpty.isVisible = false
            updateBrowseBack()
            return
        }
        folderPath.text = folder?.let { describe(it) }
        val request = ++listRequest
        val sort = FileBrowser.Sort.entries[AppSettings.fileSort(this).coerceIn(0, FileBrowser.Sort.entries.size - 1)]
        val internalLabel = getString(R.string.internal_storage)
        val appContext = applicationContext
        if (fileLoader.isShutdown) return
        fileLoader.execute {
            val entries = if (folder == null) FileBrowser.roots(appContext, internalLabel) else FileBrowser.list(folder, sort)
            mainHandler.post {
                if (request != listRequest || isDestroyed) return@post
                fileAdapter.submit(entries)
                filesEmpty.isVisible = entries.isEmpty()
            }
        }
        updateBrowseBack()
    }

    /** The folder's path, starting from its storage volume's name. */
    private fun describe(folder: File): String {
        val root = currentRoot ?: return folder.path
        val relative = folder.path.removePrefix(root.directory.path).trim('/')
        return if (relative.isEmpty()) root.label else "${root.label} › ${relative.replace("/", " › ")}"
    }

    private fun onEntryClicked(entry: FileEntry) {
        when (entry) {
            is FileEntry.Root -> {
                currentRoot = entry
                currentFolder = entry.directory
                loadFolder()
            }
            FileEntry.Drive -> openFromDrive()
            is FileEntry.Folder -> {
                currentFolder = entry.file
                loadFolder()
            }
            is FileEntry.Pdf -> openViewer(Uri.fromFile(entry.file), fromRecents = false)
        }
    }

    /** Explains how to reach Google Drive, depending on the state of the Drive app. */
    private fun openFromDrive() {
        val dialog = MaterialAlertDialogBuilder(this).setTitle(R.string.google_drive)
        when (GoogleDrive.status(this)) {
            GoogleDrive.Status.NOT_INSTALLED -> dialog
                .setMessage(R.string.drive_not_installed)
                .setPositiveButton(R.string.drive_install) { _, _ -> openDriveInStore() }
                .setNegativeButton(android.R.string.cancel, null)
            GoogleDrive.Status.DISABLED -> dialog
                .setMessage(R.string.drive_disabled)
                .setPositiveButton(R.string.drive_settings) { _, _ ->
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${GoogleDrive.PACKAGE}")),
                    )
                }
                .setNegativeButton(android.R.string.cancel, null)
            GoogleDrive.Status.READY, GoogleDrive.Status.NO_PROVIDER -> dialog
                .setMessage(R.string.drive_ready)
                .setPositiveButton(R.string.drive_open_picker) { _, _ -> openDocument.launch(arrayOf("application/pdf")) }
                .setNeutralButton(R.string.drive_open_app) { _, _ -> pickFromDriveApp() }
                .setNegativeButton(android.R.string.cancel, null)
        }
        dialog.show()
    }

    private fun openDriveInStore() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${GoogleDrive.PACKAGE}")))
        } catch (e: ActivityNotFoundException) {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${GoogleDrive.PACKAGE}")),
            )
        }
    }

    private fun pickFromDriveApp() {
        try {
            pickFromDrive.launch("application/pdf")
        } catch (e: ActivityNotFoundException) {
            // This Drive version doesn't take picking requests; the system picker still works.
            openDocument.launch(arrayOf("application/pdf"))
        }
    }

    private fun goUp() {
        val folder = currentFolder ?: return
        val root = currentRoot
        currentFolder = if (root == null || folder == root.directory) null else folder.parentFile
        if (currentFolder == null) currentRoot = null
        loadFolder()
    }

    private fun updateBrowseBack() {
        browseBack.isEnabled = filesPanel.isVisible && currentFolder != null
    }

    private fun showSortDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sort)
            .setSingleChoiceItems(R.array.sort_options, AppSettings.fileSort(this)) { dialog, which ->
                dialog.dismiss()
                AppSettings.setFileSort(this, which)
                loadFolder()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEntryMenu(anchor: View, entry: FileEntry) {
        val file = when (entry) {
            is FileEntry.Folder -> entry.file
            is FileEntry.Pdf -> entry.file
            else -> return
        }
        val popup = PopupMenu(this, anchor)
        if (entry is FileEntry.Pdf) popup.menu.add(0, MENU_OPEN, 0, R.string.open)
        popup.menu.add(0, MENU_RENAME, 1, R.string.rename)
        if (entry is FileEntry.Pdf) popup.menu.add(0, MENU_DELETE, 2, R.string.delete)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_OPEN -> openViewer(Uri.fromFile(file), fromRecents = false)
                MENU_RENAME -> showRenameDialog(file)
                MENU_DELETE -> confirmDelete(file)
            }
            true
        }
        popup.show()
    }

    private fun showRenameDialog(file: File) {
        val view = layoutInflater.inflate(R.layout.dialog_text_input, null)
        val input = view.findViewById<EditText>(R.id.text_input)
        view.findViewById<TextInputLayout>(R.id.text_input_layout).hint = getString(R.string.rename_hint)
        val name = if (file.isFile) file.name.removeSuffix(".pdf").removeSuffix(".PDF") else file.name
        input.setText(name)
        input.setSelection(name.length)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename)
            .setView(view)
            .setPositiveButton(R.string.rename) { _, _ ->
                val renamed = FileBrowser.rename(file, input.text.toString())
                if (renamed == null) {
                    Toast.makeText(this, R.string.rename_failed, Toast.LENGTH_LONG).show()
                } else {
                    if (renamed.isFile) recentFiles.rename(Uri.fromFile(file), Uri.fromFile(renamed), renamed.name)
                    loadFolder()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
    }

    private fun confirmDelete(file: File) {
        MaterialAlertDialogBuilder(this)
            .setMessage(getString(R.string.delete_confirm, file.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                if (file.delete()) {
                    recentFiles.remove(Uri.fromFile(file))
                    loadFolder()
                } else {
                    Toast.makeText(this, R.string.delete_failed, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // endregion

    private fun showRecentMenu(anchor: View, file: RecentFile) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(R.string.remove_from_recent)
        popup.setOnMenuItemClickListener {
            recentFiles.remove(file.uri)
            refreshRecents()
            true
        }
        popup.show()
    }

    private fun showThemeDialog() {
        val current = AppSettings.THEME_MODES.indexOf(AppSettings.themeMode(this)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.theme)
            .setSingleChoiceItems(R.array.theme_options, current) { dialog, which ->
                dialog.dismiss()
                AppSettings.setThemeMode(this, AppSettings.THEME_MODES[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Lists the license notices bundled in assets/licenses, for the libraries the app ships. */
    private fun showLicenses() {
        val files = assets.list(LICENSES_DIR)?.sorted() ?: return
        val names = files.map { it.substringBeforeLast('.') }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.open_source_licenses)
            .setItems(names) { _, which -> showLicense(names[which], files[which]) }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showLicense(name: String, file: String) {
        val text = assets.open("$LICENSES_DIR/$file").bufferedReader().use { it.readText() }
        val padding = (20 * resources.displayMetrics.density).roundToInt()
        val body = TextView(this).apply {
            setText(text)
            setTextIsSelectable(true)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(padding, padding / 2, padding, padding)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun confirmClearRecents() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.clear_recent_confirm)
            .setPositiveButton(R.string.clear) { _, _ ->
                recentFiles.clear()
                refreshRecents()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private companion object {
        const val STATE_TAB = "tab"
        const val STATE_FOLDER = "folder"
        const val MENU_OPEN = 1
        const val MENU_RENAME = 2
        const val MENU_DELETE = 3
        const val LIST_COLUMN_MIN_DP = 360
        const val LICENSES_DIR = "licenses"
    }
}
