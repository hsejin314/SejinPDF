package com.sejin.pdfviewer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton

/** Home screen: the recently opened files and a button to open a new one. */
class MainActivity : AppCompatActivity() {

    private lateinit var recentFiles: RecentFilesStore
    private lateinit var adapter: RecentFilesAdapter
    private lateinit var emptyView: View

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                // Keep access across restarts so the file can be reopened from the recent list.
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // The provider doesn't offer lasting access; the file still opens this time.
            }
            openViewer(uri, fromRecents = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        recentFiles = RecentFilesStore(this)

        val root = findViewById<View>(R.id.root)
        val appBar = findViewById<View>(R.id.app_bar)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        val list = findViewById<RecyclerView>(R.id.recent_list)
        val openButton = findViewById<ExtendedFloatingActionButton>(R.id.open_button)
        emptyView = findViewById(R.id.empty_view)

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
                else -> false
            }
        }

        adapter = RecentFilesAdapter(
            recentFiles,
            onClick = { openViewer(it.uri, fromRecents = true) },
            onLongClick = { view, file -> showItemMenu(view, file) },
        )
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) openButton.shrink() else if (dy < 0) openButton.extend()
            }
        })
        openButton.setOnClickListener { openDocument.launch(arrayOf("application/pdf")) }

        val fabMargin = resources.getDimensionPixelSize(R.dimen.fab_margin)
        val listBottomPadding = resources.getDimensionPixelSize(R.dimen.list_bottom_padding)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            appBar.setPadding(bars.left, bars.top, bars.right, 0)
            list.setPadding(bars.left, 0, bars.right, listBottomPadding + bars.bottom)
            openButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = fabMargin + bars.bottom
                rightMargin = fabMargin + bars.right
            }
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        adapter.shutdown()
    }

    private fun refresh() {
        val files = recentFiles.load()
        adapter.submit(files)
        emptyView.isVisible = files.isEmpty()
    }

    private fun openViewer(uri: Uri, fromRecents: Boolean) {
        val intent = Intent(this, ViewerActivity::class.java)
            .setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(ViewerActivity.EXTRA_FROM_RECENTS, fromRecents)
        startActivity(intent)
    }

    private fun showItemMenu(anchor: View, file: RecentFile) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(R.string.remove_from_recent)
        popup.setOnMenuItemClickListener {
            recentFiles.remove(file.uri)
            refresh()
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

    private fun confirmClearRecents() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.clear_recent_confirm)
            .setPositiveButton(R.string.clear) { _, _ ->
                recentFiles.clear()
                refresh()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
