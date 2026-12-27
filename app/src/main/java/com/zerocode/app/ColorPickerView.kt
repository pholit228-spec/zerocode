package com.zerocode.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Native HSV color picker with a rounded 2D Saturation/Value palette
 * and a rainbow Hue bar underneath.
 */
class ColorPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var hue = 252f
    private var sat = 0.56f
    private var value = 0.78f

    var onColorChanged: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val svRect = RectF()
    private val hueRect = RectF()
    private val svPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val huePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
        color = Color.WHITE
    }
    private val indicatorShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.2f * density
        color = Color.argb(120, 0, 0, 0)
    }

    private var dragMode = 0 // 0=none, 1=sv, 2=hue

    fun setColor(color: Int) {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hue = hsv[0].coerceIn(0f, 360f)
        sat = hsv[1].coerceIn(0f, 1f)
        value = hsv[2].coerceIn(0f, 1f)
        rebuildSvShader()
        invalidate()
    }

    fun getColor(): Int = Color.HSVToColor(floatArrayOf(hue, sat, value))

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (280 * density).toInt()
        val w = resolveSize(desiredW, widthMeasureSpec)
        val h = (232 * density).toInt()
        setMeasuredDimension(w, resolveSize(h, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pad = 8f * density
        val hueH = 26f * density
        val gap = 14f * density
        svRect.set(pad, pad, w - pad, (h - pad - hueH - gap).coerceAtLeast(pad + 60f))
        hueRect.set(pad, svRect.bottom + gap, w - pad, svRect.bottom + gap + hueH)

        val rainbow = intArrayOf(
            Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED,
        )
        huePaint.shader = LinearGradient(
            hueRect.left, 0f, hueRect.right, 0f,
            rainbow, null, Shader.TileMode.CLAMP,
        )
        rebuildSvShader()
    }

    private fun rebuildSvShader() {
        if (svRect.width() <= 0f || svRect.height() <= 0f) return
        val pureHue = Color.HSVToColor(floatArrayOf(hue, 1f, 1f))
        val satShader = LinearGradient(
            svRect.left, 0f, svRect.right, 0f,
            Color.WHITE, pureHue, Shader.TileMode.CLAMP,
        )
        val valShader = LinearGradient(
            0f, svRect.top, 0f, svRect.bottom,
            Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP,
        )
        svPaint.shader = ComposeShader(satShader, valShader, PorterDuff.Mode.SRC_OVER)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val svRadius = 16f * density
        val hueRadius = hueRect.height() / 2f

        canvas.drawRoundRect(svRect, svRadius, svRadius, svPaint)
        canvas.drawRoundRect(hueRect, hueRadius, hueRadius, huePaint)

        // SV thumb
        val sx = svRect.left + sat * svRect.width()
        val sy = svRect.top + (1f - value) * svRect.height()
        val rThumb = 10f * density
        canvas.drawCircle(sx, sy, rThumb, indicatorShadow)
        canvas.drawCircle(sx, sy, rThumb, indicatorPaint)

        // Hue thumb
        val hx = hueRect.left + (hue / 360f) * hueRect.width()
        val hy = hueRect.centerY()
        val hThumb = 11f * density
        canvas.drawCircle(hx, hy, hThumb, indicatorShadow)
        canvas.drawCircle(hx, hy, hThumb, indicatorPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragMode = when {
                    svRect.contains(event.x, event.y) -> 1
                    hueRect.contains(event.x, event.y) || event.y >= svRect.bottom -> 2
                    else -> 1
                }
                updateFromTouch(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode != 0) {
                    updateFromTouch(event.x, event.y)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(x: Float, y: Float) {
        if (dragMode == 1) {
            sat = ((x - svRect.left) / svRect.width()).coerceIn(0f, 1f)
            value = (1f - (y - svRect.top) / svRect.height()).coerceIn(0f, 1f)
        } else if (dragMode == 2) {
            hue = (((x - hueRect.left) / hueRect.width()).coerceIn(0f, 1f)) * 360f
            rebuildSvShader()
        }
        onColorChanged?.invoke(getColor())
        invalidate()
    }
}
