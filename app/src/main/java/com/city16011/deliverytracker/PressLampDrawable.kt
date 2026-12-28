package com.city16011.deliverytracker

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * 原色漸層常駐；只有按鈕進入 pressed 狀態時才疊加由上往下擴散的檯燈光束。
 */
internal class PressLampDrawable(
    private val startColor: Int,
    private val endColor: Int,
    private val beamColor: Int,
    private val verticalBaseGradient: Boolean = false
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var pressed = false
    private var drawableAlpha = 255
    private var drawableColorFilter: android.graphics.ColorFilter? = null

    override fun draw(canvas: Canvas) {
        val rect = RectF(bounds)
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val radius = rect.height() / 2f

        paint.alpha = drawableAlpha
        paint.colorFilter = drawableColorFilter
        paint.shader = if (verticalBaseGradient) {
            LinearGradient(
                rect.centerX(), rect.top, rect.centerX(), rect.bottom,
                startColor, endColor, Shader.TileMode.CLAMP
            )
        } else {
            LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                startColor, endColor, Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null

        val save = canvas.save()
        val clip = Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(clip)

        drawBeamLayer(canvas, rect, 0.17f, 0.49f, 42)
        drawBeamLayer(canvas, rect, 0.11f, 0.38f, 58)
        drawBeamLayer(canvas, rect, 0.045f, 0.23f, 78)

        canvas.restoreToCount(save)
        paint.shader = null
    }

    private fun drawBeamLayer(
        canvas: Canvas,
        rect: RectF,
        topHalfWidth: Float,
        bottomHalfWidth: Float,
        peakAlpha: Int
    ) {
        val centerX = rect.centerX()
        val beam = Path().apply {
            moveTo(centerX - rect.width() * topHalfWidth, rect.top)
            lineTo(centerX + rect.width() * topHalfWidth, rect.top)
            lineTo(centerX + rect.width() * bottomHalfWidth, rect.bottom)
            lineTo(centerX - rect.width() * bottomHalfWidth, rect.bottom)
            close()
        }
        paint.alpha = drawableAlpha
        paint.colorFilter = drawableColorFilter
        paint.shader = LinearGradient(
            centerX, rect.top, centerX, rect.bottom,
            intArrayOf(
                withBeamAlpha(0),
                withBeamAlpha(peakAlpha),
                withBeamAlpha(peakAlpha / 3),
                withBeamAlpha(0)
            ),
            floatArrayOf(0f, 0.48f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(beam, paint)
        paint.shader = null
    }

    private fun withBeamAlpha(alpha: Int): Int = Color.argb(
        alpha * drawableAlpha / 255,
        Color.red(beamColor),
        Color.green(beamColor),
        Color.blue(beamColor)
    )

    override fun onStateChange(state: IntArray): Boolean {
        val nextPressed = state.contains(android.R.attr.state_pressed)
        if (pressed == nextPressed) return false
        pressed = nextPressed
        invalidateSelf()
        return true
    }

    override fun isStateful(): Boolean = true

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        drawableColorFilter = colorFilter
        invalidateSelf()
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}


/**
 * 常駐檯燈效果：保留按鈕原本的上下底色，只加上緣燈線與框內向下淡出的光束。
 */
internal class MetricActionLampDrawable(
    private val startColor: Int,
    private val endColor: Int,
    private val lampColor: Int,
    private val density: Float
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var drawableAlpha = 255
    private var drawableColorFilter: android.graphics.ColorFilter? = null

    override fun draw(canvas: Canvas) {
        val rect = RectF(bounds)
        if (rect.width() <= 0f || rect.height() <= 0f) return
        val radius = rect.height() / 2f

        paint.alpha = drawableAlpha
        paint.colorFilter = drawableColorFilter
        paint.shader = LinearGradient(
            rect.centerX(), rect.top, rect.centerX(), rect.bottom,
            startColor, endColor, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        val save = canvas.save()
        canvas.clipPath(Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        })

        paint.shader = LinearGradient(
            rect.centerX(), rect.top, rect.centerX(), rect.bottom,
            intArrayOf(
                Color.argb(105, Color.red(lampColor), Color.green(lampColor), Color.blue(lampColor)),
                Color.argb(48, Color.red(lampColor), Color.green(lampColor), Color.blue(lampColor)),
                Color.argb(0, Color.red(lampColor), Color.green(lampColor), Color.blue(lampColor))
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(rect, radius, radius, paint)

        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f * density
        paint.strokeCap = Paint.Cap.BUTT
        paint.color = lampColor
        paint.alpha = drawableAlpha
        canvas.drawLine(rect.left, rect.top + density, rect.right, rect.top + density, paint)
        paint.style = Paint.Style.FILL
        canvas.restoreToCount(save)
        paint.shader = null
    }

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        drawableColorFilter = colorFilter
        invalidateSelf()
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
