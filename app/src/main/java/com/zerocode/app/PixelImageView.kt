package com.zerocode.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PaintFlagsDrawFilter
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/**
 * ImageView that preserves crisp nearest-neighbor pixel art without bilinear blurring.
 */
class PixelImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val noFilter = PaintFlagsDrawFilter(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG, 0)

    override fun setImageDrawable(drawable: Drawable?) {
        disableFiltering(drawable)
        super.setImageDrawable(drawable)
    }

    override fun onDraw(canvas: Canvas) {
        val prev = canvas.drawFilter
        canvas.drawFilter = noFilter
        super.onDraw(canvas)
        canvas.drawFilter = prev
    }

    private fun disableFiltering(d: Drawable?) {
        when (d) {
            is BitmapDrawable -> {
                d.isFilterBitmap = false
                d.setAntiAlias(false)
            }
            is AnimationDrawable -> {
                for (i in 0 until d.numberOfFrames) {
                    val frame = d.getFrame(i)
                    if (frame is BitmapDrawable) {
                        frame.isFilterBitmap = false
                        frame.setAntiAlias(false)
                    }
                }
            }
        }
    }
}
