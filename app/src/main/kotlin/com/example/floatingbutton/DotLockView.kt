package com.example.floatingbutton

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Glove-friendly unlock control: four large dots in a row. A continuous drag
 * must cross all four dots in order (left-to-right or right-to-left) to fire
 * [onUnlock]. Lifting the finger early or taking longer than 5s cancels the
 * gesture and resets it.
 */
class DotLockView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onUnlock: (() -> Unit)? = null

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3A3A3C")
        strokeWidth = dp(6f)
        strokeCap = Paint.Cap.ROUND
    }

    private val passed = BooleanArray(DOT_COUNT)
    private var unlocked = false

    /** Dots crossed so far by the current gesture, and its direction. */
    private var progressCount = 0
    private var reversed = false

    /** A gesture must finish within 5s of its first touch, or it resets. */
    private val gestureTimeout = Runnable {
        if (!unlocked) clearProgress()
    }

    private val dotColor = Color.parseColor("#8E8E93")
    private val doneColor = Color.parseColor("#34C759")
    private val glowColor = Color.argb(90, 52, 199, 89)

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun dotRadius() = (minOf(width, height) / 9f).coerceIn(dp(36f), dp(64f))

    private fun dotCenter(i: Int): Pair<Float, Float> {
        val r = dotRadius()
        val cy = height / 2f
        val first = paddingLeft + r * 1.6f
        val last = width - paddingRight - r * 1.6f
        val step = if (DOT_COUNT > 1) (last - first) / (DOT_COUNT - 1) else 0f
        return (first + step * i) to cy
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = dotRadius()
        val cy = height / 2f
        val first = paddingLeft + r * 1.6f
        val last = width - paddingRight - r * 1.6f
        val step = if (DOT_COUNT > 1) (last - first) / (DOT_COUNT - 1) else 0f

        canvas.drawLine(first, cy, last, cy, linePaint)
        for (i in 0 until DOT_COUNT) {
            val cx = first + step * i
            if (passed[i] || unlocked) {
                glowPaint.color = glowColor
                canvas.drawCircle(cx, cy, r * 1.5f, glowPaint)
                dotPaint.color = doneColor
            } else {
                dotPaint.color = dotColor
            }
            canvas.drawCircle(cx, cy, r, dotPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (unlocked) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Every gesture starts clean: partial progress from an
                // earlier attempt never carries over, and the 5s cap runs
                // from the first touch.
                removeCallbacks(gestureTimeout)
                clearProgress()
                postDelayed(gestureTimeout, GESTURE_TIMEOUT_MS)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // Finger lifted before crossing all four dots: cancel.
                removeCallbacks(gestureTimeout)
                if (progressCount < DOT_COUNT) clearProgress()
                return true
            }
        }
        val hitRadius = dotRadius() * 1.7f
        if (progressCount == 0) {
            // The first dot hit decides the direction of the drag.
            for (i in intArrayOf(0, DOT_COUNT - 1)) {
                val (cx, cy) = dotCenter(i)
                if (hypot(event.x - cx, event.y - cy) <= hitRadius) {
                    reversed = i == DOT_COUNT - 1
                    passed[i] = true
                    progressCount = 1
                    invalidate()
                    break
                }
            }
        } else if (progressCount < DOT_COUNT) {
            val expected = if (reversed) DOT_COUNT - 1 - progressCount else progressCount
            val (cx, cy) = dotCenter(expected)
            if (hypot(event.x - cx, event.y - cy) <= hitRadius) {
                passed[expected] = true
                progressCount++
                invalidate()
            }
        }
        if (!unlocked && progressCount == DOT_COUNT) {
            removeCallbacks(gestureTimeout)
            unlocked = true
            invalidate()
            performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM)
            onUnlock?.invoke()
        }
        return true
    }

    private fun clearProgress() {
        passed.fill(false)
        progressCount = 0
        reversed = false
        invalidate()
    }

    /** Immediate wipe of partial progress (screen off, timeout, retry). */
    fun resetProgress() {
        removeCallbacks(gestureTimeout)
        if (!unlocked) clearProgress()
    }

    companion object {
        private const val DOT_COUNT = 4
        private const val GESTURE_TIMEOUT_MS = 5_000L
    }
}
