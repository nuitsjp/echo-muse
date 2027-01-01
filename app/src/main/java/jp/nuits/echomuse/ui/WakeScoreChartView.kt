package jp.nuits.echomuse.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import jp.nuits.echomuse.R
import java.util.Locale

/**
 * Live rolling ~5.5-second wake-word score waveform for S3 (shared by Hey Muse and Custom).
 * Aggregates 2 capture frames (~80ms) per point to eliminate sub-window inference zeros,
 * draws muted mint below threshold, bright mint clipped above threshold with peak dots,
 * and a dashed horizontal threshold line with inline numeric readout.
 */
class WakeScoreChartView(context: Context) : View(context) {
    private val capacity = 72
    private val ring = FloatArray(capacity)
    private var count = 0
    private var writeIdx = 0

    private var bucketMax = 0f
    private var bucketFrames = 0

    private var threshold = 0.22f
    private var thresholdReadout = ""
    private var isStandardMode = true

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x12FFFFFF
        strokeWidth = 1f
    }
    private val mutedStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x809AF4E3.toInt()
        strokeWidth = 2.4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val brightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF9AF4E3.toInt()
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x409AF4E3
    }
    private val dotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF9AF4E3.toInt()
    }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xBFFFFFFF.toInt()
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(6f, 6f), 0f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 17f
        textAlign = Paint.Align.CENTER
    }

    private val curvePath = Path()
    private val fillPath = Path()
    private var fillShader: LinearGradient? = null

    fun configure(cutoffPercent: Int, standardMode: Boolean) {
        threshold = (cutoffPercent / 100f).coerceIn(0.05f, 0.99f)
        thresholdReadout = context.getString(R.string.cw_threshold_value, String.format(Locale.ROOT, "%.2f", threshold))
        isStandardMode = standardMode
        invalidate()
    }

    fun clear() {
        ring.fill(0f)
        count = 0
        writeIdx = 0
        bucketMax = 0f
        bucketFrames = 0
        invalidate()
    }

    fun pushFrame(score: Float, hitOccurred: Boolean) {
        val clamped = score.coerceIn(0f, 1f)
        val effective = if (hitOccurred) maxOf(clamped, (threshold + 0.06f).coerceAtMost(0.99f)) else clamped
        bucketMax = maxOf(bucketMax, effective)
        bucketFrames++
        if (hitOccurred || bucketFrames >= 2) {
            ring[writeIdx] = bucketMax
            writeIdx = (writeIdx + 1) % capacity
            if (count < capacity) count++
            bucketMax = 0f
            bucketFrames = 0
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        fillShader = LinearGradient(
            0f,
            0f,
            0f,
            h.toFloat().coerceAtLeast(1f),
            0x369AF4E3,
            0x009AF4E3,
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val padL = 6f
        val padR = 6f
        val top = 16f
        val bottom = (h - 10f).coerceAtLeast(top + 10f)
        val usableW = (w - padL - padR).coerceAtLeast(1f)
        val usableH = bottom - top

        // Subtle 3 horizontal gridlines
        for (i in 1..3) {
            val gy = top + usableH * i / 4f
            canvas.drawLine(padL, gy, w - padR, gy, gridPaint)
        }

        // Dynamic Y ceiling so both Hey Muse (~0.22) and Custom (~0.68) sit cleanly in view
        var peak = 0f
        for (i in 0 until count) {
            val v = valueAt(i)
            if (v > peak) peak = v
        }
        val minCeiling = if (isStandardMode) 0.45f else 1.0f
        val maxY = maxOf(minCeiling, threshold + 0.16f, peak * 1.08f).coerceAtMost(1.04f)
        fun yFor(value: Float): Float = bottom - (value / maxY).coerceIn(0f, 1f) * usableH
        val threshY = yFor(threshold)

        // Draw rolling waveform (right-aligned so newest sample is at right edge)
        if (count >= 2) {
            val stepX = usableW / (capacity - 1).coerceAtLeast(1)
            val startOffset = capacity - count
            curvePath.rewind()
            val firstX = padL + startOffset * stepX
            val firstY = yFor(valueAt(0))
            curvePath.moveTo(firstX, firstY)
            for (i in 1 until count) {
                val x = padL + (startOffset + i) * stepX
                val y = yFor(valueAt(i))
                curvePath.lineTo(x, y)
            }

            // Soft fill beneath full curve
            fillPath.set(curvePath)
            val lastX = padL + (startOffset + count - 1) * stepX
            fillPath.lineTo(lastX, bottom)
            fillPath.lineTo(firstX, bottom)
            fillPath.close()
            fillPaint.shader = fillShader
            canvas.drawPath(fillPath, fillPaint)
            fillPaint.shader = null

            // Muted mint full stroke
            canvas.drawPath(curvePath, mutedStrokePaint)

            // Bright mint clipped above threshold
            canvas.save()
            canvas.clipRect(padL, 0f, w - padR, threshY)
            canvas.drawPath(curvePath, brightStrokePaint)
            canvas.restore()

            // Highlight local peaks that cross the threshold line
            for (i in 0 until count) {
                val v = valueAt(i)
                if (v < threshold) continue
                val prev = if (i > 0) valueAt(i - 1) else 0f
                val next = if (i < count - 1) valueAt(i + 1) else 0f
                if (v >= prev && v > next || (i == count - 1 && v >= prev)) {
                    val px = padL + (startOffset + i) * stepX
                    val py = yFor(v)
                    canvas.drawCircle(px, py, 9f, dotGlowPaint)
                    canvas.drawCircle(px, py, 4.2f, dotCorePaint)
                }
            }
        }

        // Dashed horizontal threshold line + inline numeric readout
        canvas.drawLine(padL, threshY, w - padR, threshY, dashPaint)
        val readout = thresholdReadout.ifEmpty {
            context.getString(R.string.cw_threshold_value, String.format(Locale.ROOT, "%.2f", threshold))
        }
        val labelY = if (threshY - 8f >= 16f) threshY - 8f else threshY + 18f
        canvas.drawText(readout, w / 2f, labelY, labelPaint)
    }

    private fun valueAt(chronologicalIndex: Int): Float {
        val start = if (count < capacity) 0 else writeIdx
        return ring[(start + chronologicalIndex) % capacity]
    }
}
