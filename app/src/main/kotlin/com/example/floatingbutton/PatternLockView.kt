package com.example.floatingbutton

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.security.MessageDigest

/**
 * Android-style 3x3 pattern unlock control. Connect dots with one drag;
 * intermediate dots on the path are picked up automatically. Generous hit
 * radius so it works with gloves on.
 */
class PatternLockView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Fires with dot indices (0-8, row-major) when the finger lifts. */
    var onPattern: ((List<Int>) -> Unit)? = null

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(7f)
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val visited = mutableListOf<Int>()
    private var fingerX = 0f
    private var fingerY = 0f
    private var errorMode = false

    /** Clears a partial pattern after 5s without touch so it must be redone. */
    private val idleReset = Runnable { reset() }

    private val normalColor = Color.parseColor("#8E8E93")
    private val activeColor = Color.parseColor("#34C759")
    private val errorColor = Color.parseColor("#FF453A")

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun spacing() = minOf(width, height) / 4.5f
    private fun startX() = (width - spacing() * 2f) / 2f
    private fun startY() = (height - spacing() * 2f) / 2f
    private fun cx(i: Int) = startX() + spacing() * (i % 3)
    private fun cy(i: Int) = startY() + spacing() * (i / 3)
    private fun hitRadius() = (spacing() * 0.40f).coerceAtLeast(dp(32f))
    private fun dotRadius() = (spacing() * 0.12f).coerceIn(dp(12f), dp(20f))

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val color = if (errorMode) errorColor else activeColor
        linePaint.color = color

        for (i in 1 until visited.size) {
            canvas.drawLine(
                cx(visited[i - 1]), cy(visited[i - 1]),
                cx(visited[i]), cy(visited[i]),
                linePaint
            )
        }
        val last = visited.lastOrNull()
        if (last != null && fingerX > 0f) {
            canvas.drawLine(cx(last), cy(last), fingerX, fingerY, linePaint)
        }

        for (i in 0 until 9) {
            val isVisited = visited.contains(i)
            dotPaint.color = when {
                errorMode -> errorColor
                isVisited -> activeColor
                else -> normalColor
            }
            val r = if (isVisited) dotRadius() * 1.15f else dotRadius()
            canvas.drawCircle(cx(i), cy(i), r, dotPaint)
        }
    }

    /** Immediate wipe of partial progress (screen off, timeout, retry). */
    fun reset() {
        removeCallbacks(idleReset)
        visited.clear()
        fingerX = 0f
        fingerY = 0f
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        removeCallbacks(idleReset)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                visited.clear()
                errorMode = false
                fingerX = event.x
                fingerY = event.y
                hitTest(event.x, event.y)
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                fingerX = event.x
                fingerY = event.y
                hitTest(event.x, event.y)
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_UP && visited.size >= 4) {
                    onPattern?.invoke(visited.toList())
                }
                visited.clear()
                fingerX = 0f
                fingerY = 0f
                invalidate()
            }

        }
        if (event.actionMasked != MotionEvent.ACTION_UP &&
            event.actionMasked != MotionEvent.ACTION_CANCEL
        ) {
            // Restart the idle countdown on DOWN/MOVE activity.
            postDelayed(idleReset, IDLE_RESET_MS)
        }
        return true
    }

    private fun hitTest(x: Float, y: Float) {
        for (i in 0 until 9) {
            if (visited.contains(i)) continue
            val dx = x - cx(i)
            val dy = y - cy(i)
            if (dx * dx + dy * dy <= hitRadius() * hitRadius()) {
                // Include the intermediate dot when the finger jumps over it.
                visited.lastOrNull()?.let { last ->
                    val sum = last + i
                    if (sum % 2 == 0) {
                        val mid = sum / 2
                        if (mid != last && mid != i && !visited.contains(mid)) {
                            visited.add(mid)
                        }
                    }
                }
                visited.add(i)
                invalidate()
            }
        }
    }

    /** Flash red and clear; call when the entered pattern is wrong. */
    fun flashError() {
        errorMode = true
        visited.clear()
        fingerX = 0f
        fingerY = 0f
        invalidate()
        postDelayed({
            errorMode = false
            invalidate()
        }, 700)
    }

    companion object {
        private const val IDLE_RESET_MS = 5_000L

        /** SHA-256 of the pattern's comma-joined dot indices. */
        fun hash(pattern: List<Int>): String =
            MessageDigest.getInstance("SHA-256")
                .digest(pattern.joinToString(",").toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
