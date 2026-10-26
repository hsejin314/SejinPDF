package com.sejin.pdfviewer.annot

import android.content.Context

enum class AnnotationTool(val defaultColor: Int, val defaultWidth: Float, val hasWidth: Boolean) {
    PEN(0xFF1565C0.toInt(), 2f, true),
    HIGHLIGHTER(0x80FFEB3B.toInt(), 14f, true),
    ERASER(0, 0f, false),
    HIGHLIGHT(0xFFFFEB3B.toInt(), 0f, false),
    UNDERLINE(0xFFE53935.toInt(), 0f, false),
    STRIKEOUT(0xFFE53935.toInt(), 0f, false),
    RECTANGLE(0xFFE53935.toInt(), 2f, true),
    ELLIPSE(0xFFE53935.toInt(), 2f, true),
    LINE(0xFF212121.toInt(), 2f, true),
    ARROW(0xFFE53935.toInt(), 2f, true),
    NOTE(0xFFFFC107.toInt(), 0f, false),
    ;

    val hasColor: Boolean get() = this != ERASER

    /** Whether the color keeps its own transparency (the highlighter pen is see-through). */
    val translucent: Boolean get() = this == HIGHLIGHTER
}

/** The chosen tool and each tool's color and width, remembered across launches. */
class AnnotationSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("annotation_settings", Context.MODE_PRIVATE)

    var tool: AnnotationTool
        get() = prefs.getString(KEY_TOOL, null)
            ?.let { name -> AnnotationTool.entries.firstOrNull { it.name == name } }
            ?: AnnotationTool.PEN
        set(value) = prefs.edit().putString(KEY_TOOL, value.name).apply()

    /** Draw with a finger while the annotation toolbar is open (for phones without an S Pen). */
    var fingerDraws: Boolean
        get() = prefs.getBoolean(KEY_FINGER_DRAWS, false)
        set(value) = prefs.edit().putBoolean(KEY_FINGER_DRAWS, value).apply()

    /** Let the S Pen draw even while the annotation toolbar is closed. */
    var penAlwaysDraws: Boolean
        get() = prefs.getBoolean(KEY_PEN_ALWAYS_DRAWS, true)
        set(value) = prefs.edit().putBoolean(KEY_PEN_ALWAYS_DRAWS, value).apply()

    fun color(tool: AnnotationTool): Int = prefs.getInt(KEY_COLOR + tool.name, tool.defaultColor)

    fun setColor(tool: AnnotationTool, color: Int) {
        prefs.edit().putInt(KEY_COLOR + tool.name, color).apply()
    }

    fun width(tool: AnnotationTool): Float = prefs.getFloat(KEY_WIDTH + tool.name, tool.defaultWidth)

    fun setWidth(tool: AnnotationTool, width: Float) {
        prefs.edit().putFloat(KEY_WIDTH + tool.name, width).apply()
    }

    companion object {
        private const val KEY_TOOL = "tool"
        private const val KEY_FINGER_DRAWS = "finger_draws"
        private const val KEY_PEN_ALWAYS_DRAWS = "pen_always_draws"
        private const val KEY_COLOR = "color_"
        private const val KEY_WIDTH = "width_"

        /** Colors offered in the style picker, without transparency. */
        val PALETTE = intArrayOf(
            0xFF212121.toInt(), 0xFF1565C0.toInt(), 0xFFE53935.toInt(), 0xFF43A047.toInt(),
            0xFFFFEB3B.toInt(), 0xFFFB8C00.toInt(), 0xFF8E24AA.toInt(), 0xFF00ACC1.toInt(),
        )
    }
}

/** One undoable change: annotations [indices] on [page] were added, or hidden by the eraser. */
class AnnotationEdit(val page: Int, val indices: List<Int>, val added: Boolean)

/** Undo history and the annotations hidden by the user, for one open document. */
class AnnotationState {
    private val undo = ArrayDeque<AnnotationEdit>()
    private val redo = ArrayDeque<AnnotationEdit>()

    /**
     * Annotations hidden by erasing or undoing, by page. They stay in the file as hidden until
     * the document closes, so undo keeps working across autosaves, and are removed then.
     */
    val hidden = HashMap<Int, MutableSet<Int>>()

    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()

    fun record(edit: AnnotationEdit) {
        undo.addLast(edit)
        if (undo.size > MAX_HISTORY) undo.removeFirst()
        redo.clear()
    }

    fun popUndo(): AnnotationEdit? = undo.removeLastOrNull()?.also { redo.addLast(it) }

    fun popRedo(): AnnotationEdit? = redo.removeLastOrNull()?.also { undo.addLast(it) }

    fun markHidden(page: Int, indices: Collection<Int>, hidden: Boolean) {
        val set = this.hidden.getOrPut(page) { HashSet() }
        if (hidden) set.addAll(indices) else set.removeAll(indices.toSet())
        if (set.isEmpty()) this.hidden.remove(page)
    }

    private companion object {
        const val MAX_HISTORY = 200
    }
}
