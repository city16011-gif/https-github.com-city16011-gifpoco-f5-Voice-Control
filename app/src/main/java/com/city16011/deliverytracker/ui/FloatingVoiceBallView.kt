package com.city16011.deliverytracker.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

class FloatingVoiceBallView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class VisualStyle {
        THREE_FLAME_BARS,
        THREE_GOLD_RINGS
    }

    var visualStyle: VisualStyle = VisualStyle.THREE_FLAME_BARS
        set(value) {
            field = value
            invalidate()
        }

    var onVoiceVisualStateChanged: ((isListeningVisual: Boolean) -> Unit)? = null
    var onSingleTapConfirmed: (() -> Unit)? = null

    private var isListeningVisual = false
    private var animPhase = 0f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoOffRunnable = Runnable { setListeningVisual(false) }

    private val goldBright = Color.parseColor("#FFD54F")
    private val orangeGold = Color.parseColor("#FF9800")
    private val deepAmber = Color.parseColor("#E65100")

    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = goldBright
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val barRect = RectF()

    private val animator = ValueAnimator.ofFloat(0f, (2f * PI).toFloat()).apply {
        duration = 900L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            animPhase = it.animatedValue as Float
            invalidate()
        }
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTapConfirmed?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                setListeningVisual(!isListeningVisual)
                return true
            }
        }
    )

    fun setListeningVisual(active: Boolean) {
        if (isListeningVisual == active) return
        isListeningVisual = active

        mainHandler.removeCallbacks(autoOffRunnable)
        if (active) {
            if (!animator.isStarted) animator.start()
            mainHandler.postDelayed(autoOffRunnable, 10_000L)
        } else {
            animator.cancel()
            animPhase = 0f
            invalidate()
        }
        onVoiceVisualStateChanged?.invoke(active)
    }

    fun isListeningVisualActive(): Boolean = isListeningVisual

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestureDetector.onTouchEvent(event)
        return handled || super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(cx, cy) - 6f
        if (maxR <= 0f) return

        val ballR = if (visualStyle == VisualStyle.THREE_GOLD_RINGS) maxR * 0.70f else maxR * 0.88f

        if (isListeningVisual && visualStyle == VisualStyle.THREE_GOLD_RINGS) {
            drawThreeGoldRings(canvas, cx, cy, ballR, maxR)
        }

        ballPaint.shader = RadialGradient(
            cx, cy - ballR * 0.35f, ballR * 1.3f,
            intArrayOf(goldBright, orangeGold, deepAmber),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, ballR, ballPaint)

        borderPaint.alpha = if (isListeningVisual) 255 else 150
        canvas.drawCircle(cx, cy, ballR, borderPaint)

        if (visualStyle == VisualStyle.THREE_FLAME_BARS) {
            drawThreeFlameBars(canvas, cx, cy, ballR)
        }
    }

    private fun drawThreeFlameBars(canvas: Canvas, cx: Float, cy: Float, ballR: Float) {
        val barWidth = ballR * 0.16f
        val gap = ballR * 0.28f
        val minH = ballR * 0.22f
        val maxH = ballR * 0.92f

        for (i in -1..1) {
            val offsetPhase = animPhase + i * 1.15f
            val wave = if (isListeningVisual) {
                ((sin(offsetPhase.toDouble()) + 1.0) / 2.0).toFloat()
            } else {
                0f
            }

            val barH = minH + (maxH - minH) * wave
            val left = cx + i * gap - barWidth / 2f
            val right = left + barWidth
            val top = cy - barH / 2f
            val bottom = cy + barH / 2f

            barPaint.color = if (isListeningVisual) Color.parseColor("#FFF8E1") else goldBright
            barPaint.alpha = if (isListeningVisual) (150 + (105 * wave).toInt()) else 140

            barRect.set(left, top, right, bottom)
            canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, barPaint)
        }
    }

    private fun drawThreeGoldRings(canvas: Canvas, cx: Float, cy: Float, ballR: Float, maxR: Float) {
        val progressBase = animPhase / (2f * PI).toFloat()
        for (i in 0 until 3) {
            val p = (progressBase + i / 3f) % 1f
            val r = ballR + (maxR - ballR) * p
            ringPaint.color = goldBright
            ringPaint.alpha = ((1f - p) * 230).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, r, ringPaint)
        }
    }

    override fun onDetachedFromWindow() {
        mainHandler.removeCallbacks(autoOffRunnable)
        animator.cancel()
        super.onDetachedFromWindow()
    }
}
