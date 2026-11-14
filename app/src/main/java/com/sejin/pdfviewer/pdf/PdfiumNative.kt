package com.sejin.pdfviewer.pdf

import java.nio.ByteBuffer

/**
 * JNI bindings to PDFium, implemented in src/main/cpp/pdfium_jni.cpp.
 *
 * PDFium is not thread safe: call these only from [PdfDocument]'s render thread. Unless noted,
 * coordinates are PDF page space (points, origin at the bottom-left of the unrotated page).
 */
internal object PdfiumNative {
    init {
        System.loadLibrary("sejinpdf")
        initLibrary()
    }

    const val ERROR_PASSWORD = 4
    const val ERROR_SECURITY = 5
    const val ERROR_FORMAT = 3

    const val ANNOT_TEXT = 1
    const val ANNOT_SQUARE = 5
    const val ANNOT_CIRCLE = 6
    const val ANNOT_HIGHLIGHT = 9
    const val ANNOT_UNDERLINE = 10
    const val ANNOT_SQUIGGLY = 11
    const val ANNOT_STRIKEOUT = 12
    const val ANNOT_STAMP = 13
    const val ANNOT_INK = 15

    const val FLAG_HIDDEN = 1 shl 1

    @JvmStatic external fun initLibrary()

    /**
     * Returns a document handle, or 0 on failure (see [getOpenError]). [fd] must stay open.
     * Handles are tagged pointers and may be negative; only 0 means failure.
     */
    @JvmStatic external fun openDocument(fd: Int, password: String?): Long

    /** The PDFium error code of the last failed [openDocument]. */
    @JvmStatic external fun getOpenError(): Int

    @JvmStatic external fun closeDocument(doc: Long)

    @JvmStatic external fun getPageCount(doc: Long): Int

    /** Fills [out] with displayed width, height pairs in points. */
    @JvmStatic external fun getPageSizes(doc: Long, out: FloatArray)

    @JvmStatic external fun loadPage(doc: Long, index: Int): Long

    @JvmStatic external fun closePage(page: Long)

    /** Affine map [a, b, c, d, e, f] from page space to display space (points, top-left origin). */
    @JvmStatic external fun getPageMatrix(page: Long, out: FloatArray)

    @JvmStatic external fun clearBuffer(buffer: ByteBuffer, size: Int)

    /** Renders into an RGBA [buffer]; [matrix] maps display space to pixels. */
    @JvmStatic external fun renderPage(
        page: Long,
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        matrix: FloatArray,
        clipLeft: Int,
        clipTop: Int,
        clipRight: Int,
        clipBottom: Int,
    ): Boolean

    @JvmStatic external fun loadTextPage(page: Long): Long

    @JvmStatic external fun closeTextPage(textPage: Long)

    @JvmStatic external fun getText(textPage: Long): String

    /** Left, top, right, bottom per character; NaN where a character has no box. */
    @JvmStatic external fun getCharBoxes(textPage: Long): FloatArray

    /** Flat description of the page's annotations; see [PdfAnnotation.parseAll]. */
    @JvmStatic external fun getAnnotations(page: Long): FloatArray

    /** [points] holds x, y pairs; a NaN pair separates strokes. Returns the new index or -1. */
    @JvmStatic external fun createInk(page: Long, points: FloatArray, color: Int, width: Float): Int

    @JvmStatic external fun createShape(
        page: Long,
        subtype: Int,
        left: Float,
        bottom: Float,
        right: Float,
        top: Float,
        stroke: Int,
        fill: Int,
        width: Float,
    ): Int

    /** [quads] holds 8 floats per quad: top-left, top-right, bottom-left, bottom-right. */
    @JvmStatic external fun createMarkup(page: Long, subtype: Int, quads: FloatArray, color: Int): Int

    @JvmStatic external fun createNote(page: Long, x: Float, y: Float, contents: String, color: Int): Int

    @JvmStatic external fun createImageStamp(
        doc: Long,
        page: Long,
        rgba: ByteBuffer,
        width: Int,
        height: Int,
        left: Float,
        bottom: Float,
        right: Float,
        top: Float,
    ): Int

    @JvmStatic external fun setAnnotationHidden(page: Long, index: Int, hidden: Boolean): Boolean

    @JvmStatic external fun getAnnotationContents(page: Long, index: Int): String?

    @JvmStatic external fun setAnnotationContents(page: Long, index: Int, contents: String): Boolean

    @JvmStatic external fun removeAnnotation(page: Long, index: Int): Boolean

    @JvmStatic external fun saveDocument(doc: Long, fd: Int, incremental: Boolean): Boolean

    /** Writes a copy with visible annotations merged into the pages, for printing and sharing. */
    @JvmStatic external fun writeFlattenedCopy(doc: Long, fd: Int): Boolean
}
