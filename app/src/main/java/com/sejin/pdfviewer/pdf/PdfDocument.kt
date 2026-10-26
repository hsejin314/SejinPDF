package com.sejin.pdfviewer.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class PdfOpenException(val reason: Reason, cause: Throwable? = null) : Exception(reason.name, cause) {
    enum class Reason { NO_ACCESS, NOT_FOUND, PASSWORD_PROTECTED, UNREADABLE }
}

/**
 * An open PDF file.
 *
 * [PdfRenderer] is not thread safe and can only have one page open at a time, so every call
 * into it happens on a single background thread owned by the document. Queue work for that
 * thread with [execute].
 */
class PdfDocument private constructor(
    private val fileDescriptor: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    private val copiedFile: File?,
    private val executor: ExecutorService,
    private val widths: FloatArray,
    private val heights: FloatArray,
) {
    val pageCount: Int get() = widths.size

    @Volatile
    private var closed = false

    /** Page width in PDF points (1/72 inch). */
    fun pageWidth(index: Int): Float = widths[index]

    /** Page height in PDF points (1/72 inch). */
    fun pageHeight(index: Int): Float = heights[index]

    /** Runs [task] on the render thread. Tasks still queued when the document closes are dropped. */
    fun execute(task: () -> Unit) {
        if (closed) return
        try {
            executor.execute {
                if (!closed) {
                    try {
                        task()
                    } catch (e: Exception) {
                        Log.w(TAG, "Render task failed", e)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // Closed while queueing; nothing to do.
        }
    }

    /**
     * Renders page [index] into [bitmap], which must be ARGB_8888 and already filled with the
     * paper color. [transform] maps page points to bitmap pixels; null fits the page to [clip].
     * Only call this from a task passed to [execute].
     */
    fun renderPage(index: Int, bitmap: Bitmap, clip: Rect?, transform: Matrix?) {
        val page = renderer.openPage(index)
        try {
            page.render(bitmap, clip, transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        } finally {
            page.close()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        executor.execute { release(renderer, fileDescriptor, copiedFile) }
        executor.shutdown()
    }

    companion object {
        private const val TAG = "PdfDocument"
        private const val COPY_PREFIX = "opened-"
        private const val LETTER_WIDTH = 612f
        private const val LETTER_HEIGHT = 792f

        /** Opens [uri]. This reads the whole page table, so call it off the main thread. */
        fun open(context: Context, uri: Uri): PdfDocument {
            val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "pdf-render") }
            try {
                return executor.submit(Callable { openOnRenderThread(context.applicationContext, uri, executor) }).get()
            } catch (e: ExecutionException) {
                executor.shutdown()
                throw e.cause as? PdfOpenException ?: PdfOpenException(PdfOpenException.Reason.UNREADABLE, e.cause)
            }
        }

        /** Deletes local copies left behind by a previous process. */
        fun deleteLeftoverCopies(context: Context) {
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith(COPY_PREFIX) }
                ?.forEach { it.delete() }
        }

        private fun openOnRenderThread(context: Context, uri: Uri, executor: ExecutorService): PdfDocument {
            val direct = openFileDescriptor(context, uri)
            val directRenderer = createRenderer(direct)
            if (directRenderer != null) return create(direct, directRenderer, null, executor)

            // Some providers (mail attachments, cloud drives) hand out pipes that PdfRenderer
            // can't seek, so read the file into a local copy and try again.
            val copy = copyToCache(context, uri)
            val fd = try {
                ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (e: IOException) {
                copy.delete()
                throw PdfOpenException(PdfOpenException.Reason.UNREADABLE, e)
            }
            val renderer = try {
                createRenderer(fd)
            } catch (e: PdfOpenException) {
                copy.delete()
                throw e
            }
            if (renderer == null) {
                copy.delete()
                throw PdfOpenException(PdfOpenException.Reason.UNREADABLE)
            }
            return create(fd, renderer, copy, executor)
        }

        private fun openFileDescriptor(context: Context, uri: Uri): ParcelFileDescriptor {
            val fd = try {
                context.contentResolver.openFileDescriptor(uri, "r")
            } catch (e: SecurityException) {
                throw PdfOpenException(PdfOpenException.Reason.NO_ACCESS, e)
            } catch (e: FileNotFoundException) {
                throw PdfOpenException(PdfOpenException.Reason.NOT_FOUND, e)
            } catch (e: Exception) {
                throw PdfOpenException(PdfOpenException.Reason.NOT_FOUND, e)
            }
            return fd ?: throw PdfOpenException(PdfOpenException.Reason.NOT_FOUND)
        }

        /** Returns null, closing [fd], when the file can't be read as a PDF through [fd]. */
        private fun createRenderer(fd: ParcelFileDescriptor): PdfRenderer? = try {
            PdfRenderer(fd)
        } catch (e: SecurityException) {
            release(null, fd, null)
            throw PdfOpenException(PdfOpenException.Reason.PASSWORD_PROTECTED, e)
        } catch (e: Exception) {
            release(null, fd, null)
            null
        }

        private fun copyToCache(context: Context, uri: Uri): File {
            val file = File.createTempFile(COPY_PREFIX, ".pdf", context.cacheDir)
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw PdfOpenException(PdfOpenException.Reason.NOT_FOUND)
                input.use { source -> file.outputStream().use { source.copyTo(it) } }
                return file
            } catch (e: Exception) {
                file.delete()
                throw when (e) {
                    is PdfOpenException -> e
                    is SecurityException -> PdfOpenException(PdfOpenException.Reason.NO_ACCESS, e)
                    else -> PdfOpenException(PdfOpenException.Reason.UNREADABLE, e)
                }
            }
        }

        private fun create(
            fd: ParcelFileDescriptor,
            renderer: PdfRenderer,
            copy: File?,
            executor: ExecutorService,
        ): PdfDocument {
            try {
                val count = renderer.pageCount
                if (count <= 0) throw PdfOpenException(PdfOpenException.Reason.UNREADABLE)
                val widths = FloatArray(count)
                val heights = FloatArray(count)
                for (i in 0 until count) {
                    val page = renderer.openPage(i)
                    try {
                        val valid = page.width > 0 && page.height > 0
                        widths[i] = if (valid) page.width.toFloat() else LETTER_WIDTH
                        heights[i] = if (valid) page.height.toFloat() else LETTER_HEIGHT
                    } finally {
                        page.close()
                    }
                }
                return PdfDocument(fd, renderer, copy, executor, widths, heights)
            } catch (e: Exception) {
                release(renderer, fd, copy)
                throw e as? PdfOpenException ?: PdfOpenException(PdfOpenException.Reason.UNREADABLE, e)
            }
        }

        private fun release(renderer: PdfRenderer?, fd: ParcelFileDescriptor?, copy: File?) {
            try {
                renderer?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Closing renderer failed", e)
            }
            try {
                fd?.close()
            } catch (e: IOException) {
                Log.w(TAG, "Closing file failed", e)
            }
            copy?.delete()
        }
    }
}
