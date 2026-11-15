package com.sejin.pdfviewer.viewer

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.sejin.pdfviewer.annot.AnnotationState
import com.sejin.pdfviewer.pdf.PdfDocument
import com.sejin.pdfviewer.pdf.PdfOpenException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors

/** One document open in a viewer tab: where it came from, its state and its unsaved edits. */
class DocumentSession(
    /** The file as opened; identifies the tab and its recent-files entry. Changes after "save as". */
    var uri: Uri,
    var name: String,
    var page: Int = 0,
    var rotation: Int = 0,
) {
    enum class Status { NOT_LOADED, LOADING, LOADED, NEEDS_PASSWORD, FAILED }

    var status = Status.NOT_LOADED
    var error: PdfOpenException.Reason? = null

    /** What went wrong, for the error screen. */
    var errorDetail: String? = null
    var document: PdfDocument? = null

    /** A copied file waiting for a password before it can be opened. */
    var workingFile: File? = null

    val annotations = AnnotationState()

    /** Where edits are written, or null when the file can only be read. */
    var saveTarget: Uri? = null

    val writable: Boolean get() = saveTarget != null

    /** Set once the user has been told this file can't be saved in place. */
    var warnedReadOnly = false

    /** Opened from the recent list, so a file that has gone away is dropped from it. */
    var fromRecents = false

    var saving = false
        private set
    private var editCount = 0
    private var savedEditCount = 0
    private var lastEditAt = 0L
    private var lastSaveAt = 0L

    val isDirty: Boolean get() = editCount != savedEditCount

    fun markEdited() {
        editCount++
        lastEditAt = SystemClock.uptimeMillis()
    }

    /** Forgets unsaved edits, so closing doesn't try to save them. */
    fun discardEdits() {
        savedEditCount = editCount
        annotations.hidden.clear()
    }

    /** Whether autosave should write now: edits rested for a moment, or have waited too long. */
    fun shouldAutosave(now: Long): Boolean =
        writable && isDirty && !saving && document != null &&
            (now - lastEditAt >= AUTOSAVE_IDLE_MS || now - lastSaveAt >= AUTOSAVE_MAX_WAIT_MS)

    enum class SaveResult { SAVED, READ_ONLY, FAILED }

    /**
     * Writes the document with its edits to [target]. With [purge], annotations the user erased
     * or undid are removed for good first; only do that when closing, since it ends undo.
     */
    fun save(context: Context, target: Uri? = saveTarget, purge: Boolean = false, onDone: (SaveResult) -> Unit) {
        val document = document
        if (document == null || saving || target == null) {
            onDone(SaveResult.FAILED)
            return
        }
        val edits = editCount
        val hidden: Map<Int, Set<Int>> = if (purge) annotations.hidden.mapValues { it.value.toSet() } else emptyMap()
        val appContext = context.applicationContext
        val temp = File(appContext.cacheDir, "$SAVE_PREFIX${System.nanoTime()}.pdf")
        saving = true
        document.execute {
            if (hidden.isNotEmpty()) document.removeAnnotations(hidden)
            val written = document.saveTo(temp)
            io.execute {
                val result = if (written) copy(appContext.contentResolver, temp, target) else SaveResult.FAILED
                temp.delete()
                main.post {
                    saving = false
                    if (result == SaveResult.SAVED) {
                        savedEditCount = maxOf(savedEditCount, edits)
                        lastSaveAt = SystemClock.uptimeMillis()
                    }
                    onDone(result)
                }
            }
        }
    }

    /** Closes the document, first saving outstanding edits and dropping erased annotations. */
    fun close(context: Context, onClosed: () -> Unit = {}) {
        val document = document ?: run {
            workingFile?.delete()
            workingFile = null
            onClosed()
            return
        }
        this.document = null
        status = Status.NOT_LOADED
        val needsSave = writable && (isDirty || annotations.hidden.isNotEmpty())
        if (!needsSave) {
            document.close()
            onClosed()
            return
        }
        // save() needs the document, so keep it attached until the write finishes.
        this.document = document
        saveWhenIdle(context) {
            this.document = null
            document.close()
            onClosed()
        }
    }

    /** Waits for an autosave already writing, then saves with [purge] for closing. */
    private fun saveWhenIdle(context: Context, onDone: (SaveResult) -> Unit) {
        if (saving) {
            main.postDelayed({ saveWhenIdle(context, onDone) }, 100)
        } else {
            save(context, purge = true, onDone = onDone)
        }
    }

    companion object {
        private const val AUTOSAVE_IDLE_MS = 3_000L
        private const val AUTOSAVE_MAX_WAIT_MS = 30_000L
        private const val SAVE_PREFIX = "saving-"

        private val io = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "pdf-save") }
        private val main = Handler(Looper.getMainLooper())

        /** Deletes temporary save files left behind by a previous process. */
        fun deleteLeftoverSaves(context: Context) {
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith(SAVE_PREFIX) }
                ?.forEach { it.delete() }
        }

        /**
         * Picks where edits of a file opened from [uri] can be written: the uri itself when we may
         * write to it, or, with all-files access, the real file behind a media store uri.
         * Returns null when the file can only be read.
         */
        fun writableTarget(context: Context, uri: Uri): Uri? {
            if (uri.scheme == ContentResolver.SCHEME_FILE) {
                val file = uri.path?.let(::File)
                return if (file != null && file.canWrite() && PdfDocument.isSharedStorageFile(uri)) uri else null
            }
            val granted = context.checkCallingOrSelfUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            if (granted == PackageManager.PERMISSION_GRANTED) return uri
            val path = try {
                context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { cursor ->
                    val column = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (column >= 0 && cursor.moveToFirst()) cursor.getString(column) else null
                }
            } catch (e: Exception) {
                null
            }
            val file = path?.let(::File) ?: return null
            val target = Uri.fromFile(file)
            return if (file.isFile && file.canWrite() && PdfDocument.isSharedStorageFile(target)) target else null
        }

        fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
            if (uri.scheme == ContentResolver.SCHEME_FILE) return uri.lastPathSegment ?: fallback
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
            return uri.lastPathSegment?.substringAfterLast('/') ?: fallback
        }

        private fun copy(resolver: ContentResolver, source: File, target: Uri): SaveResult {
            // "wt" truncates; some providers only accept "w". An incremental save only ever grows
            // the file, so a provider that doesn't truncate on "w" still ends up correct.
            for (mode in arrayOf("wt", "w")) {
                try {
                    val output = resolver.openOutputStream(target, mode) ?: return SaveResult.FAILED
                    output.use { out -> source.inputStream().use { it.copyTo(out) } }
                    return SaveResult.SAVED
                } catch (e: SecurityException) {
                    return SaveResult.READ_ONLY
                } catch (e: FileNotFoundException) {
                    if (mode == "w") return SaveResult.READ_ONLY
                } catch (e: IllegalArgumentException) {
                    // Unsupported mode; try the next one.
                } catch (e: UnsupportedOperationException) {
                    return SaveResult.READ_ONLY
                } catch (e: IOException) {
                    return SaveResult.FAILED
                }
            }
            return SaveResult.READ_ONLY
        }
    }
}
