package com.sejin.pdfviewer.pdf

import android.graphics.Matrix

/** A 2D affine transform: x' = a·x + c·y + e, y' = b·x + d·y + f. */
class Affine(
    val a: Float,
    val b: Float,
    val c: Float,
    val d: Float,
    val e: Float,
    val f: Float,
) {
    fun mapX(x: Float, y: Float): Float = a * x + c * y + e

    fun mapY(x: Float, y: Float): Float = b * x + d * y + f

    /** The transform that applies this one and then [next]. */
    fun then(next: Affine): Affine = Affine(
        next.a * a + next.c * b,
        next.b * a + next.d * b,
        next.a * c + next.c * d,
        next.b * c + next.d * d,
        next.a * e + next.c * f + next.e,
        next.b * e + next.d * f + next.f,
    )

    fun inverted(): Affine {
        val det = a * d - b * c
        return Affine(d / det, -b / det, -c / det, a / det, (c * f - d * e) / det, (b * e - a * f) / det)
    }

    /** How much lengths grow under this transform (exact for rotations and uniform scales). */
    fun scale(): Float = kotlin.math.sqrt(kotlin.math.abs(a * d - b * c))

    fun toArray(): FloatArray = floatArrayOf(a, b, c, d, e, f)

    fun toMatrix(out: Matrix): Matrix {
        out.setValues(floatArrayOf(a, c, e, b, d, f, 0f, 0f, 1f))
        return out
    }

    companion object {
        val IDENTITY = Affine(1f, 0f, 0f, 1f, 0f, 0f)

        fun of(values: FloatArray) = Affine(values[0], values[1], values[2], values[3], values[4], values[5])

        fun scale(sx: Float, sy: Float) = Affine(sx, 0f, 0f, sy, 0f, 0f)

        fun translate(tx: Float, ty: Float) = Affine(1f, 0f, 0f, 1f, tx, ty)

        /**
         * Rotates a [width] x [height] area clockwise by [degrees] (a multiple of 90) so that the
         * result again starts at the origin.
         */
        fun rotation(degrees: Int, width: Float, height: Float): Affine = when (degrees) {
            90 -> Affine(0f, 1f, -1f, 0f, height, 0f)
            180 -> Affine(-1f, 0f, 0f, -1f, width, height)
            270 -> Affine(0f, -1f, 1f, 0f, 0f, width)
            else -> IDENTITY
        }
    }
}
