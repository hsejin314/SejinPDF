package com.sejin.pdfviewer.pdf

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * An annotation on a page, with its geometry in display space (points, top-left origin).
 * [index] is its position in the page's annotation list, which stays stable while a
 * document is open because SejinPDF only hides annotations instead of removing them.
 */
class PdfAnnotation(
    val index: Int,
    val subtype: Int,
    val flags: Int,
    val bounds: RectF,
    val inkPaths: List<FloatArray>,
    val quads: List<FloatArray>,
) {
    val isHidden: Boolean get() = flags and PdfiumNative.FLAG_HIDDEN != 0

    val isNote: Boolean get() = subtype == PdfiumNative.ANNOT_TEXT

    /** Whether the eraser may remove it; links, form fields and popups are left alone. */
    val isErasable: Boolean
        get() = subtype in ERASABLE

    /** Whether the point (x, y) touches this annotation, allowing [tolerance] points of slack. */
    fun hitTest(x: Float, y: Float, tolerance: Float): Boolean {
        if (x < bounds.left - tolerance || x > bounds.right + tolerance ||
            y < bounds.top - tolerance || y > bounds.bottom + tolerance
        ) {
            return false
        }
        return when (subtype) {
            PdfiumNative.ANNOT_INK -> inkPaths.any { path -> pathHit(path, x, y, tolerance) }
            PdfiumNative.ANNOT_SQUARE, PdfiumNative.ANNOT_CIRCLE -> outlineHit(x, y, tolerance)
            else -> if (quads.isNotEmpty()) quads.any { quadHit(it, x, y, tolerance) } else true
        }
    }

    private fun outlineHit(x: Float, y: Float, tolerance: Float): Boolean {
        val inside = x > bounds.left + tolerance && x < bounds.right - tolerance &&
            y > bounds.top + tolerance && y < bounds.bottom - tolerance
        return !inside
    }

    companion object {
        private val ERASABLE = setOf(
            PdfiumNative.ANNOT_TEXT, PdfiumNative.ANNOT_SQUARE, PdfiumNative.ANNOT_CIRCLE,
            PdfiumNative.ANNOT_HIGHLIGHT, PdfiumNative.ANNOT_UNDERLINE, PdfiumNative.ANNOT_SQUIGGLY,
            PdfiumNative.ANNOT_STRIKEOUT, PdfiumNative.ANNOT_STAMP, PdfiumNative.ANNOT_INK,
            4, // line
            7, // polygon
            8, // polyline
            3, // free text
        )

        /** Parses [PdfiumNative.getAnnotations] output, mapping page space through [toDisplay]. */
        fun parseAll(data: FloatArray, toDisplay: Affine): List<PdfAnnotation> {
            var p = 0
            val count = data[p++].toInt()
            val result = ArrayList<PdfAnnotation>(count)
            for (index in 0 until count) {
                val subtype = data[p++].toInt()
                val flags = data[p++].toInt()
                val bounds = mapRect(toDisplay, data[p], data[p + 1], data[p + 2], data[p + 3])
                p += 4
                val pathCount = data[p++].toInt()
                val paths = ArrayList<FloatArray>(pathCount)
                repeat(pathCount) {
                    val points = data[p++].toInt()
                    val path = FloatArray(points * 2)
                    for (k in 0 until points) {
                        val x = data[p + 2 * k]
                        val y = data[p + 2 * k + 1]
                        path[2 * k] = toDisplay.mapX(x, y)
                        path[2 * k + 1] = toDisplay.mapY(x, y)
                    }
                    p += points * 2
                    paths.add(path)
                }
                val quadCount = data[p++].toInt()
                val quads = ArrayList<FloatArray>(quadCount)
                repeat(quadCount) {
                    val quad = FloatArray(8)
                    for (k in 0 until 4) {
                        val x = data[p + 2 * k]
                        val y = data[p + 2 * k + 1]
                        quad[2 * k] = toDisplay.mapX(x, y)
                        quad[2 * k + 1] = toDisplay.mapY(x, y)
                    }
                    p += 8
                    quads.add(quad)
                }
                result.add(PdfAnnotation(index, subtype, flags, bounds, paths, quads))
            }
            return result
        }

        /** The axis-aligned bounds of a rectangle after mapping it through [transform]. */
        fun mapRect(transform: Affine, x1: Float, y1: Float, x2: Float, y2: Float): RectF {
            val xs = floatArrayOf(transform.mapX(x1, y1), transform.mapX(x2, y1), transform.mapX(x1, y2), transform.mapX(x2, y2))
            val ys = floatArrayOf(transform.mapY(x1, y1), transform.mapY(x2, y1), transform.mapY(x1, y2), transform.mapY(x2, y2))
            return RectF(xs.min(), ys.min(), xs.max(), ys.max())
        }

        private fun pathHit(path: FloatArray, x: Float, y: Float, tolerance: Float): Boolean {
            if (path.size == 2) return hypot(path[0] - x, path[1] - y) <= tolerance
            var i = 0
            while (i + 3 < path.size) {
                if (segmentDistance(x, y, path[i], path[i + 1], path[i + 2], path[i + 3]) <= tolerance) return true
                i += 2
            }
            return false
        }

        private fun quadHit(quad: FloatArray, x: Float, y: Float, tolerance: Float): Boolean {
            val left = min(min(quad[0], quad[2]), min(quad[4], quad[6])) - tolerance
            val right = max(max(quad[0], quad[2]), max(quad[4], quad[6])) + tolerance
            val top = min(min(quad[1], quad[3]), min(quad[5], quad[7])) - tolerance
            val bottom = max(max(quad[1], quad[3]), max(quad[5], quad[7])) + tolerance
            return x in left..right && y in top..bottom
        }

        fun segmentDistance(px: Float, py: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
            val dx = x2 - x1
            val dy = y2 - y1
            val lengthSquared = dx * dx + dy * dy
            if (lengthSquared < 1e-6f) return hypot(px - x1, py - y1)
            val t = (((px - x1) * dx + (py - y1) * dy) / lengthSquared).coerceIn(0f, 1f)
            return hypot(px - (x1 + t * dx), py - (y1 + t * dy))
        }
    }
}

