package com.sejin.pdfviewer.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class PdfOpenException(val reason: Reason, cause: Throwable? = null) : Exception(reason.name, cause) {
    enum class Reason { NO_ACCESS, NOT_FOUND, PASSWORD_REQUIRED, UNREADABLE }
}

/** Fills [clipLeft, clipTop, clipRight, clipBottom] of a bitmap with page [index], drawn through [transform]. */
class RenderRequest(
    val index: Int,
    val transform: Affine,
    val clipLeft: Int,
    val clipTop: Int,
    val clipRight: Int,
    val clipBottom: Int,
)

/**
 * An open PDF file, rendered and edited with PDFium.
 *
 * The document reads from a private working copy of the file, so the original can be
 * overwritten with saved changes while the document stays open. PDFium is not thread safe, so
 * every call into it happens on one background thread shared by all documents; queue work there
 * with [execute]. Methods marked "render thread" may only be called from such a task.
 *
 * Positions are in display space: points with the origin at the top-left of the page as PDF
 * viewers show it (after the page's own /Rotate).
 */
class PdfDocument private constructor(
    private val handle: Long,
    private val workingFile: File,
    private val workingFd: ParcelFileDescriptor,
    private val widths: FloatArray,
    private val heights: FloatArray,
) {
    val pageCount: Int get() = widths.size

    @Volatile
    var isClosed = false
        private set

    // Render-thread state.
    private val pages = object : LinkedHashMap<Int, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Long>): Boolean {
            if (size <= MAX_OPEN_PAGES) return false
            PdfiumNative.closePage(eldest.value)
            return true
        }
    }
    private val displayMatrices = arrayOfNulls<Affine>(widths.size)
    private val texts = HashMap<Int, PageText>()

    /** Displayed page width in points. */
    fun pageWidth(index: Int): Float = widths[index]

    /** Displayed page height in points. */
    fun pageHeight(index: Int): Float = heights[index]

    /** Runs [task] on the render thread. Tasks still queued when the document closes are dropped. */
    fun execute(task: () -> Unit) {
        if (isClosed) return
        try {
            renderThread.execute {
                if (!isClosed) {
                    try {
                        task()
                    } catch (e: Exception) {
                        Log.w(TAG, "Render task failed", e)
                    } catch (e: OutOfMemoryError) {
                        Log.w(TAG, "Render task ran out of memory", e)
                    }
                }
            }
        } catch (e: RejectedExecutionException) {
            // The process is shutting down.
        }
    }

    /** Renders each request into [bitmap] (ARGB_8888). Pixels outside every clip become transparent. Render thread. */
    fun render(bitmap: Bitmap, requests: List<RenderRequest>) {
        val width = bitmap.width
        val height = bitmap.height
        val buffer = pixelBuffer(width * height * 4)
        PdfiumNative.clearBuffer(buffer, width * height * 4)
        for (request in requests) {
            val left = request.clipLeft.coerceIn(0, width)
            val top = request.clipTop.coerceIn(0, height)
            val right = request.clipRight.coerceIn(0, width)
            val bottom = request.clipBottom.coerceIn(0, height)
            if (right <= left || bottom <= top) continue
            PdfiumNative.renderPage(page(request.index), buffer, width, height, request.transform.toArray(), left, top, right, bottom)
        }
        buffer.position(0)
        buffer.limit(width * height * 4)
        bitmap.copyPixelsFromBuffer(buffer)
    }

    /** Renders page [index] to fill all of [bitmap], unrotated. Render thread. */
    fun renderWhole(index: Int, bitmap: Bitmap) {
        val transform = Affine.scale(bitmap.width / widths[index], bitmap.height / heights[index])
        render(bitmap, listOf(RenderRequest(index, transform, 0, 0, bitmap.width, bitmap.height)))
    }

    /** Render thread. */
    fun pageText(index: Int): PageText = texts.getOrPut(index) {
        val textPage = PdfiumNative.loadTextPage(page(index))
        if (textPage == 0L) return@getOrPut PageText("", FloatArray(0))
        try {
            PageText.from(PdfiumNative.getText(textPage), PdfiumNative.getCharBoxes(textPage), displayMatrix(index))
        } finally {
            PdfiumNative.closeTextPage(textPage)
        }
    }

    /** The page's annotations, including hidden ones. Render thread. */
    fun annotations(index: Int): List<PdfAnnotation> =
        PdfAnnotation.parseAll(PdfiumNative.getAnnotations(page(index)), displayMatrix(index))

    /** Adds one ink annotation; [strokes] hold x, y pairs in display space. Returns its index or -1. Render thread. */
    fun addInk(index: Int, strokes: List<FloatArray>, color: Int, width: Float): Int {
        val toPage = displayMatrix(index).inverted()
        val points = ArrayList<Float>()
        for (stroke in strokes) {
            if (points.isNotEmpty()) {
                points.add(Float.NaN)
                points.add(Float.NaN)
            }
            var i = 0
            while (i + 1 < stroke.size) {
                points.add(toPage.mapX(stroke[i], stroke[i + 1]))
                points.add(toPage.mapY(stroke[i], stroke[i + 1]))
                i += 2
            }
        }
        return PdfiumNative.createInk(page(index), points.toFloatArray(), color, width)
    }

    /** Adds a rectangle ([ellipse] false) or ellipse inside [rect]. Render thread. */
    fun addShape(index: Int, ellipse: Boolean, rect: RectF, color: Int, width: Float): Int {
        val bounds = PdfAnnotation.mapRect(displayMatrix(index).inverted(), rect.left, rect.top, rect.right, rect.bottom)
        val subtype = if (ellipse) PdfiumNative.ANNOT_CIRCLE else PdfiumNative.ANNOT_SQUARE
        return PdfiumNative.createShape(
            page(index), subtype, bounds.left, bounds.top, bounds.right, bounds.bottom, color, 0, width,
        )
    }

    /** Adds a text markup ([subtype] highlight, underline, squiggly or strikeout) over [rects]. Render thread. */
    fun addMarkup(index: Int, subtype: Int, rects: List<RectF>, color: Int): Int {
        val toPage = displayMatrix(index).inverted()
        val quads = FloatArray(rects.size * 8)
        rects.forEachIndexed { i, rect ->
            // Quad corners in reading order: top-left, top-right, bottom-left, bottom-right.
            val corners = floatArrayOf(rect.left, rect.top, rect.right, rect.top, rect.left, rect.bottom, rect.right, rect.bottom)
            for (k in 0 until 4) {
                quads[8 * i + 2 * k] = toPage.mapX(corners[2 * k], corners[2 * k + 1])
                quads[8 * i + 2 * k + 1] = toPage.mapY(corners[2 * k], corners[2 * k + 1])
            }
        }
        return PdfiumNative.createMarkup(page(index), subtype, quads, color)
    }

    /** Adds a sticky note with its icon's top-left at (x, y). Render thread. */
    fun addNote(index: Int, x: Float, y: Float, text: String, color: Int): Int {
        val toPage = displayMatrix(index).inverted()
        // The icon is drawn upright in page space, so anchor whichever corner ends up top-left.
        val corner = PdfAnnotation.mapRect(toPage, x, y, x + NOTE_SIZE, y + NOTE_SIZE)
        return PdfiumNative.createNote(page(index), corner.left, corner.bottom, text, color)
    }

    /** Adds an image stamp filling [rect]. Render thread. */
    fun addImage(index: Int, rect: RectF, image: Bitmap): Int {
        val bounds = PdfAnnotation.mapRect(displayMatrix(index).inverted(), rect.left, rect.top, rect.right, rect.bottom)
        val pixels = ByteBuffer.allocateDirect(image.width * image.height * 4)
        image.copyPixelsToBuffer(pixels)
        return PdfiumNative.createImageStamp(
            handle, page(index), pixels, image.width, image.height,
            bounds.left, bounds.top, bounds.right, bounds.bottom,
        )
    }

    /** Render thread. */
    fun setHidden(index: Int, annotation: Int, hidden: Boolean): Boolean =
        PdfiumNative.setAnnotationHidden(page(index), annotation, hidden)

    /** Render thread. */
    fun noteText(index: Int, annotation: Int): String = PdfiumNative.getAnnotationContents(page(index), annotation) ?: ""

    /** Render thread. */
    fun setNoteText(index: Int, annotation: Int, text: String): Boolean =
        PdfiumNative.setAnnotationContents(page(index), annotation, text)

    /** Removes annotations for good, given as page index to annotation indices. Render thread. */
    fun removeAnnotations(byPage: Map<Int, Collection<Int>>) {
        for ((index, annotations) in byPage) {
            val page = page(index)
            for (annotation in annotations.sortedDescending()) PdfiumNative.removeAnnotation(page, annotation)
        }
    }

    /** Writes the document with all edits to [file]. Render thread. */
    fun saveTo(file: File): Boolean = try {
        ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        ).use { PdfiumNative.saveDocument(handle, it.fd, true) }
    } catch (e: IOException) {
        Log.w(TAG, "Saving failed", e)
        false
    }

    /**
     * Writes a copy of the document with its visible annotations merged into the page content,
     * for printers and viewers that don't draw annotations. Render thread.
     */
    fun writeFlattenedCopy(file: File): Boolean = try {
        ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
        ).use { PdfiumNative.writeFlattenedCopy(handle, it.fd) }
    } catch (e: IOException) {
        Log.w(TAG, "Writing a flattened copy failed", e)
        false
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        try {
            renderThread.execute {
                for (page in pages.values) PdfiumNative.closePage(page)
                pages.clear()
                PdfiumNative.closeDocument(handle)
                closeQuietly(workingFd)
                workingFile.delete()
            }
        } catch (e: RejectedExecutionException) {
            // The process is shutting down.
        }
    }

    /** The loaded page, or 0 if PDFium couldn't load it (PDFium calls ignore a 0 page). */
    private fun page(index: Int): Long =
        pages[index] ?: PdfiumNative.loadPage(handle, index).also { if (it != 0L) pages[index] = it }

    /** Page space to display space. Render thread. */
    private fun displayMatrix(index: Int): Affine = displayMatrices[index] ?: run {
        val values = FloatArray(6)
        PdfiumNative.getPageMatrix(page(index), values)
        Affine.of(values).also { displayMatrices[index] = it }
    }

    companion object {
        private const val TAG = "PdfDocument"
        private const val COPY_PREFIX = "opened-"
        private const val MAX_OPEN_PAGES = 8
        private const val NOTE_SIZE = 20f

        private val renderThread = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "pdfium") }

        /** Render-thread scratch space for pixels, reused between renders. */
        private var buffer: ByteBuffer? = null

        private fun pixelBuffer(size: Int): ByteBuffer {
            val current = buffer
            if (current != null && current.capacity() >= size) return current
            return ByteBuffer.allocateDirect(size).also { buffer = it }
        }

        /**
         * Copies [uri] into a private working file that [open] reads from. This reads the whole
         * file, so call it off the main thread.
         */
        fun copyToWorkingFile(context: Context, uri: Uri): File {
            if (uri.scheme == "file" && !isSharedStorageFile(uri)) throw PdfOpenException(PdfOpenException.Reason.NO_ACCESS)
            val file = File.createTempFile(COPY_PREFIX, ".pdf", context.cacheDir)
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw PdfOpenException(PdfOpenException.Reason.NOT_FOUND)
                input.use { source -> file.outputStream().use { source.copyTo(it) } }
                if (file.length() == 0L) throw PdfOpenException(PdfOpenException.Reason.UNREADABLE)
                return file
            } catch (e: Exception) {
                file.delete()
                throw when (e) {
                    is PdfOpenException -> e
                    is SecurityException -> PdfOpenException(PdfOpenException.Reason.NO_ACCESS, e)
                    is FileNotFoundException -> PdfOpenException(PdfOpenException.Reason.NOT_FOUND, e)
                    else -> PdfOpenException(PdfOpenException.Reason.UNREADABLE, e)
                }
            }
        }

        /**
         * Opens a working file made by [copyToWorkingFile] and takes ownership of it. Blocks until
         * the render thread has read the page list. Throws [PdfOpenException]; on
         * [PdfOpenException.Reason.PASSWORD_REQUIRED] the file is kept so the caller can retry
         * with a password.
         */
        fun open(workingFile: File, password: String? = null): PdfDocument {
            try {
                return renderThread.submit(Callable { openOnRenderThread(workingFile, password) }).get()
            } catch (e: ExecutionException) {
                val cause = e.cause
                if (cause !is PdfOpenException || cause.reason != PdfOpenException.Reason.PASSWORD_REQUIRED) {
                    workingFile.delete()
                }
                throw cause as? PdfOpenException ?: PdfOpenException(PdfOpenException.Reason.UNREADABLE, cause)
            }
        }

        /**
         * Whether a file:// uri points into the phone's shared storage. The viewer is exported, so
         * another app could otherwise make SejinPDF read, and later overwrite, its own private
         * files (or other paths only SejinPDF can reach) by handing it a crafted file:// uri.
         */
        fun isSharedStorageFile(uri: Uri): Boolean {
            val path = uri.path ?: return false
            val canonical = try {
                File(path).canonicalPath
            } catch (e: IOException) {
                return false
            }
            return canonical.startsWith("/storage/")
        }

        /** Deletes working files left behind by a previous process. */
        fun deleteLeftoverCopies(context: Context) {
            context.cacheDir.listFiles()
                ?.filter { it.name.startsWith(COPY_PREFIX) }
                ?.forEach { it.delete() }
        }

        private fun openOnRenderThread(workingFile: File, password: String?): PdfDocument {
            val fd = try {
                ParcelFileDescriptor.open(workingFile, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (e: FileNotFoundException) {
                throw PdfOpenException(PdfOpenException.Reason.NOT_FOUND, e)
            }
            val handle = PdfiumNative.openDocument(fd.fd, password)
            if (handle == 0L) {
                closeQuietly(fd)
                val error = PdfiumNative.getOpenError()
                throw PdfOpenException(
                    if (error == PdfiumNative.ERROR_PASSWORD) {
                        PdfOpenException.Reason.PASSWORD_REQUIRED
                    } else {
                        PdfOpenException.Reason.UNREADABLE
                    },
                    IOException("PDFium error $error"),
                )
            }
            val count = PdfiumNative.getPageCount(handle)
            if (count <= 0) {
                PdfiumNative.closeDocument(handle)
                closeQuietly(fd)
                throw PdfOpenException(PdfOpenException.Reason.UNREADABLE)
            }
            val sizes = FloatArray(count * 2)
            PdfiumNative.getPageSizes(handle, sizes)
            val widths = FloatArray(count) { sizes[2 * it] }
            val heights = FloatArray(count) { sizes[2 * it + 1] }
            return PdfDocument(handle, workingFile, fd, widths, heights)
        }

        private fun closeQuietly(fd: ParcelFileDescriptor) {
            try {
                fd.close()
            } catch (e: IOException) {
                Log.w(TAG, "Closing file failed", e)
            }
        }
    }
}
