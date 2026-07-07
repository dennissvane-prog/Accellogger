package com.example.accellogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.max

class EventWindowGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class TraceMode {
        MAGNITUDE,
        X,
        Y,
        Z,
    }

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val contentPadding = 16f * density
    private val labelPadding = 10f * density
    private val strokeWidth = 2f * density
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(64, 0, 0, 0)
        style = Paint.Style.STROKE
        this.strokeWidth = 1f * density
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accel_primary)
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val thresholdPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 198, 40, 40)
        style = Paint.Style.STROKE
        this.strokeWidth = 1.5f * density
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accel_primary)
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 0, 0, 0)
        textSize = 12f * scaledDensity
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 0, 0, 0)
        textAlign = Paint.Align.CENTER
        textSize = 14f * scaledDensity
    }

    private var eventWindow: LoggedEventWindow? = null
    private var thresholdMps2: Double = DEFAULT_EVENT_TRIGGER_THRESHOLD_MPS2
    private var traceMode: TraceMode = TraceMode.MAGNITUDE

    fun setData(eventWindow: LoggedEventWindow?, thresholdMps2: Double, traceMode: TraceMode) {
        this.eventWindow = eventWindow
        this.thresholdMps2 = thresholdMps2
        this.traceMode = traceMode
        contentDescription = if (eventWindow == null) {
            context.getString(R.string.event_window_graph_empty)
        } else {
            context.getString(
                R.string.event_window_graph_content_description,
                eventWindow.samples.size,
                traceModeLabel(traceMode),
            )
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (220f * density).toInt()
        val resolvedHeight = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(resolveSize(suggestedMinimumWidth, widthMeasureSpec), resolvedHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val left = paddingLeft + contentPadding + (40f * density)
        val top = paddingTop + contentPadding
        val right = width - paddingRight - contentPadding
        val bottom = height - paddingBottom - contentPadding - (22f * density)

        if (right <= left || bottom <= top) {
            return
        }

        canvas.drawRect(left, top, right, bottom, axisPaint)

        val currentWindow = eventWindow
        if (currentWindow == null || currentWindow.samples.isEmpty()) {
            val centerY = top + (bottom - top) / 2f - ((emptyPaint.descent() + emptyPaint.ascent()) / 2f)
            canvas.drawText(context.getString(R.string.event_window_graph_empty), (left + right) / 2f, centerY, emptyPaint)
            return
        }

        val samples = currentWindow.samples
        val triggerIndex = samples.indexOfFirst {
            it.sampleIndex == currentWindow.geolocationRecord.triggerSampleIndex
        }.coerceAtLeast(0)
        val peakIndex = samples.indexOfFirst {
            it.sampleIndex == currentWindow.geolocationRecord.peakSampleIndex
        }.coerceAtLeast(0)

        val values = samples.map { sampleValue(it, traceMode) }
        val maxAbsValue = values.maxOf { abs(it) }
        val maxMagnitude = samples.maxOf { it.magnitude }
        val showThreshold = traceMode == TraceMode.MAGNITUDE
        val yMin: Double
        val yMax: Double
        if (traceMode == TraceMode.MAGNITUDE) {
            yMin = 0.0
            yMax = max(maxMagnitude, thresholdMps2).coerceAtLeast(0.1)
        } else {
            val range = maxAbsValue.coerceAtLeast(0.1)
            yMin = -range
            yMax = range
        }

        drawAxisLabels(canvas, left, top, right, bottom, yMin, yMax, samples, triggerIndex)

        if (showThreshold) {
            val thresholdY = yToCanvas(thresholdMps2, yMin, yMax, top, bottom)
            canvas.drawLine(left, thresholdY, right, thresholdY, thresholdPaint)
            canvas.drawText(
                context.getString(R.string.event_window_graph_threshold_label, thresholdMps2),
                left,
                thresholdY - (4f * density),
                labelPaint,
            )
        } else {
            val zeroY = yToCanvas(0.0, yMin, yMax, top, bottom)
            canvas.drawLine(left, zeroY, right, zeroY, axisPaint)
        }

        val path = Path()
        samples.forEachIndexed { index, sample ->
            val x = xToCanvas(index, samples.lastIndex, left, right)
            val y = yToCanvas(sampleValue(sample, traceMode), yMin, yMax, top, bottom)
            if (index == 0) {
                path.moveTo(x, y)
            } else {
                path.lineTo(x, y)
            }
        }
        linePaint.color = traceColor(traceMode)
        markerPaint.color = traceColor(traceMode)
        canvas.drawPath(path, linePaint)

        fun pointFor(index: Int): Pair<Float, Float> {
            val resolvedIndex = index.coerceIn(0, samples.lastIndex)
            val x = xToCanvas(resolvedIndex, samples.lastIndex, left, right)
            val y = yToCanvas(sampleValue(samples[resolvedIndex], traceMode), yMin, yMax, top, bottom)
            return x to y
        }

        val (triggerX, triggerY) = pointFor(triggerIndex)
        canvas.drawCircle(triggerX, triggerY, 4f * density, markerPaint)

        val (peakX, peakY) = pointFor(peakIndex)
        canvas.drawCircle(peakX, peakY, 6f * density, thresholdPaint.apply { style = Paint.Style.FILL })
        thresholdPaint.style = Paint.Style.STROKE
    }

    private fun drawAxisLabels(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        yMin: Double,
        yMax: Double,
        samples: List<LoggedSample>,
        triggerIndex: Int,
    ) {
        val topLabelY = top + labelPaint.textSize
        val midLabelY = top + ((bottom - top) / 2f) + (labelPaint.textSize / 2f)
        val bottomLabelY = bottom
        canvas.drawText(formatAxisValue(yMax), paddingLeft.toFloat(), topLabelY, labelPaint)
        canvas.drawText(formatAxisValue((yMin + yMax) / 2.0), paddingLeft.toFloat(), midLabelY, labelPaint)
        canvas.drawText(formatAxisValue(yMin), paddingLeft.toFloat(), bottomLabelY, labelPaint)

        val startElapsed = samples.first().elapsedMs - samples[triggerIndex].elapsedMs
        val endElapsed = samples.last().elapsedMs - samples[triggerIndex].elapsedMs
        val triggerX = xToCanvas(triggerIndex, samples.lastIndex, left, right)
        val xLabelY = bottom + labelPaint.textSize + labelPadding

        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(formatRelativeTime(startElapsed), left, xLabelY, labelPaint)
        labelPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(context.getString(R.string.event_window_graph_trigger_label), triggerX, xLabelY, labelPaint)
        labelPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(formatRelativeTime(endElapsed), right, xLabelY, labelPaint)
        labelPaint.textAlign = Paint.Align.LEFT
    }

    private fun sampleValue(sample: LoggedSample, traceMode: TraceMode): Double {
        return when (traceMode) {
            TraceMode.MAGNITUDE -> sample.magnitude
            TraceMode.X -> sample.x.toDouble()
            TraceMode.Y -> sample.y.toDouble()
            TraceMode.Z -> sample.z.toDouble()
        }
    }

    private fun traceColor(traceMode: TraceMode): Int {
        return when (traceMode) {
            TraceMode.MAGNITUDE -> ContextCompat.getColor(context, R.color.accel_primary)
            TraceMode.X -> ContextCompat.getColor(context, R.color.accel_trace_x)
            TraceMode.Y -> ContextCompat.getColor(context, R.color.accel_trace_y)
            TraceMode.Z -> ContextCompat.getColor(context, R.color.accel_trace_z)
        }
    }

    private fun xToCanvas(index: Int, lastIndex: Int, left: Float, right: Float): Float {
        return if (lastIndex <= 0) {
            (left + right) / 2f
        } else {
            left + (index.toFloat() / lastIndex.toFloat()) * (right - left)
        }
    }

    private fun yToCanvas(value: Double, yMin: Double, yMax: Double, top: Float, bottom: Float): Float {
        if (yMax <= yMin) {
            return bottom
        }
        val normalized = ((value - yMin) / (yMax - yMin)).toFloat()
        return bottom - (normalized * (bottom - top))
    }

    private fun formatAxisValue(value: Double): String = String.format("%.1f", value)

    private fun formatRelativeTime(relativeMs: Long): String {
        val seconds = relativeMs / 1000.0
        return String.format("%+.2fs", seconds)
    }

    private fun traceModeLabel(traceMode: TraceMode): String {
        return when (traceMode) {
            TraceMode.MAGNITUDE -> context.getString(R.string.event_window_trace_magnitude)
            TraceMode.X -> context.getString(R.string.event_window_trace_x)
            TraceMode.Y -> context.getString(R.string.event_window_trace_y)
            TraceMode.Z -> context.getString(R.string.event_window_trace_z)
        }
    }
}