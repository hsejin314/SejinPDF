package com.sejin.pdfviewer.annot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import com.sejin.pdfviewer.pdf.PageText
import com.sejin.pdfviewer.pdf.PdfAnnotation
import com.sejin.pdfviewer.pdf.PdfDocument
import com.sejin.pdfviewer.pdf.PdfDocumentView
import com.sejin.pdfviewer.pdf.PdfiumNative
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Turns pen (and, if enabled, finger) input on a [PdfDocumentView] into PDF annotations.
 *
 * The S Pen draws with the current tool while fingers keep scrolling and zooming. Touches that
 * look like a resting palm (a large contact, or any finger while the pen hovers nearby) are
 * ignored. Holding the S Pen button, or using a pen's eraser end, erases.
 */
class AnnotationController(
    private val view: PdfDocumentView,
    private val settings: AnnotationSettings,
    private val listener: Listener,
) : PdfDocumentView.InputHandler {

    interface Listener {
        /** [document]'s annotations changed and should be saved. */
        fun onEdited(document: PdfDocument)

        fun onHistoryChanged()

        /** The user tapped with the note tool; ask for the note's text, then call [addNote]. */
        fun onNoteRequested(page: Int, x: Float, y: Float)

        /** The user tapped an existing note. */
        fun onNoteTapped(page: Int, annotation: Int, text: String)

        fun onImagePlaced()
    }

    /** Whether the annotation toolbar is open, which lets the finger draw if enabled. */
    var annotating = false

    var tool: AnnotationTool = settings.tool
        set(value) {
            field = value
            settings.tool = value
        }

    /** An image waiting to be placed with the next tap. */
    var pendingImage: Bitmap? = null
        private set

    val canUndo: Boolean get() = state?.canUndo == true
    val canRedo: Boolean get() = state?.canRedo == true

    private var document: PdfDocument? = null
    private var state: AnnotationState? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = view.resources.displayMetrics.density
    private val palmTouchMajor = PALM_TOUCH_MAJOR_MM * view.resources.displayMetrics.xdpi / 25.4f
    private var penNearUntil = 0L

    private val annotations = HashMap<Int, List<PdfAnnotation>>()
    private val loadingAnnotations = HashSet<Int>()
    private val texts = HashMap<Int, PageText>()

    private var gesture: Gesture? = null

    /** Committed edits drawn on top until the page's new rendering shows them. */
    private class Preview(val page: Int, val draw: (Canvas) -> Unit) {
        var version = Int.MAX_VALUE
    }

    private val previews = ArrayList<Preview>()

    private val matrix = Matrix()
    private val point = PointF()
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eraserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.GRAY
    }

    /** Switches to another document and its undo history. */
    fun attach(document: PdfDocument?, state: AnnotationState?) {
        this.document = document
        this.state = state
        annotations.clear()
        loadingAnnotations.clear()
        texts.clear()
        gesture = null
        previews.clear()
        pendingImage = null
        listener.onHistoryChanged()
    }

    fun beginImagePlacement(image: Bitmap) {
        pendingImage = image
    }

    fun cancelImagePlacement() {
        pendingImage = null
    }

    fun undo() {
        val edit = state?.popUndo() ?: return
        apply(edit, hide = edit.added)
    }

    fun redo() {
        val edit = state?.popRedo() ?: return
        apply(edit, hide = !edit.added)
    }

    /** Adds a sticky note at display point (x, y) of [page]. */
    fun addNote(page: Int, x: Float, y: Float, text: String) {
        val color = settings.color(AnnotationTool.NOTE)
        commit(page, null) { it.addNote(page, x, y, text, color) }
    }

    fun updateNote(page: Int, annotation: Int, text: String) {
        val document = document ?: return
        document.execute {
            if (document.setNoteText(page, annotation, text)) {
                mainHandler.post { listener.onEdited(document) }
            }
        }
    }

    /** Deletes a note the same way the eraser does, so it can be undone. */
    fun deleteNote(page: Int, annotation: Int) {
        val state = state ?: return
        hide(page, listOf(annotation))
        state.record(AnnotationEdit(page, listOf(annotation), added = false))
        listener.onHistoryChanged()
    }

    override fun wantsGesture(event: MotionEvent, pointerIndex: Int): Boolean {
        if (document == null || state == null) return false
        return when (event.getToolType(pointerIndex)) {
            MotionEvent.TOOL_TYPE_STYLUS, MotionEvent.TOOL_TYPE_ERASER -> annotating || settings.penAlwaysDraws
            MotionEvent.TOOL_TYPE_FINGER -> annotating && settings.fingerDraws
            else -> false
        }
    }

    override fun isPalm(event: MotionEvent, pointerIndex: Int): Boolean {
        if (event.getToolType(pointerIndex) != MotionEvent.TOOL_TYPE_FINGER) return false
        if (SystemClock.uptimeMillis() < penNearUntil) return true
        return event.getTouchMajor(pointerIndex) > palmTouchMajor
    }

    override fun onHover(event: MotionEvent) {
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS && event.getToolType(0) != MotionEvent.TOOL_TYPE_ERASER) return
        val grace = if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) PEN_LEFT_GRACE_MS else PEN_HOVER_GRACE_MS
        penNearUntil = SystemClock.uptimeMillis() + grace
    }

    override fun onGestureEvent(event: MotionEvent, pointerId: Int) {
        val index = event.findPointerIndex(pointerId)
        if (index < 0) return
        val action = event.actionMasked
        val isPointer = action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP
        if (isPointer && event.actionIndex != index) return
        if (event.getToolType(index) == MotionEvent.TOOL_TYPE_STYLUS) penNearUntil = SystemClock.uptimeMillis() + PEN_HOVER_GRACE_MS

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                gesture = startGesture(event.getX(index), event.getY(index), erases(event, index))
            }
            MotionEvent.ACTION_MOVE -> {
                val x = event.getX(index)
                val y = event.getY(index)
                val erasing = erases(event, index)
                val current = gesture
                if (current != null && current.followsPenButton && current.isEraser != erasing) {
                    // The S Pen button was pressed or let go mid-stroke: finish what was drawn so
                    // far and carry on with the eraser, or back with the pen, from here.
                    current.moveTo(x, y)
                    current.finish(allowTap = false)
                    gesture = startGesture(x, y, erasing)
                } else if (current == null) {
                    // The stroke started beside the page; begin once it reaches one.
                    gesture = startGesture(x, y, erasing)
                } else {
                    for (h in 0 until event.historySize) {
                        current.moveTo(event.getHistoricalX(index, h), event.getHistoricalY(index, h))
                    }
                    current.moveTo(x, y)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val gesture = gesture ?: return
                this.gesture = null
                gesture.moveTo(event.getX(index), event.getY(index))
                gesture.finish()
            }
            MotionEvent.ACTION_CANCEL -> gesture = null
        }
        view.invalidate()
    }

    /** Whether this touch erases: the eraser tool, a pen's eraser end, or the S Pen button held. */
    private fun erases(event: MotionEvent, index: Int): Boolean {
        val toolType = event.getToolType(index)
        val pen = toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER
        return tool == AnnotationTool.ERASER || toolType == MotionEvent.TOOL_TYPE_ERASER ||
            (pen && view.isStylusButtonHeld(event))
    }

    override fun onTap(x: Float, y: Float): Boolean {
        val page = view.pageAt(x, y)
        if (page < 0 || document == null) return false
        val display = view.screenToDisplay(page, x, y, point)
        val image = pendingImage
        if (image != null) {
            placeImage(page, display.x, display.y, image)
            return true
        }
        if (openNoteAt(page, display.x, display.y)) return true
        // Notes are placed with a tap, so a finger can add them without drawing being enabled.
        if (annotating && tool == AnnotationTool.NOTE) {
            listener.onNoteRequested(page, display.x, display.y)
            return true
        }
        return false
    }

    override fun drawOverlay(canvas: Canvas) {
        if (previews.isNotEmpty()) {
            val iterator = previews.iterator()
            while (iterator.hasNext()) {
                val preview = iterator.next()
                if (view.visibleContentVersion(preview.page) >= preview.version) {
                    iterator.remove()
                } else {
                    drawOnPage(canvas, preview.page, preview.draw)
                }
            }
        }
        gesture?.let { drawOnPage(canvas, it.page) { c -> it.draw(c) } }
    }

    override fun onPageRendered(index: Int) {
        if (index !in annotations) loadAnnotations(index)
    }

    private fun drawOnPage(canvas: Canvas, page: Int, draw: (Canvas) -> Unit) {
        val filter = if (view.nightMode) PdfDocumentView.NIGHT_MODE_FILTER else null
        strokePaint.colorFilter = filter
        fillPaint.colorFilter = filter
        canvas.save()
        canvas.concat(view.displayToScreen(page).toMatrix(matrix))
        draw(canvas)
        canvas.restore()
    }

    /** Screen pixels per display point on [page]. */
    private fun screenScale(page: Int): Float = view.displayToScreen(page).scale()

    private fun startGesture(x: Float, y: Float, erasing: Boolean): Gesture? {
        val page = view.pageAt(x, y)
        if (page < 0) return null
        val image = pendingImage
        val gesture = when {
            image != null -> ImageGesture(page, image)
            erasing -> EraserGesture(page)
            tool == AnnotationTool.PEN || tool == AnnotationTool.HIGHLIGHTER -> InkGesture(page, tool)
            tool == AnnotationTool.HIGHLIGHT || tool == AnnotationTool.UNDERLINE || tool == AnnotationTool.STRIKEOUT ->
                MarkupGesture(page, tool)
            tool == AnnotationTool.NOTE -> NoteGesture(page)
            else -> ShapeGesture(page, tool)
        }
        gesture.start(x, y)
        return gesture
    }

    private abstract inner class Gesture(val page: Int) {
        protected var startX = 0f
        protected var startY = 0f
        protected var lastX = 0f
        protected var lastY = 0f
        private var travel = 0f

        /** Whether the gesture barely moved, so it counts as a tap. */
        protected val isTap: Boolean get() = travel * screenScale(page) < TAP_SLOP_DP * density

        fun start(screenX: Float, screenY: Float) {
            toDisplay(screenX, screenY)
            startX = point.x
            startY = point.y
            lastX = startX
            lastY = startY
            onStart(startX, startY)
        }

        fun moveTo(screenX: Float, screenY: Float) {
            toDisplay(screenX, screenY)
            if (point.x == lastX && point.y == lastY) return
            travel += hypot(point.x - lastX, point.y - lastY)
            lastX = point.x
            lastY = point.y
            onMove(lastX, lastY)
        }

        /** Ends the gesture; with [allowTap], a tap on a note opens it whatever tool is active. */
        fun finish(allowTap: Boolean = true) {
            if (allowTap && isTap && handlesNoteTaps && openNoteAt(page, startX, startY)) return
            onFinish()
        }

        protected open val handlesNoteTaps: Boolean get() = true

        /** Whether holding or releasing the S Pen button mid-stroke switches to or from the eraser. */
        open val followsPenButton: Boolean get() = true

        open val isEraser: Boolean get() = false

        protected open fun onStart(x: Float, y: Float) {}

        protected open fun onMove(x: Float, y: Float) {}

        protected abstract fun onFinish()

        abstract fun draw(canvas: Canvas)

        private fun toDisplay(screenX: Float, screenY: Float) {
            view.screenToDisplay(page, screenX, screenY, point)
            point.x = point.x.coerceIn(0f, view.displayWidth(page))
            point.y = point.y.coerceIn(0f, view.displayHeight(page))
        }
    }

    private inner class InkGesture(page: Int, private val tool: AnnotationTool) : Gesture(page) {
        private val color = settings.color(tool)
        private val width = settings.width(tool)
        private val points = FloatList()

        override fun onStart(x: Float, y: Float) = points.add(x, y)

        override fun onMove(x: Float, y: Float) = points.add(x, y)

        override fun onFinish() {
            if (points.size == 2) {
                // A dot: give the stroke a tiny length so it gets drawn.
                points.add(points[0] + 0.1f, points[1] + 0.1f)
            }
            val stroke = points.toArray()
            val preview = Preview(page) { canvas -> drawInk(canvas, stroke, color, width) }
            commit(page, preview) { it.addInk(page, listOf(stroke), color, width) }
        }

        override fun draw(canvas: Canvas) = drawInk(canvas, points.toArray(), color, width)
    }

    private inner class ShapeGesture(page: Int, private val tool: AnnotationTool) : Gesture(page) {
        private val color = settings.color(tool)
        private val width = settings.width(tool)

        override fun onFinish() {
            if (hypot(lastX - startX, lastY - startY) < MIN_SHAPE_SIZE) return
            val x1 = startX
            val y1 = startY
            val x2 = lastX
            val y2 = lastY
            val preview = Preview(page) { canvas -> drawShape(canvas, x1, y1, x2, y2) }
            commit(page, preview) { document ->
                when (tool) {
                    AnnotationTool.RECTANGLE, AnnotationTool.ELLIPSE -> {
                        val rect = RectF(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2))
                        rect.inset(-width / 2, -width / 2)
                        document.addShape(page, tool == AnnotationTool.ELLIPSE, rect, color, width)
                    }
                    AnnotationTool.ARROW -> document.addInk(page, arrowStrokes(x1, y1, x2, y2), color, width)
                    else -> document.addInk(page, listOf(floatArrayOf(x1, y1, x2, y2)), color, width)
                }
            }
        }

        override fun draw(canvas: Canvas) = drawShape(canvas, startX, startY, lastX, lastY)

        private fun drawShape(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
            strokePaint.color = color
            strokePaint.strokeWidth = width
            when (tool) {
                AnnotationTool.RECTANGLE -> canvas.drawRect(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2), strokePaint)
                AnnotationTool.ELLIPSE -> canvas.drawOval(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2), strokePaint)
                AnnotationTool.ARROW -> for (stroke in arrowStrokes(x1, y1, x2, y2)) {
                    canvas.drawLine(stroke[0], stroke[1], stroke[2], stroke[3], strokePaint)
                }
                else -> canvas.drawLine(x1, y1, x2, y2, strokePaint)
            }
        }

        private fun arrowStrokes(x1: Float, y1: Float, x2: Float, y2: Float): List<FloatArray> {
            val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
            val head = max(ARROW_HEAD_MIN, width * 4f)
            fun wing(offset: Double) = floatArrayOf(
                x2, y2,
                x2 - head * cos(angle + offset).toFloat(),
                y2 - head * sin(angle + offset).toFloat(),
            )
            return listOf(floatArrayOf(x1, y1, x2, y2), wing(ARROW_HEAD_ANGLE), wing(-ARROW_HEAD_ANGLE))
        }
    }

    private inner class MarkupGesture(page: Int, private val tool: AnnotationTool) : Gesture(page) {
        private val color = settings.color(tool) or 0xFF000000.toInt()
        private var text: PageText? = null
        private var startChar = -1
        private var rects: List<RectF> = emptyList()

        override fun onStart(x: Float, y: Float) {
            val cached = texts[page]
            if (cached != null) {
                useText(cached)
                return
            }
            val document = document ?: return
            document.execute {
                val loaded = document.pageText(page)
                mainHandler.post {
                    if (document !== this@AnnotationController.document) return@post
                    texts[page] = loaded
                    if (gesture === this) {
                        useText(loaded)
                        view.invalidate()
                    }
                }
            }
        }

        private fun useText(loaded: PageText) {
            text = loaded
            // Start on text if the pen landed on or right beside it; otherwise mark a free area.
            startChar = if (loaded.isEmpty) -1 else loaded.charNear(startX, startY, NEAR_TEXT)
            update()
        }

        override fun onMove(x: Float, y: Float) = update()

        private fun update() {
            val text = text
            rects = if (text != null && startChar >= 0) {
                val endChar = text.charNear(lastX, lastY)
                if (endChar >= 0) text.lineRects(startChar, endChar) else emptyList()
            } else if (!isTap) {
                listOf(RectF(min(startX, lastX), min(startY, lastY), max(startX, lastX), max(startY, lastY)))
            } else {
                emptyList()
            }
        }

        override fun onFinish() {
            update()
            val rects = rects.filter { it.width() > 0.5f && it.height() > 0.5f }
            if (rects.isEmpty()) return
            val subtype = when (tool) {
                AnnotationTool.UNDERLINE -> PdfiumNative.ANNOT_UNDERLINE
                AnnotationTool.STRIKEOUT -> PdfiumNative.ANNOT_STRIKEOUT
                else -> PdfiumNative.ANNOT_HIGHLIGHT
            }
            val preview = Preview(page) { canvas -> drawMarkup(canvas, rects) }
            commit(page, preview) { it.addMarkup(page, subtype, rects, color) }
        }

        override fun draw(canvas: Canvas) = drawMarkup(canvas, rects)

        private fun drawMarkup(canvas: Canvas, rects: List<RectF>) {
            for (rect in rects) {
                when (tool) {
                    AnnotationTool.HIGHLIGHT -> {
                        fillPaint.color = (color and 0x00FFFFFF) or 0x66000000
                        canvas.drawRect(rect, fillPaint)
                    }
                    else -> {
                        strokePaint.color = color
                        strokePaint.strokeWidth = max(1f, rect.height() / 14f)
                        val y = if (tool == AnnotationTool.UNDERLINE) rect.bottom - rect.height() / 8f else rect.centerY()
                        canvas.drawLine(rect.left, y, rect.right, y, strokePaint)
                    }
                }
            }
        }
    }

    private inner class EraserGesture(page: Int) : Gesture(page) {
        private val radius get() = ERASER_RADIUS_DP * density / screenScale(page)
        private val path = FloatList()
        private var checked = 0
        private val erased = LinkedHashSet<Int>()

        override val handlesNoteTaps: Boolean get() = false

        override val isEraser: Boolean get() = true

        override fun onStart(x: Float, y: Float) {
            path.add(x, y)
            if (page !in annotations) loadAnnotations(page) { if (gesture === this) eraseAlongPath() }
            eraseAlongPath()
        }

        override fun onMove(x: Float, y: Float) {
            path.add(x, y)
            eraseAlongPath()
        }

        private fun eraseAlongPath() {
            val list = annotations[page] ?: return
            val hits = ArrayList<Int>()
            while (checked < path.size / 2) {
                val x = path[2 * checked]
                val y = path[2 * checked + 1]
                for (annotation in list) {
                    if (annotation.isHidden || !annotation.isErasable || annotation.index in erased) continue
                    if (annotation.hitTest(x, y, radius)) {
                        erased.add(annotation.index)
                        hits.add(annotation.index)
                    }
                }
                checked++
            }
            if (hits.isNotEmpty()) hide(page, hits)
        }

        override fun onFinish() {
            val state = state ?: return
            if (erased.isEmpty()) return
            state.record(AnnotationEdit(page, erased.toList(), added = false))
            listener.onHistoryChanged()
        }

        override fun draw(canvas: Canvas) {
            eraserPaint.strokeWidth = 1.5f / screenScale(page)
            canvas.drawCircle(lastX, lastY, radius, eraserPaint)
        }
    }

    private inner class NoteGesture(page: Int) : Gesture(page) {
        override val followsPenButton: Boolean get() = false

        override fun onFinish() {
            if (isTap) listener.onNoteRequested(page, startX, startY)
        }

        override fun draw(canvas: Canvas) {}
    }

    private inner class ImageGesture(page: Int, private val image: Bitmap) : Gesture(page) {
        override val handlesNoteTaps: Boolean get() = false

        override val followsPenButton: Boolean get() = false

        override fun onFinish() {
            if (isTap) placeImage(page, startX, startY, image)
        }

        override fun draw(canvas: Canvas) {}
    }

    /** Places [image] centered on display point (x, y), sized to a share of the page. */
    private fun placeImage(page: Int, x: Float, y: Float, image: Bitmap) {
        pendingImage = null
        val pageWidth = view.displayWidth(page)
        val pageHeight = view.displayHeight(page)
        var width = pageWidth * IMAGE_WIDTH_FRACTION
        var height = width * image.height / image.width
        if (height > pageHeight * IMAGE_MAX_HEIGHT_FRACTION) {
            height = pageHeight * IMAGE_MAX_HEIGHT_FRACTION
            width = height * image.width / image.height
        }
        val left = (x - width / 2).coerceIn(0f, max(0f, pageWidth - width))
        val top = (y - height / 2).coerceIn(0f, max(0f, pageHeight - height))
        val rect = RectF(left, top, left + width, top + height)
        val preview = Preview(page) { canvas -> canvas.drawBitmap(image, null, rect, fillPaint) }
        commit(page, preview) { it.addImage(page, rect, image) }
        listener.onImagePlaced()
    }

    private fun drawInk(canvas: Canvas, points: FloatArray, color: Int, width: Float) {
        if (points.size < 2) return
        strokePaint.color = color
        strokePaint.strokeWidth = width
        val path = Path()
        path.moveTo(points[0], points[1])
        var i = 2
        while (i + 1 < points.size) {
            path.lineTo(points[i], points[i + 1])
            i += 2
        }
        canvas.drawPath(path, strokePaint)
    }

    private fun openNoteAt(page: Int, x: Float, y: Float): Boolean {
        val list = annotations[page]
        if (list == null) {
            loadAnnotations(page)
            return false
        }
        val tolerance = NOTE_TOUCH_DP * density / screenScale(page)
        val note = list.lastOrNull { it.isNote && !it.isHidden && it.hitTest(x, y, tolerance) } ?: return false
        val document = document ?: return false
        document.execute {
            val text = document.noteText(page, note.index)
            mainHandler.post {
                if (document === this.document) listener.onNoteTapped(page, note.index, text)
            }
        }
        return true
    }

    /** Runs [work] (which adds one annotation and returns its index) and records it for undo. */
    private fun commit(page: Int, preview: Preview?, work: (PdfDocument) -> Int) {
        val document = document ?: return
        val state = state ?: return
        if (preview != null) previews.add(preview)
        document.execute {
            val index = work(document)
            mainHandler.post {
                if (index >= 0) listener.onEdited(document)
                if (document !== this.document) return@post
                if (index < 0) {
                    previews.remove(preview)
                    view.invalidate()
                    return@post
                }
                state.record(AnnotationEdit(page, listOf(index), added = true))
                val version = view.refreshPage(page)
                preview?.version = version
                loadAnnotations(page)
                listener.onHistoryChanged()
            }
        }
    }

    private fun hide(page: Int, indices: List<Int>) {
        val document = document ?: return
        val state = state ?: return
        state.markHidden(page, indices, hidden = true)
        document.execute {
            for (index in indices) document.setHidden(page, index, true)
            mainHandler.post {
                listener.onEdited(document)
                if (document !== this.document) return@post
                view.refreshPage(page)
                loadAnnotations(page)
            }
        }
    }

    private fun apply(edit: AnnotationEdit, hide: Boolean) {
        val document = document ?: return
        val state = state ?: return
        state.markHidden(edit.page, edit.indices, hide)
        document.execute {
            for (index in edit.indices) document.setHidden(edit.page, index, hide)
            mainHandler.post {
                listener.onEdited(document)
                if (document !== this.document) return@post
                view.refreshPage(edit.page)
                loadAnnotations(edit.page)
                listener.onHistoryChanged()
            }
        }
        listener.onHistoryChanged()
    }

    private fun loadAnnotations(page: Int, then: (() -> Unit)? = null) {
        val document = document ?: return
        if (!loadingAnnotations.add(page) && then == null) return
        document.execute {
            val list = document.annotations(page)
            mainHandler.post {
                if (document !== this.document) return@post
                loadingAnnotations.remove(page)
                annotations[page] = list
                then?.invoke()
            }
        }
    }

    /** A growable list of floats, for stroke points. */
    private class FloatList {
        private var values = FloatArray(64)
        var size = 0
            private set

        operator fun get(index: Int): Float = values[index]

        fun add(x: Float, y: Float) {
            if (size + 2 > values.size) values = values.copyOf(values.size * 2)
            values[size++] = x
            values[size++] = y
        }

        fun toArray(): FloatArray = values.copyOf(size)
    }

    private companion object {
        const val PALM_TOUCH_MAJOR_MM = 22f
        const val PEN_HOVER_GRACE_MS = 600L
        const val PEN_LEFT_GRACE_MS = 300L
        const val TAP_SLOP_DP = 6f
        const val ERASER_RADIUS_DP = 12f
        const val NOTE_TOUCH_DP = 16f
        const val NEAR_TEXT = 12f
        const val MIN_SHAPE_SIZE = 3f
        const val ARROW_HEAD_MIN = 10f
        const val ARROW_HEAD_ANGLE = 0.45
        const val IMAGE_WIDTH_FRACTION = 0.4f
        const val IMAGE_MAX_HEIGHT_FRACTION = 0.6f
    }
}
