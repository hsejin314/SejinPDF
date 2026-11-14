package com.sejin.pdfviewer.viewer

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.util.Log
import com.sejin.pdfviewer.pdf.PdfDocument
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Copies of a document with the handwriting and other annotations merged into the pages.
 *
 * Annotations live in their own layer of the PDF, and some viewers (and print paths) skip that
 * layer. A flattened copy shows them everywhere, while the original stays editable.
 */
object FlattenedExport {
    private const val TAG = "FlattenedExport"
    private const val DIR = "shared"
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    private val io = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "pdf-export") }
    private val main = Handler(Looper.getMainLooper())

    /**
     * Writes a flattened copy of [document] named [fileName] into the app's cache and calls
     * [onDone] on the main thread with it, or with null if it failed.
     */
    fun create(context: Context, document: PdfDocument, fileName: String, onDone: (File?) -> Unit) {
        // A folder per copy keeps the file's own name, which apps receiving it show.
        val folder = File(File(context.cacheDir, DIR), System.nanoTime().toString())
        val file = File(folder, fileName.replace('/', '_'))
        document.execute {
            folder.mkdirs()
            val ok = document.writeFlattenedCopy(file)
            if (!ok) folder.deleteRecursively()
            main.post { onDone(if (ok) file else null) }
        }
    }

    /** Copies [file] to [target] off the main thread, then calls [onDone] on the main thread. */
    fun copyTo(context: Context, file: File, target: Uri, onDone: (Boolean) -> Unit) {
        val resolver = context.applicationContext.contentResolver
        io.execute {
            // Some providers only accept "w"; a fresh file from the picker is empty either way.
            val ok = arrayOf("wt", "w").any { mode ->
                try {
                    val output = resolver.openOutputStream(target, mode) ?: return@any false
                    output.use { out -> file.inputStream().use { it.copyTo(out) } }
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "Copying to $target with mode $mode failed", e)
                    false
                }
            }
            main.post { onDone(ok) }
        }
    }

    /** The folder shared copies are written to; files there may be handed to other apps. */
    fun sharedFolder(context: Context): File = File(context.cacheDir, DIR)

    /** Deletes copies made more than a day ago; recent ones may still be read by the app they went to. */
    fun deleteOldCopies(context: Context) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        File(context.cacheDir, DIR).listFiles()
            ?.filter { it.lastModified() < cutoff }
            ?.forEach { it.deleteRecursively() }
    }

    /** Prints a flattened copy of [document], so the handwriting is always on paper. */
    class PrintAdapter(
        private val context: Context,
        private val document: PdfDocument,
        private val jobName: String,
    ) : PrintDocumentAdapter() {
        private var copy: File? = null

        override fun onLayout(
            oldAttributes: PrintAttributes?,
            newAttributes: PrintAttributes,
            cancellationSignal: CancellationSignal?,
            callback: LayoutResultCallback,
            extras: Bundle?,
        ) {
            if (cancellationSignal?.isCanceled == true) {
                callback.onLayoutCancelled()
                return
            }
            val info = PrintDocumentInfo.Builder(jobName)
                .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                .setPageCount(document.pageCount)
                .build()
            callback.onLayoutFinished(info, oldAttributes == null)
        }

        override fun onWrite(
            pages: Array<out PageRange>,
            destination: ParcelFileDescriptor,
            cancellationSignal: CancellationSignal?,
            callback: WriteResultCallback,
        ) {
            val existing = copy
            if (existing != null) {
                write(existing, destination, callback)
                return
            }
            create(context, document, jobName) { file ->
                if (file == null) {
                    callback.onWriteFailed(null)
                } else if (cancellationSignal?.isCanceled == true) {
                    file.parentFile?.deleteRecursively()
                    callback.onWriteCancelled()
                } else {
                    copy = file
                    write(file, destination, callback)
                }
            }
        }

        override fun onFinish() {
            copy?.parentFile?.deleteRecursively()
            copy = null
        }

        private fun write(file: File, destination: ParcelFileDescriptor, callback: WriteResultCallback) {
            io.execute {
                val ok = try {
                    // The print system owns and closes the descriptor.
                    val out = FileOutputStream(destination.fileDescriptor)
                    file.inputStream().use { it.copyTo(out) }
                    out.flush()
                    true
                } catch (e: IOException) {
                    Log.w(TAG, "Writing the print job failed", e)
                    false
                }
                // The whole document is written; the print system picks the pages the user chose.
                main.post { if (ok) callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES)) else callback.onWriteFailed(null) }
            }
        }
    }
}
