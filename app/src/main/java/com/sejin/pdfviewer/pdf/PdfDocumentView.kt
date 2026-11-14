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
import android.graphics.PointF
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Shows every page of a [PdfDocument] in one vertical strip, with pinch zoom, double-tap zoom,
 * panning, fling and 90° view rotation.
 *
 * Pages are laid out to fit the view's width (zoom 1), one per row or two side by side (see
 * [SpreadMode]). Each page is rendered once at that size
 * and cached. When zoomed in, a screen-sized "detail" bitmap of just the visible area is
 * rendered at full resolution once the gesture settles and drawn over the cached pages, so text
 * stays sharp without rendering whole pages at high zoom.
 *
 * Drawing input (pen strokes and other annotation gestures) is handed to an [InputHandler];
 * this view keeps panning and zooming for the touches the handler doesn't claim.
 */
class PdfDocumentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onPageChanged(page: Int, pageCount: Int)
        fun onSingleTap()
    }

    /** Receives touches meant for annotating rather than navigating. */
    interface InputHandler {
        /** Whether the pointer at [pointerIndex] (just pressed) starts a drawing gesture. */
        fun wantsGesture(event: MotionEvent, pointerIndex: Int): Boolean

        /** Whether a touch starting at [pointerIndex] is probably a resting palm, to be ignored. */
        fun isPalm(event: MotionEvent, pointerIndex: Int): Boolean

        /** Every event of a drawing gesture; the gesture follows pointer [pointerId]. */
        fun onGestureEvent(event: MotionEvent, pointerId: Int)

        fun onHover(event: MotionEvent)

        /** A navigation tap that wasn't a double tap. Returns whether it was used. */
        fun onTap(x: Float, y: Float): Boolean

        /** Called after pages and before the scroll position changes; draws in-progress input. */
        fun drawOverlay(canvas: Canvas)

        /** Page [index] was drawn from fresh content. */
        fun onPageRendered(index: Int)
    }

    /** How pages are arranged in rows. */
    enum class SpreadMode {
        /** Two pages side by side on a tablet held sideways, otherwise one. */
        AUTO,
        SINGLE,
        DOUBLE,

        /** Two pages side by side, with the first page (a cover) on its own. */
        DOUBLE_COVER,
    }

    var listener: Listener? = null

    var inputHandler: InputHandler? = null

    var spreadMode = SpreadMode.AUTO
        set(value) {
            if (field == value) return
            field = value
            relayoutKeepingPage()
        }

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

    /** Clockwise rotation of every page, in degrees: 0, 90, 180 or 270. */
    var pageRotation = 0
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pageGap = PAGE_GAP_DP * resources.displayMetrics.density
    private val wheelStep = WHEEL_STEP_DP * resources.displayMetrics.density

    var document: PdfDocument? = null
        private set

    /**
     * Bumped whenever rendered bitmaps go stale (new document or new page layout), so results
     * of render jobs queued before that are dropped.
     */
    @Volatile
    private var renderEpoch = 0

    /** Bumped whenever annotations change; every bitmap records the value it was rendered at. */
    private var contentVersion = 0
    private val requiredVersions = HashMap<Int, Int>()

    // Page layout at zoom 1, in pixels, within x in [0, layoutWidth]. Pages sharing a row have
    // the same top, so tops never decrease with the page index.
    private var layoutWidth = 0
    private var pageLefts = FloatArray(0)
    private var pageTops = FloatArray(0)
    private var pageWidths = FloatArray(0)
    private var pageHeights = FloatArray(0)
    private var pageScales = FloatArray(0)

    /** The first page in each page's row. */
    private var rowStarts = IntArray(0)

    /** The arrangement the current layout was made with (never AUTO). */
    private var layoutSpread = SpreadMode.SINGLE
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

    private class PageBitmap(val bitmap: Bitmap, val version: Int)

    private val pageCache = object : LruCache<Int, PageBitmap>(PAGE_CACHE_BYTES) {
        override fun sizeOf(key: Int, value: PageBitmap): Int = value.bitmap.allocationByteCount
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
        val version: Int,
        val pages: Set<Int>,
    )

    private var detail: Detail? = null

    @Volatile
    private var detailSeq = 0
    private var detailForced = false
    private val detailRunnable = Runnable { requestDetail() }

    private val pagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val placeholderPaint = Paint().apply { color = Color.WHITE }
    private val pageRect = RectF()
    private val detailMatrix = Matrix()

    private val scroller = OverScroller(context)
    private var zoomAnimator: ValueAnimator? = null
    private var scaledDuringDoubleTap = false

    // Touch routing between navigation and the input handler.
    private var drawingPointerId = NO_POINTER
    private var ignoringGesture = false

    /** Set while handling a touch event that arrived with a Samsung S Pen button action code. */
    private var samsungButtonEvent = false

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
                if (inputHandler?.onTap(e.x, e.y) != true) listener?.onSingleTap()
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

    fun setDocument(document: PdfDocument?, initialPage: Int = 0, rotation: Int = 0) {
        this.document = document
        pageRotation = rotation
        zoomAnimator?.cancel()
        scroller.forceFinished(true)
        zoom = 1f
        offsetX = 0f
        offsetY = 0f
        currentPage = -1
        pageLefts = FloatArray(0)
        pageTops = FloatArray(0)
        pageWidths = FloatArray(0)
        pageHeights = FloatArray(0)
        pageScales = FloatArray(0)
        rowStarts = IntArray(0)
        contentHeight = 0f
        requiredVersions.clear()
        resetRenders()
        pendingPage = if (document != null) initialPage.coerceIn(0, document.pageCount - 1) else -1
        if (document != null && width > 0) {
            computeLayout()
            showPendingPage()
        }
        invalidate()
    }

    /** Rotates every page by [degrees] clockwise (a multiple of 90), keeping the current page in view. */
    fun rotatePages(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == pageRotation) return
        pageRotation = normalized
        relayoutKeepingPage()
    }

    /** Lays the pages out again (zoom reset) and returns to the page that was on screen. */
    private fun relayoutKeepingPage() {
        val document = document ?: return
        if (pageTops.isEmpty()) return
        val page = currentPage.coerceIn(0, document.pageCount - 1)
        zoom = 1f
        computeLayout()
        goToPage(page)
    }

    /** Scrolls smoothly by [fraction] of the visible height; positive goes down. */
    fun scrollByScreen(fraction: Float) {
        if (pageTops.isEmpty()) return
        zoomAnimator?.cancel()
        scroller.forceFinished(true)
        val distance = fraction * (height - insetTop - insetBottom)
        scroller.startScroll(offsetX.roundToInt(), offsetY.roundToInt(), 0, distance.roundToInt(), KEY_SCROLL_MS)
        postInvalidateOnAnimation()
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
        // When zoomed in on a row of two pages, bring the requested one into view.
        val left = pageLefts[page] * zoom - offsetX
        if (left < 0f || left + pageWidths[page] * zoom > width) offsetX = pageLefts[page] * zoom
        clampOffsets()
        onViewportChanged()
    }

    /**
     * Marks page [index] as changed so it is rendered again, keeping the old picture until the
     * new one is ready. Returns the content version the new picture will carry.
     */
    fun refreshPage(index: Int): Int {
        contentVersion++
        requiredVersions[index] = contentVersion
        failedRenders.remove(index)
        detailForced = true
        mainHandler.removeCallbacks(detailRunnable)
        mainHandler.post(detailRunnable)
        invalidate()
        return contentVersion
    }

    /** The content version of what is on screen for page [index], or -1 if nothing is. */
    fun visibleContentVersion(index: Int): Int {
        val detail = detail
        if (detail != null && detail.epoch == renderEpoch && index in detail.pages) return detail.version
        return pageCache.get(index)?.version ?: -1
    }

    /** The page under screen point (x, y), or -1 if it falls between or beside pages. */
    fun pageAt(x: Float, y: Float): Int {
        if (pageTops.isEmpty()) return -1
        val layoutX = (x + offsetX) / zoom
        val layoutY = (y + offsetY) / zoom
        val last = pageIndexAt(layoutY)
        for (page in rowStarts[last]..last) {
            if (layoutX >= pageLefts[page] && layoutX <= pageLefts[page] + pageWidths[page] &&
                layoutY >= pageTops[page] && layoutY <= pageTops[page] + pageHeights[page]
            ) {
                return page
            }
        }
        return -1
    }

    /** Maps display-space points of page [index] to the screen. */
    fun displayToScreen(index: Int): Affine = displayToLayout(index).then(layoutToScreen())

    /** Converts screen point (x, y) to display space of page [index]. */
    fun screenToDisplay(index: Int, x: Float, y: Float, out: PointF): PointF {
        val inverse = displayToScreen(index).inverted()
        out.set(inverse.mapX(x, y), inverse.mapY(x, y))
        return out
    }

    /** Displayed width of page [index] in points, before this view's rotation. */
    fun displayWidth(index: Int): Float = document?.pageWidth(index) ?: 0f

    /** Displayed height of page [index] in points, before this view's rotation. */
    fun displayHeight(index: Int): Float = document?.pageHeight(index) ?: 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (document == null || w == 0) return
        if (pageTops.isEmpty()) {
            computeLayout()
            showPendingPage()
        } else if (w != layoutWidth || effectiveSpread() != layoutSpread) {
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
        // While its side button is held, the S Pen on many Galaxy devices reports Samsung's own
        // action codes instead of the standard ones. Treat them as ordinary touches that carry
        // the button, so they draw (as the eraser) instead of being ignored.
        val samsungAction = when (event.actionMasked) {
            SPEN_ACTION_DOWN -> MotionEvent.ACTION_DOWN
            SPEN_ACTION_UP -> MotionEvent.ACTION_UP
            SPEN_ACTION_MOVE -> MotionEvent.ACTION_MOVE
            SPEN_ACTION_CANCEL -> MotionEvent.ACTION_CANCEL
            else -> return handleTouch(event)
        }
        val normalized = MotionEvent.obtain(event)
        normalized.action = samsungAction
        samsungButtonEvent = true
        try {
            return handleTouch(normalized)
        } finally {
            samsungButtonEvent = false
            normalized.recycle()
        }
    }

    /** Whether the S Pen's side button (or a second stylus button) is held during [event]. */
    fun isStylusButtonHeld(event: MotionEvent): Boolean =
        samsungButtonEvent ||
            event.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY) != 0

    private fun handleTouch(event: MotionEvent): Boolean {
        val handler = inputHandler
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drawingPointerId = NO_POINTER
                ignoringGesture = false
                if (handler != null && document != null) {
                    if (handler.wantsGesture(event, 0)) {
                        startDrawing(event, 0, handler, cancelNavigation = false)
                        return true
                    }
                    if (handler.isPalm(event, 0)) {
                        ignoringGesture = true
                        return true
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (drawingPointerId != NO_POINTER) {
                    val drawingIndex = event.findPointerIndex(drawingPointerId)
                    val fingerDrawing = drawingIndex >= 0 && event.getToolType(drawingIndex) == MotionEvent.TOOL_TYPE_FINGER
                    if (!fingerDrawing || event.getToolType(event.actionIndex) != MotionEvent.TOOL_TYPE_FINGER) return true
                    // A second finger means the user wants to scroll or zoom, not draw: drop the
                    // stroke and replay the touch to the navigation detectors.
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    handler?.onGestureEvent(cancel, drawingPointerId)
                    cancel.recycle()
                    drawingPointerId = NO_POINTER
                    val down = MotionEvent.obtain(
                        event.downTime, event.eventTime, MotionEvent.ACTION_DOWN,
                        event.getX(drawingIndex), event.getY(drawingIndex), event.metaState,
                    )
                    scaleDetector.onTouchEvent(down)
                    gestureDetector.onTouchEvent(down)
                    down.recycle()
                    scaleDetector.onTouchEvent(event)
                    gestureDetector.onTouchEvent(event)
                    return true
                }
                val index = event.actionIndex
                // A pen landing while a finger (often the palm) is already down takes over.
                if (handler != null && document != null && handler.wantsGesture(event, index)) {
                    startDrawing(event, index, handler, cancelNavigation = !ignoringGesture)
                    return true
                }
                if (ignoringGesture) return true
            }
            else -> {
                if (drawingPointerId != NO_POINTER) {
                    handler?.onGestureEvent(event, drawingPointerId)
                    val ended = event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_CANCEL ||
                        (event.actionMasked == MotionEvent.ACTION_POINTER_UP &&
                            event.getPointerId(event.actionIndex) == drawingPointerId)
                    if (ended) {
                        drawingPointerId = NO_POINTER
                        // Fingers still resting on the screen shouldn't start scrolling.
                        ignoringGesture = event.actionMasked == MotionEvent.ACTION_POINTER_UP
                    }
                    return true
                }
                if (ignoringGesture) {
                    if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        ignoringGesture = false
                    }
                    return true
                }
            }
        }
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    /** Mouse wheel and touchpad scrolling; with Ctrl held, zooming. */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) &&
            event.actionMasked == MotionEvent.ACTION_SCROLL && pageTops.isNotEmpty()
        ) {
            val vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            zoomAnimator?.cancel()
            scroller.forceFinished(true)
            if (event.metaState and KeyEvent.META_CTRL_ON != 0) {
                val newZoom = (zoom * WHEEL_ZOOM_STEP.pow(vertical)).coerceIn(MIN_ZOOM, MAX_ZOOM)
                zoomAround(newZoom, event.x, event.y, event.x, event.y)
            } else {
                offsetY -= vertical * wheelStep
                offsetX += horizontal * wheelStep
                clampOffsets()
                onViewportChanged()
            }
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        inputHandler?.onHover(event)
        return super.onHoverEvent(event)
    }

    private fun startDrawing(event: MotionEvent, pointerIndex: Int, handler: InputHandler, cancelNavigation: Boolean) {
        if (cancelNavigation) {
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            scaleDetector.onTouchEvent(cancel)
            gestureDetector.onTouchEvent(cancel)
            cancel.recycle()
        }
        zoomAnimator?.cancel()
        scroller.forceFinished(true)
        drawingPointerId = event.getPointerId(pointerIndex)
        handler.onGestureEvent(event, drawingPointerId)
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

        val first = rowStarts[pageIndexAt(offsetY / zoom)]
        val last = pageIndexAt((offsetY + height) / zoom)
        for (i in first..last) {
            pageRectOnScreen(i, pageRect)
            val cached = pageCache.get(i)
            if (cached != null) {
                canvas.drawBitmap(cached.bitmap, null, pageRect, pagePaint)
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

        inputHandler?.drawOverlay(canvas)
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

    private fun rotatedWidth(index: Int): Float {
        val document = document ?: return 1f
        return if (pageRotation % 180 == 0) document.pageWidth(index) else document.pageHeight(index)
    }

    private fun rotatedHeight(index: Int): Float {
        val document = document ?: return 1f
        return if (pageRotation % 180 == 0) document.pageHeight(index) else document.pageWidth(index)
    }

    private fun effectiveSpread(): SpreadMode {
        if (spreadMode != SpreadMode.AUTO) return spreadMode
        val tablet = resources.configuration.smallestScreenWidthDp >= TABLET_MIN_WIDTH_DP
        return if (tablet && width > height) SpreadMode.DOUBLE else SpreadMode.SINGLE
    }

    private fun computeLayout() {
        val document = document ?: return
        layoutWidth = width
        val count = document.pageCount
        pageLefts = FloatArray(count)
        pageTops = FloatArray(count)
        pageWidths = FloatArray(count)
        pageHeights = FloatArray(count)
        pageScales = FloatArray(count)
        rowStarts = IntArray(count)
        val spread = effectiveSpread()
        layoutSpread = spread
        // Two pages share a row with a gap on each side and between them.
        val slotWidth = if (spread == SpreadMode.SINGLE) layoutWidth.toFloat() else (layoutWidth - 3 * pageGap) / 2f
        var y = pageGap
        var start = 0
        while (start < count) {
            val perRow = when {
                spread == SpreadMode.SINGLE -> 1
                spread == SpreadMode.DOUBLE_COVER && start == 0 -> 1
                else -> 2
            }
            val inRow = min(perRow, count - start)
            var rowHeight = 0f
            for (k in 0 until inRow) {
                val i = start + k
                val scale = slotWidth / rotatedWidth(i)
                pageScales[i] = scale
                pageWidths[i] = slotWidth
                pageHeights[i] = rotatedHeight(i) * scale
                pageTops[i] = y
                rowStarts[i] = start
                pageLefts[i] = when {
                    spread == SpreadMode.SINGLE -> 0f
                    inRow == 1 -> (layoutWidth - slotWidth) / 2f
                    else -> pageGap + k * (slotWidth + pageGap)
                }
                rowHeight = max(rowHeight, pageHeights[i])
            }
            y += rowHeight + pageGap
            start += inRow
        }
        contentHeight = y
        resetRenders()
    }

    /** Display space of page [index] to layout pixels (zoom 1, before scrolling). */
    private fun displayToLayout(index: Int): Affine {
        val document = document ?: return Affine.IDENTITY
        val scale = pageScales[index]
        return Affine.rotation(pageRotation, document.pageWidth(index), document.pageHeight(index))
            .then(Affine(scale, 0f, 0f, scale, pageLefts[index], pageTops[index]))
    }

    private fun layoutToScreen() = Affine(zoom, 0f, 0f, zoom, -offsetX, -offsetY)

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
            // In a row of two, the page under the middle of the screen, or the left one.
            val last = pageIndexAt((offsetY + height / 2f) / zoom)
            val centerX = (offsetX + width / 2f) / zoom
            var middle = rowStarts[last]
            for (i in rowStarts[last]..last) if (centerX >= pageLefts[i]) middle = i
            middle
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
        val left = pageLefts[index] * zoom - offsetX
        out.set(left, top, left + pageWidths[index] * zoom, top + pageHeights[index] * zoom)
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
        val required = requiredVersions[index] ?: 0
        val cached = pageCache.get(index)
        if (index in failedRenders || (cached != null && cached.version >= required) || !pendingRenders.add(index)) return

        // Cap the bitmap size so very long pages don't exhaust memory or exceed texture limits.
        val pageWidth = pageWidths[index]
        val pageHeight = pageHeights[index]
        var scale = 1f
        if (pageWidth * pageHeight > MAX_PAGE_PIXELS) scale = sqrt(MAX_PAGE_PIXELS / (pageWidth * pageHeight))
        if (pageHeight * scale > MAX_BITMAP_SIDE) scale = MAX_BITMAP_SIDE / pageHeight
        val bitmapWidth = max(1, (pageWidth * scale).roundToInt())
        val bitmapHeight = max(1, (pageHeight * scale).roundToInt())
        val transform = Affine.rotation(pageRotation, document.pageWidth(index), document.pageHeight(index))
            .then(Affine.scale(pageScales[index] * bitmapWidth / pageWidth, pageScales[index] * bitmapHeight / pageHeight))

        val epoch = renderEpoch
        val version = contentVersion
        document.execute {
            val skipped = epoch != renderEpoch || index < wantedFirst || index > wantedLast
            val bitmap = if (skipped) {
                null
            } else {
                renderBitmap(document, bitmapWidth, bitmapHeight, listOf(RenderRequest(index, transform, 0, 0, bitmapWidth, bitmapHeight)))
            }
            mainHandler.post { onPageRendered(epoch, index, version, bitmap, skipped) }
        }
    }

    private fun onPageRendered(epoch: Int, index: Int, version: Int, bitmap: Bitmap?, skipped: Boolean) {
        if (epoch != renderEpoch) return
        pendingRenders.remove(index)
        when {
            bitmap != null -> {
                pageCache.put(index, PageBitmap(bitmap, version))
                invalidate()
                inputHandler?.onPageRendered(index)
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
            detailForced = false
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
        if (!detailForced && current != null && current.epoch == renderEpoch && current.zoom == zoom &&
            current.offsetX == offsetX && current.offsetY == offsetY
        ) {
            return
        }
        detailForced = false

        val seq = ++detailSeq
        val epoch = renderEpoch
        val version = contentVersion
        val viewWidth = width
        val viewHeight = height
        val detailZoom = zoom
        val detailOffsetX = offsetX
        val detailOffsetY = offsetY
        val requests = ArrayList<RenderRequest>()
        val pages = HashSet<Int>()
        for (i in rowStarts[pageIndexAt(offsetY / zoom)]..pageIndexAt((offsetY + height) / zoom)) {
            pageRectOnScreen(i, pageRect)
            if (pageRect.bottom <= 0f || pageRect.top >= viewHeight) continue
            pages.add(i)
            requests.add(
                RenderRequest(
                    i, displayToScreen(i),
                    max(0, floor(pageRect.left).toInt()), max(0, floor(pageRect.top).toInt()),
                    min(viewWidth, ceil(pageRect.right).toInt()), min(viewHeight, ceil(pageRect.bottom).toInt()),
                ),
            )
        }

        document.execute {
            if (seq != detailSeq) return@execute
            val bitmap = renderBitmap(document, viewWidth, viewHeight, requests) ?: return@execute
            mainHandler.post {
                if (seq == detailSeq && epoch == renderEpoch) {
                    detail = Detail(bitmap, detailZoom, detailOffsetX, detailOffsetY, epoch, version, pages)
                    invalidate()
                    for (page in pages) inputHandler?.onPageRendered(page)
                }
            }
        }
    }

    companion object {
        private const val NO_POINTER = -1

        // Samsung's MotionEvent actions for an S Pen touching the screen with its button held.
        private const val SPEN_ACTION_DOWN = 211
        private const val SPEN_ACTION_UP = 212
        private const val SPEN_ACTION_MOVE = 213
        private const val SPEN_ACTION_CANCEL = 214
        private const val PAGE_GAP_DP = 8f
        private const val MIN_ZOOM = 1f
        private const val MAX_ZOOM = 6f
        private const val DOUBLE_TAP_ZOOM = 2.5f
        private const val ZOOM_ANIMATION_MS = 220L
        private const val DETAIL_DELAY_MS = 120L
        private const val PREFETCH_PAGES = 1
        private const val TABLET_MIN_WIDTH_DP = 600
        private const val WHEEL_STEP_DP = 64f
        private const val WHEEL_ZOOM_STEP = 1.15f
        private const val KEY_SCROLL_MS = 250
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

        /** Runs on the render thread. */
        private fun renderBitmap(document: PdfDocument, width: Int, height: Int, requests: List<RenderRequest>): Bitmap? = try {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { document.render(it, requests) }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }
}
