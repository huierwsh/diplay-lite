package com.shilapi.diplay.lite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

object IconPainter {

    private inline fun paint(
        context: Context,
        sizeDp: Int,
        color: Int,
        draw: (Canvas, Paint, Float) -> Unit,
    ): Drawable {
        val density = context.resources.displayMetrics.density
        val size = (sizeDp * density + 0.5f).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val stroke = (size * 0.10f).coerceAtLeast(1f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.strokeWidth = stroke
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        draw(canvas, p, size.toFloat())
        return BitmapDrawable(context.resources, bitmap)
    }

    fun gear(context: Context, sizeDp: Int, color: Int): Drawable =
        paint(context, sizeDp, color) { canvas, p, size ->
            val c = size / 2f
            val rBody = c * 0.60f
            val rOuter = c * 0.88f
            val rHole = c * 0.26f
            p.style = Paint.Style.FILL
            p.strokeCap = Paint.Cap.BUTT

            for (i in 0 until 8) {
                canvas.save()
                canvas.rotate(i * 45f + 22.5f, c, c)
                canvas.drawRect(c - rBody * 0.30f, c - rOuter, c + rBody * 0.30f, c - rBody * 0.60f, p)
                canvas.restore()
            }
            canvas.drawCircle(c, c, rBody, p)

            val eraser = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)
            }
            canvas.drawCircle(c, c, rHole, eraser)
        }

    fun back(context: Context, sizeDp: Int, color: Int): Drawable =
        paint(context, sizeDp, color) { canvas, p, size ->
            val c = size / 2f
            val r = c * 0.52f
            val path = Path()
            path.moveTo(c + r * 0.55f, c - r)
            path.lineTo(c - r, c)
            path.lineTo(c + r * 0.55f, c + r)
            canvas.drawPath(path, p)
        }

    fun arrows(context: Context, sizeDp: Int, color: Int): Drawable =
        paint(context, sizeDp, color) { canvas, p, size ->
            val c = size / 2f
            val r = c * 0.55f
            val y = c
            canvas.drawLine(c - r, y, c + r, y, p)
            val head = r * 0.42f
            val left = Path()
            left.moveTo(c - r + head, y - head)
            left.lineTo(c - r, y)
            left.lineTo(c - r + head, y + head)
            canvas.drawPath(left, p)
            val right = Path()
            right.moveTo(c + r - head, y - head)
            right.lineTo(c + r, y)
            right.lineTo(c + r - head, y + head)
            canvas.drawPath(right, p)
        }

    fun upRight(context: Context, sizeDp: Int, color: Int): Drawable =
        paint(context, sizeDp, color) { canvas, p, size ->
            val c = size / 2f
            val r = c * 0.5f
            canvas.drawLine(c - r, c + r, c + r * 0.6f, c - r * 0.6f, p)
            val path = Path()
            path.moveTo(c + r * 0.05f, c - r)
            path.lineTo(c + r, c - r)
            path.lineTo(c + r, c - r * 0.05f)
            canvas.drawPath(path, p)
        }

    fun bluetooth(context: Context, sizeDp: Int, color: Int): Drawable =
        paint(context, sizeDp, color) { canvas, p, size ->
            val c = size / 2f
            val r = c * 0.62f
            canvas.drawLine(c, c - r, c, c + r, p)
            val right = Path()
            right.moveTo(c, c - r)
            right.lineTo(c + r * 0.6f, c - r * 0.25f)
            right.lineTo(c - r * 0.6f, c + r * 0.25f)
            right.lineTo(c, c + r)
            canvas.drawPath(right, p)
            val left = Path()
            left.moveTo(c, c + r)
            left.lineTo(c - r * 0.6f, c + r * 0.25f)
            left.lineTo(c + r * 0.6f, c - r * 0.25f)
            canvas.drawPath(left, p)
        }
}
