package com.zerocode.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Lightweight native Material 3 Expressive / Material You morphing polygon shape view.
 * Renders smooth rounded polygons (Squircle, Clover, Scallop/Cookie, Hexagon) without extra dependencies.
 */
class MaterialShapeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    enum class ShapeKind(val lobes: Int, val depth: Float, val phase: Float) {
        SQUIRCLE(4, 0.06f, 0.7854f),
        HEXAGON(6, 0.055f, 0f),
        CLOVER(4, 0.16f, 0f),
        SCALLOP(10, 0.095f, 0f),
        COOKIE(8, 0.12f, 0.3927f),
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E8DEFF")
    }
    private val path = Path()

    private var curLobes = ShapeKind.SCALLOP.lobes.toFloat()
    private var curDepth = ShapeKind.SCALLOP.depth
    private var curPhase = ShapeKind.SCALLOP.phase
    private var rotDeg = 0f
    private var morphAnimator: ValueAnimator? = null
    private var spinAnimator: ValueAnimator? = null

    fun setShapeColor(color: Int) {
        paint.color = color
        invalidate()
    }

    fun setShapeImmediate(kind: ShapeKind) {
        morphAnimator?.cancel()
        curLobes = kind.lobes.toFloat()
        curDepth = kind.depth
        curPhase = kind.phase
        invalidate()
    }

    fun morphTo(kind: ShapeKind, durationMs: Long = 520L) {
        morphAnimator?.cancel()
        val fromLobes = curLobes
        val fromDepth = curDepth
        val fromPhase = curPhase
        val toLobes = kind.lobes.toFloat()
        val toDepth = kind.depth
        val toPhase = kind.phase
        morphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { va ->
                val t = va.animatedValue as Float
                curLobes = fromLobes + (toLobes - fromLobes) * t
                curDepth = fromDepth + (toDepth - fromDepth) * t
                curPhase = fromPhase + (toPhase - fromPhase) * t
                invalidate()
            }
            start()
        }
    }

    fun setGentleSpin(enabled: Boolean) {
        if (enabled) {
            if (spinAnimator?.isRunning == true) return
            spinAnimator = ValueAnimator.ofFloat(rotDeg, rotDeg + 360f).apply {
                duration = 16000L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.RESTART
                addUpdateListener { va ->
                    rotDeg = (va.animatedValue as Float) % 360f
                    invalidate()
                }
                start()
            }
        } else {
            spinAnimator?.cancel()
            spinAnimator = null
        }
    }

    override fun onDetachedFromWindow() {
        morphAnimator?.cancel()
        spinAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val baseR = min(width, height) * 0.44f
        if (baseR <= 0f) return

        val steps = 96
        path.reset()
        for (i in 0..steps) {
            val theta = (2.0 * PI * i) / steps
            val wave = cos(theta * curLobes + curPhase).toFloat()
            val r = baseR * (1f + curDepth * wave)
            val x = cx + (r * cos(theta)).toFloat()
            val y = cy + (r * sin(theta)).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()

        canvas.save()
        canvas.rotate(rotDeg, cx, cy)
        canvas.drawPath(path, paint)
        canvas.restore()
    }
}
