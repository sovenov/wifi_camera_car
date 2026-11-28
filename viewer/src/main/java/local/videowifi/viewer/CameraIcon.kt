package local.videowifi.viewer

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import kotlin.math.cos
import kotlin.math.sin

internal enum class Glyph { PHOTO, RECORD, STOP, FRAME_RATE, SETTINGS }

internal class CameraIcon(var glyph: Glyph) : Drawable() {
    var ink: Int = -1
    private val brush = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.7f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val camera = Path().apply {
        moveTo(3f, 7f)
        lineTo(7.6f, 7f)
        lineTo(9.3f, 4.5f)
        lineTo(14.7f, 4.5f)
        lineTo(16.4f, 7f)
        lineTo(21f, 7f)
        lineTo(21f, 19.5f)
        lineTo(3f, 19.5f)
        close()
    }
    private val gear = Path().apply {
        repeat(32) {
            val radius = if (it % 4 in 1..2) 9.6 else 7.7
            val angle = (it - 1.5) * Math.PI / 16
            val x = (12 + radius * cos(angle)).toFloat()
            val y = (12 + radius * sin(angle)).toFloat()
            if (it == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

    override fun draw(canvas: Canvas) {
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        brush.color = ink
        brush.style = Paint.Style.STROKE
        when (glyph) {
            Glyph.PHOTO -> {
                canvas.drawPath(camera, brush)
                canvas.drawCircle(12f, 13f, 3.1f, brush)
            }
            Glyph.RECORD, Glyph.STOP -> {
                canvas.drawCircle(12f, 12f, 8.5f, brush)
                brush.style = Paint.Style.FILL
                if (glyph == Glyph.STOP) canvas.drawRoundRect(8.6f, 8.6f, 15.4f, 15.4f, 1f, 1f, brush)
                else canvas.drawCircle(12f, 12f, 4.3f, brush)
            }
            Glyph.FRAME_RATE -> {
                canvas.drawRoundRect(3f, 5f, 21f, 19f, 2f, 2f, brush)
                canvas.drawLine(7.5f, 5f, 7.5f, 19f, brush)
                canvas.drawLine(16.5f, 5f, 16.5f, 19f, brush)
                canvas.drawLine(3f, 10f, 7.5f, 10f, brush)
                canvas.drawLine(3f, 14f, 7.5f, 14f, brush)
                canvas.drawLine(16.5f, 10f, 21f, 10f, brush)
                canvas.drawLine(16.5f, 14f, 21f, 14f, brush)
            }
            Glyph.SETTINGS -> {
                canvas.drawPath(gear, brush)
                canvas.drawCircle(12f, 12f, 3f, brush)
            }
        }
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) { brush.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { brush.colorFilter = colorFilter }
    @Deprecated("Drawable opacity is no longer used")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