/** The text of a page and each character's box in display space, for text markup. */
class PageText(val text: String, private val boxes: FloatArray) {
    val isEmpty: Boolean get() = (0 until text.length).none { hasBox(it) }

    private fun hasBox(i: Int) = !boxes[4 * i].isNaN() && boxes[4 * i + 2] > boxes[4 * i] && !text[i].isWhitespace()

    /** The character nearest to (x, y), or -1 if none is within [maxDistance] points. */
    fun charNear(x: Float, y: Float, maxDistance: Float = Float.MAX_VALUE): Int {
        var best = -1
        var bestDistance = maxDistance
        for (i in text.indices) {
            if (!hasBox(i)) continue
            val dx = max(max(boxes[4 * i] - x, 0f), x - boxes[4 * i + 2])
            val dy = max(max(boxes[4 * i + 1] - y, 0f), y - boxes[4 * i + 3])
            // Favor the line under the finger over a nearer neighbor on the next line.
            val distance = dx + dy * 3f
            if (distance < bestDistance) {
                bestDistance = distance
                best = i
                if (distance == 0f) break
            }
        }
        return best
    }

    /** Rectangles covering characters [from] through [to], merged into one per line. */
    fun lineRects(from: Int, to: Int): List<RectF> {
        val start = min(from, to)
        val end = max(from, to)
        val rects = ArrayList<RectF>()
        var current: RectF? = null
        for (i in start..end) {
            if (boxes[4 * i].isNaN() || boxes[4 * i + 2] <= boxes[4 * i]) continue
            val box = RectF(boxes[4 * i], boxes[4 * i + 1], boxes[4 * i + 2], boxes[4 * i + 3])
            val line = current
            if (line != null && sameLine(line, box)) {
                line.union(box)
            } else {
                if (line != null) rects.add(line)
                current = box
            }
        }
        current?.let { rects.add(it) }
        return rects
    }

    private fun sameLine(line: RectF, box: RectF): Boolean {
        val overlap = min(line.bottom, box.bottom) - max(line.top, box.top)
        return overlap > 0.5f * min(line.height(), box.height()) &&
            abs(box.left - line.right) < 3f * max(box.height(), 1f) + line.width()
    }

    companion object {
        fun from(text: String, pageBoxes: FloatArray, toDisplay: Affine): PageText {
            val boxes = FloatArray(pageBoxes.size)
            for (i in 0 until pageBoxes.size / 4) {
                if (pageBoxes[4 * i].isNaN()) {
                    for (k in 0 until 4) boxes[4 * i + k] = Float.NaN
                    continue
                }
                val rect = PdfAnnotation.mapRect(
                    toDisplay,
                    pageBoxes[4 * i], pageBoxes[4 * i + 1], pageBoxes[4 * i + 2], pageBoxes[4 * i + 3],
                )
                boxes[4 * i] = rect.left
                boxes[4 * i + 1] = rect.top
                boxes[4 * i + 2] = rect.right
                boxes[4 * i + 3] = rect.bottom
            }
            return PageText(text, boxes)
        }
    }
}
