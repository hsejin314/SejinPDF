package com.sejin.pdfviewer.pdf

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Shows every page of a [PdfDocument] in one vertical strip, with pinch zoom, double-tap zoom,
 * panning and fling.
 *
 * Pages are laid out to fit the view's width (zoom 1). Each page is rendered once at that size
 * and cached. When zoomed in, a screen-sized "detail" bitmap of just the visible area is
 * rendered at full resolution once the gesture settles and drawn over the cached pages, so text
 * stays sharp without rendering whole pages at high zoom.
 */
class PdfDocumentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onPageChanged(page: Int, pageCount: Int)
        fun onSingleTap()
    }

    var listener: Listener? = null

    /** Index of the page in the middle of the screen. */
    var currentPage = 0
        private set

    /** Draws pages with inverted colors for reading in the dark. */
    var nightMode = false
        set(value) {
            if (field == value) return
            field = value
            val filter = if (value) NIGHT_MODE_FILTER else null
            pagePaint.colorFilter = filter
            placeholderPaint.colorFilter = filter
            invalidate()
        }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pageGap = PAGE_GAP_DP * resources.displayMetrics.density

    private var document: PdfDocument? = null

    /**
     * Bumped whenever rendered bitmaps go stale (new document or new page layout), so results
     * of render jobs queued before that are dropped.
     */
    @Volatile
    private var renderEpoch = 0

    // Page layout at zoom 1, in pixels: every page spans x in [0, layoutWidth].
    private var layoutWidth = 0
    private var pageTops = FloatArray(0)
    private var pageHeights = FloatArray(0)
    private var contentHeight = 0f

    // Screen space covered by overlaid toolbars; the ends of the document can scroll clear of them.
    private var insetTop = 0f
    private var insetBottom = 0f

    // Screen point (x, y) shows layout point ((x + offsetX) / zoom, (y + offsetY) / zoom).
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    /** Page to jump to once the view has a size. */
    private var pendingPage = -1

    private val pageCache = object : LruCache<Int, Bitmap>(PAGE_CACHE_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.allocationByteCount
    }
    private val pendingRenders = HashSet<Int>()
    private val failedRenders = HashSet<Int>()

    // Pages worth rendering. The render thread reads these to skip pages scrolled past.
    @Volatile
    private var wantedFirst = 0

    @Volatile
    private var wantedLast = -1

    private class Detail(
        val bitmap: Bitmap,
        val zoom: Float,
        val offsetX: Float,
        val offsetY: Float,
        val epoch: Int,
    )

    private class DetailPage(val index: Int, val rect: RectF, val pointWidth: Float, val pointHeight: Float)

    private var detail: Detail? = null

    @Volatile
    private var detailSeq = 0
    private val detailRunnable = Runnable { requestDetail() }

    private val pagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val placeholderPaint = Paint().apply { color = Color.WHITE }
    private val pageRect = RectF()
    private val detailMatrix = Matrix()

    private val scroller = OverScroller(context)
    private var zoomAnimator: ValueAnimator? = null
    private var scaledDuringDoubleTap = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var lastFocusX = 0f
            private var lastFocusY = 0f

            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (document == null) return false
                zoomAnimator?.cancel()
                scroller.forceFinished(true)
                scaledDuringDoubleTap = true
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newZoom = (zoom * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                zoomAround(newZoom, lastFocusX, lastFocusY, detector.focusX, detector.focusY)
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                return true
            }
        },
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scroller.forceFinished(true)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                if (scaleDetector.isInProgress || document == null) return false
                offsetX += distanceX
                offsetY += distanceY
                clampOffsets()
                onViewportChanged()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (scaleDetector.isInProgress || document == null) return false
                fling(-velocityX, -velocityY)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                listener?.onSingleTap()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                scaledDuringDoubleTap = false
                return true
            }

            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                // Zoom on release, unless the second tap turned into a one-finger quick-scale drag.
                if (e.actionMasked == MotionEvent.ACTION_UP && !scaledDuringDoubleTap && document != null) {
                    animateZoomTo(if (zoom > 1.05f) MIN_ZOOM else DOUBLE_TAP_ZOOM, e.x, e.y)
                }
                return true
            }
        },
    )

    fun setDocument(document: PdfDocument?, initialPage: Int = 0) {
        this.document = document
        zoomAnimator?.cancel()
        scroller.forceFinished(true)
        zoom = 1f
        offsetX = 0f
        offsetY = 0f
        currentPage = -1
        pageTops = FloatArray(0)
        pageHeights = FloatArray(0)
        contentHeight = 0f
        resetRenders()
        pendingPage = if (document != null) initialPage.coerceIn(0, document.pageCount - 1) else -1
        if (document != null && width > 0) {
            computeLayout()
            showPendingPage()
        }
        invalidate()
    }

    /** Reserves [top] and [bottom] pixels of the view for overlaid toolbars. */
    fun setViewportInsets(top: Int, bottom: Int) {
        if (insetTop == top.toFloat() && insetBottom == bottom.toFloat()) return
        val atTop = offsetY <= -insetTop + 1f
        insetTop = top.toFloat()
        insetBottom = bottom.toFloat()
        if (atTop) offsetY = -insetTop
        clampOffsets()
        onViewportChanged()
    }

    fun goToPage(index: Int) {
        val document = document ?: return
        val page = index.coerceIn(0, document.pageCount - 1)
        if (pageTops.isEmpty()) {
            pendingPage = page
            return
        }
        zoomAnimator?.cancel()
        scroller.forceFinished(true)
        offsetY = (pageTops[page] - pageGap / 2f) * zoom - insetTop
        clampOffsets()
        onViewportChanged()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (document == null || w == 0) return
        if (pageTops.isEmpty()) {
            computeLayout()
            showPendingPage()
        } else if (w != layoutWidth) {
            // Keep the point at the top of the screen in place across rotation.
            val anchorY = (offsetY + insetTop) / zoom
            val anchorPage = pageIndexAt(anchorY)
            val pageFraction = (anchorY - pageTops[anchorPage]) / pageHeights[anchorPage]
            val xFraction = offsetX / (layoutWidth * zoom)
            computeLayout()
            offsetY = (pageTops[anchorPage] + pageFraction * pageHeights[anchorPage]) * zoom - insetTop
            offsetX = xFraction * layoutWidth * zoom
            clampOffsets()
            onViewportChanged()
        } else {
            clampOffsets()
            onViewportChanged()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            offsetX = scroller.currX.toFloat()
            offsetY = scroller.currY.toFloat()
            clampOffsets()
            onViewportChanged()
            if (!scroller.isFinished) postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        zoomAnimator?.cancel()
        mainHandler.removeCallbacksAndMessages(null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val document = document ?: return
        if (pageTops.isEmpty()) return

        var first = pageIndexAt(offsetY / zoom)
        if (first < pageTops.size - 1 && (pageTops[first] + pageHeights[first]) * zoom < offsetY) first++
        val last = pageIndexAt((offsetY + height) / zoom)
        for (i in first..last) {
            pageRectOnScreen(i, pageRect)
            val bitmap = pageCache.get(i)
            if (bitmap != null) {
                canvas.drawBitmap(bitmap, null, pageRect, pagePaint)
            } else {
                canvas.drawRect(pageRect, placeholderPaint)
            }
        }

        val detail = detail
        if (detail != null && detail.epoch == renderEpoch) {
            val scale = zoom / detail.zoom
            detailMatrix.setScale(scale, scale)
            detailMatrix.postTranslate(detail.offsetX * scale - offsetX, detail.offsetY * scale - offsetY)
            canvas.drawBitmap(detail.bitmap, detailMatrix, pagePaint)
        }

        requestPages(document, first, last)
    }

    private fun resetRenders() {
        renderEpoch++
        pageCache.evictAll()
        pendingRenders.clear()
        failedRenders.clear()
        detail = null
        detailSeq++
    }

    private fun computeLayout() {
        val document = document ?: return
        layoutWidth = width
        val count = document.pageCount
        pageTops = FloatArray(count)
        pageHeights = FloatArray(count)
        var y = pageGap
        for (i in 0 until count) {
            val height = layoutWidth * document.pageHeight(i) / document.pageWidth(i)
            pageTops[i] = y
            pageHeights[i] = height
            y += height + pageGap
        }
        contentHeight = y
        resetRenders()
    }

    private fun showPendingPage() {
        val page = pendingPage
        pendingPage = -1
        if (page >= 0) {
            goToPage(page)
        } else {
            clampOffsets()
            onViewportChanged()
        }
    }

    private fun maxOffsetY() = contentHeight * zoom - height + insetBottom

    private fun clampOffsets() {
        val scaledWidth = layoutWidth * zoom
        offsetX = if (scaledWidth <= width) (scaledWidth - width) / 2f else offsetX.coerceIn(0f, scaledWidth - width)
        val minY = -insetTop
        val maxY = maxOffsetY()
        offsetY = if (maxY <= minY) (minY + maxY) / 2f else offsetY.coerceIn(minY, maxY)
    }

    private fun onViewportChanged() {
        updateCurrentPage()
        invalidate()
        scheduleDetail()
    }

    private fun updateCurrentPage() {
        val document = document ?: return
        if (pageTops.isEmpty()) return
        val maxY = maxOffsetY()
        // A short last page may never reach the middle of the screen, so count the end as it.
        val page = if (maxY > -insetTop && offsetY >= maxY - 1f) {
            document.pageCount - 1
        } else {
            pageIndexAt((offsetY + height / 2f) / zoom)
        }
        if (page != currentPage) {
            currentPage = page
            listener?.onPageChanged(page, document.pageCount)
        }
    }

    /** Returns the last page whose top is at or above layout coordinate [y]. */
    private fun pageIndexAt(y: Float): Int {
        var low = 0
        var high = pageTops.size - 1
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (pageTops[mid] <= y) low = mid else high = mid - 1
        }
        return low
    }

    private fun pageRectOnScreen(index: Int, out: RectF) {
        val top = pageTops[index] * zoom - offsetY
        out.set(-offsetX, top, layoutWidth * zoom - offsetX, top + pageHeights[index] * zoom)
    }

    private fun zoomAround(newZoom: Float, fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val layoutX = (offsetX + fromX) / zoom
        val layoutY = (offsetY + fromY) / zoom
        zoom = newZoom
        offsetX = layoutX * zoom - toX
        offsetY = layoutY * zoom - toY
        clampOffsets()
        onViewportChanged()
    }

    private fun animateZoomTo(target: Float, focusX: Float, focusY: Float) {
        zoomAnimator?.cancel()
        scroller.forceFinished(true)
        val start = zoom
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ZOOM_ANIMATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                zoomAround(start + (target - start) * t, focusX, focusY, focusX, focusY)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    scheduleDetail()
                }
            })
            start()
        }
    }

    private fun fling(velocityX: Float, velocityY: Float) {
        val scaledWidth = layoutWidth * zoom
        val minX: Int
        val maxX: Int
        if (scaledWidth <= width) {
            minX = offsetX.roundToInt()
            maxX = minX
        } else {
            minX = 0
            maxX = (scaledWidth - width).toInt()
        }
        val minY: Int
        val maxY: Int
        if (maxOffsetY() <= -insetTop) {
            minY = offsetY.roundToInt()
            maxY = minY
        } else {
            minY = (-insetTop).roundToInt()
            maxY = maxOffsetY().toInt()
        }
        scroller.fling(
            offsetX.roundToInt(), offsetY.roundToInt(),
            velocityX.roundToInt(), velocityY.roundToInt(),
            minX, maxX, minY, maxY,
        )
        postInvalidateOnAnimation()
    }

    private fun requestPages(document: PdfDocument, first: Int, last: Int) {
        val from = max(0, first - PREFETCH_PAGES)
        val to = min(document.pageCount - 1, last + PREFETCH_PAGES)
        wantedFirst = from
        wantedLast = to
        for (i in first..last) requestPage(document, i)
        for (i in from until first) requestPage(document, i)
        for (i in last + 1..to) requestPage(document, i)
    }

    private fun requestPage(document: PdfDocument, index: Int) {
        if (index in failedRenders || pageCache.get(index) != null || !pendingRenders.add(index)) return

        // Cap the bitmap size so very long pages don't exhaust memory or exceed texture limits.
        val pageWidth = layoutWidth.toFloat()
        val pageHeight = pageHeights[index]
        var scale = 1f
        if (pageWidth * pageHeight > MAX_PAGE_PIXELS) scale = sqrt(MAX_PAGE_PIXELS / (pageWidth * pageHeight))
        if (pageHeight * scale > MAX_BITMAP_SIDE) scale = MAX_BITMAP_SIDE / pageHeight
        val bitmapWidth = max(1, (pageWidth * scale).roundToInt())
        val bitmapHeight = max(1, (pageHeight * scale).roundToInt())

        val epoch = renderEpoch
        document.execute {
            val skipped = epoch != renderEpoch || index < wantedFirst || index > wantedLast
            val bitmap = if (skipped) null else renderPageBitmap(document, index, bitmapWidth, bitmapHeight)
            mainHandler.post { onPageRendered(epoch, index, bitmap, skipped) }
        }
    }

    private fun onPageRendered(epoch: Int, index: Int, bitmap: Bitmap?, skipped: Boolean) {
        if (epoch != renderEpoch) return
        pendingRenders.remove(index)
        when {
            bitmap != null -> {
                pageCache.put(index, bitmap)
                invalidate()
            }
            // It may have scrolled back into view while it waited; draw again to re-request it.
            skipped -> if (index in wantedFirst..wantedLast) invalidate()
            else -> failedRenders.add(index)
        }
    }

    private fun scheduleDetail() {
        mainHandler.removeCallbacks(detailRunnable)
        mainHandler.postDelayed(detailRunnable, DETAIL_DELAY_MS)
    }

    private fun requestDetail() {
        val document = document ?: return
        if (pageTops.isEmpty() || width == 0 || height == 0) return
        if (zoom <= 1.01f) {
            // Cached pages are already rendered at this size.
            detailSeq++
            if (detail != null) {
                detail = null
                invalidate()
            }
            return
        }
        if (!scroller.isFinished || scaleDetector.isInProgress || zoomAnimator?.isRunning == true) {
            scheduleDetail()
            return
        }
        val current = detail
        if (current != null && current.epoch == renderEpoch && current.zoom == zoom &&
            current.offsetX == offsetX && current.offsetY == offsetY
        ) {
            return
        }

        val seq = ++detailSeq
        val epoch = renderEpoch
        val viewWidth = width
        val viewHeight = height
        val detailZoom = zoom
        val detailOffsetX = offsetX
        val detailOffsetY = offsetY
        val pages = ArrayList<DetailPage>()
        for (i in pageIndexAt(offsetY / zoom)..pageIndexAt((offsetY + height) / zoom)) {
            val rect = RectF()
            pageRectOnScreen(i, rect)
            if (rect.bottom > 0f && rect.top < viewHeight) {
                pages.add(DetailPage(i, rect, document.pageWidth(i), document.pageHeight(i)))
            }
        }

        document.execute {
            val bitmap = renderDetail(document, seq, viewWidth, viewHeight, pages) ?: return@execute
            mainHandler.post {
                if (seq == detailSeq && epoch == renderEpoch) {
                    detail = Detail(bitmap, detailZoom, detailOffsetX, detailOffsetY, epoch)
                    invalidate()
                }
            }
        }
    }

    /** Runs on the render thread. Returns null if a newer request superseded this one. */
    private fun renderDetail(
        document: PdfDocument,
        seq: Int,
        viewWidth: Int,
        viewHeight: Int,
        pages: List<DetailPage>,
    ): Bitmap? {
        if (seq != detailSeq) return null
        return try {
            val bitmap = Bitmap.createBitmap(viewWidth, viewHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val paper = Paint().apply { color = Color.WHITE }
            val clip = Rect()
            val transform = Matrix()
            for (page in pages) {
                if (seq != detailSeq) return null
                val rect = page.rect
                clip.set(
                    max(0, floor(rect.left).toInt()),
                    max(0, floor(rect.top).toInt()),
                    min(viewWidth, ceil(rect.right).toInt()),
                    min(viewHeight, ceil(rect.bottom).toInt()),
                )
                if (clip.isEmpty) continue
                canvas.drawRect(clip, paper)
                transform.setScale(rect.width() / page.pointWidth, rect.height() / page.pointHeight)
                transform.postTranslate(rect.left, rect.top)
                document.renderPage(page.index, bitmap, clip, transform)
            }
            bitmap
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    companion object {
        private const val PAGE_GAP_DP = 8f
        private const val MIN_ZOOM = 1f
        private const val MAX_ZOOM = 6f
        private const val DOUBLE_TAP_ZOOM = 2.5f
        private const val ZOOM_ANIMATION_MS = 220L
        private const val DETAIL_DELAY_MS = 120L
        private const val PREFETCH_PAGES = 1
        private const val MAX_PAGE_PIXELS = 8_000_000f
        private const val MAX_BITMAP_SIDE = 8192f
        private val PAGE_CACHE_BYTES = (Runtime.getRuntime().maxMemory() / 4).coerceAtMost(256L * 1024 * 1024).toInt()

        /** Inverts colors, softened so white paper turns dark gray rather than pure black. */
        val NIGHT_MODE_FILTER = ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    -0.8f, 0f, 0f, 0f, 230f,
                    0f, -0.8f, 0f, 0f, 230f,
                    0f, 0f, -0.8f, 0f, 230f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            ),
        )

        /** What white paper looks like through [NIGHT_MODE_FILTER]. */
        val NIGHT_MODE_PAPER = Color.rgb(26, 26, 26)

        private fun renderPageBitmap(document: PdfDocument, index: Int, width: Int, height: Int): Bitmap? = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(Color.WHITE)
                document.renderPage(index, it, null, null)
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }
}
