package com.example.videostego

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Standalone fast-scroll overlay for the file list.
 * The callbacks deliberately expose only the small surface needed by the view;
 * the Activity and its adapter remain the owners of navigation and list state.
 */
internal class FileManagerFastScrollOverlay(
    context: Context,
    private val recyclerView: RecyclerView,
    private val itemCount: () -> Int,
    private val itemNameAt: (Int) -> String,
    private val isEnabled: () -> Boolean,
    private val dp: (Int) -> Int,
    private val sp: (Float) -> Float,
    private val accentColor: () -> Int,
    private val surfaceColor: () -> Int,
    private val dividerColor: () -> Int,
    private val inkColor: () -> Int,
    private val mutedColor: () -> Int
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val thumbRect = RectF()
    private val bubbleRect = RectF()
    private val scrollMetricBuffer = IntArray(3)
    private val hideHandler = Handler(Looper.getMainLooper())
    private var dragging = false
    private var previewName = ""
    private var previewPosition = 0
    private var lastRequestedPosition = RecyclerView.NO_POSITION
    private val hideRunnable = Runnable {
        if (!dragging) {
            visibility = GONE
            invalidate()
        }
    }

    init {
        visibility = GONE
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        contentDescription = "快速滚动条，拖动可快速浏览文件"
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) post { refresh() }
    }

    fun dispose() {
        hideHandler.removeCallbacks(hideRunnable)
        dragging = false
    }

    private fun scrollMetrics(): IntArray = scrollMetricBuffer.apply {
        this[0] = recyclerView.computeVerticalScrollRange()
        this[1] = recyclerView.computeVerticalScrollExtent()
        this[2] = recyclerView.computeVerticalScrollOffset()
    }

    fun refresh() {
        if (!isEnabled() || itemCount() < 2) {
            hideHandler.removeCallbacks(hideRunnable)
            visibility = GONE
            return
        }
        val (range, extent, _) = scrollMetrics()
        if (range <= extent + dp(2)) {
            hideHandler.removeCallbacks(hideRunnable)
            visibility = GONE
            return
        }
        visibility = VISIBLE
        invalidate()
        scheduleHide()
    }

    fun onListScrolled() {
        if (dragging) invalidate() else refresh()
    }

    private fun scheduleHide() {
        hideHandler.removeCallbacks(hideRunnable)
        if (!dragging) hideHandler.postDelayed(hideRunnable, 1050L)
    }

    private fun trackTop(): Float = dp(12).toFloat()
    private fun trackBottom(): Float = (height - dp(12)).coerceAtLeast(dp(24)).toFloat()

    private fun thumbGeometry(): RectF? {
        val (range, extent, _) = scrollMetrics()
        if (range <= extent || height <= dp(24)) return null
        val top = trackTop()
        val bottom = trackBottom()
        val trackHeight = (bottom - top).coerceAtLeast(1f)
        val thumbHeight = (trackHeight * extent.toFloat() / range.toFloat())
            .coerceIn(dp(38).toFloat(), trackHeight)
        val manager = recyclerView.layoutManager as? LinearLayoutManager
        val firstPosition = (manager?.findFirstVisibleItemPosition() ?: 0).coerceAtLeast(0)
        val maxPosition = (itemCount() - 1).coerceAtLeast(1)
        val fraction = (firstPosition.toFloat() / maxPosition).coerceIn(0f, 1f)
        val thumbTop = top + (trackHeight - thumbHeight) * fraction
        val right = (width - dp(9)).toFloat()
        val left = (right - dp(13)).coerceAtLeast(0f)
        thumbRect.set(left, thumbTop, right, thumbTop + thumbHeight)
        return thumbRect
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val thumb = thumbGeometry() ?: return
        val top = trackTop()
        val bottom = trackBottom()
        val centerX = (width - dp(15)).toFloat()
        paint.style = Paint.Style.FILL
        paint.color = 0x26334455
        canvas.drawRoundRect(
            centerX - dp(2), top, centerX + dp(2), bottom,
            dp(2).toFloat(), dp(2).toFloat(), paint
        )
        paint.color = accentColor()
        canvas.drawRoundRect(thumb, dp(8).toFloat(), dp(8).toFloat(), paint)
        if (!dragging) return

        val bubbleWidth = dp(184).toFloat()
        val bubbleHeight = dp(58).toFloat()
        val bubbleRight = (thumb.left - dp(9)).coerceAtLeast(bubbleWidth)
        val bubbleLeft = (bubbleRight - bubbleWidth).coerceAtLeast(0f)
        val bubbleTop = (thumb.centerY() - bubbleHeight / 2f)
            .coerceIn(dp(4).toFloat(), (height - bubbleHeight - dp(4)).coerceAtLeast(dp(4).toFloat()).toFloat())
        val bubble = bubbleRect.apply {
            set(bubbleLeft, bubbleTop, bubbleRight, bubbleTop + bubbleHeight)
        }
        paint.color = surfaceColor()
        canvas.drawRoundRect(bubble, dp(10).toFloat(), dp(10).toFloat(), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1).toFloat()
        paint.color = dividerColor()
        canvas.drawRoundRect(bubble, dp(10).toFloat(), dp(10).toFloat(), paint)
        paint.style = Paint.Style.FILL
        paint.color = inkColor()
        paint.textSize = sp(12f)
        val name = previewName.ifBlank { "文件列表" }
        val availWidth = (bubble.width().toFloat() - dp(18).toFloat()).coerceAtLeast(dp(24).toFloat())
        textPaint.set(paint)
        val clippedName = TextUtils.ellipsize(
            name, textPaint,
            availWidth,
            TextUtils.TruncateAt.END
        ).toString()
        canvas.drawText(clippedName, bubble.left + dp(9), bubble.top + dp(23), paint)
        paint.textSize = sp(10f)
        paint.color = mutedColor()
        val count = itemCount().coerceAtLeast(1)
        canvas.drawText("${(previewPosition + 1).coerceIn(1, count)} / $count", bubble.left + dp(9), bubble.top + dp(43), paint)
    }

    private fun updateFromY(y: Float) {
        val count = itemCount()
        if (count < 2) return
        val top = trackTop()
        val trackHeight = (trackBottom() - top).coerceAtLeast(1f)
        val (range, extent, _) = scrollMetrics()
        val thumbHeight = (trackHeight * extent.toFloat() / range.coerceAtLeast(1).toFloat())
            .coerceIn(dp(38).toFloat(), trackHeight)
        val travel = (trackHeight - thumbHeight).coerceAtLeast(1f)
        val fraction = ((y - top - thumbHeight / 2f) / travel).coerceIn(0f, 1f)
        previewPosition = (fraction * (count - 1)).toInt().coerceIn(0, count - 1)
        val manager = recyclerView.layoutManager as? LinearLayoutManager
        if (manager != null && lastRequestedPosition != previewPosition) {
            lastRequestedPosition = previewPosition
            manager.scrollToPositionWithOffset(previewPosition, 0)
        }
        previewName = itemNameAt(previewPosition)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x < width - dp(54)) return false
                val (range, extent, _) = scrollMetrics()
                if (range <= extent || itemCount() < 2) return false
                dragging = true
                lastRequestedPosition = RecyclerView.NO_POSITION
                hideHandler.removeCallbacks(hideRunnable)
                parent?.requestDisallowInterceptTouchEvent(true)
                visibility = VISIBLE
                updateFromY(event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                updateFromY(event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                updateFromY(event.y)
                dragging = false
                lastRequestedPosition = RecyclerView.NO_POSITION
                scheduleHide()
                invalidate()
                return true
            }
        }
        return dragging
    }
}
