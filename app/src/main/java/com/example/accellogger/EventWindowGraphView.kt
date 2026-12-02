package com.example.accellogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

class EventWindowGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class ViewState(
        val zoom: Float,
        val offset: Float,
    )

    enum class TraceMode {
        MAGNITUDE,
        X,
        Y,
        Z,
    }

    private data class Viewport(
        val startIndex: Float,
        val visibleSpan: Float,
        val endIndex: Float,
    )

    private val density = resources.displayMetrics.density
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
        pathEffect = DashPathEffect(floatArrayOf(8f * density, 6f * density), 0f)
    }
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 0, 0, 0)
        style = Paint.Style.STROKE
        this.strokeWidth = 1.25f * density
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 6f * density), 0f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 0, 0, 0)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 0, 0, 0)
        textAlign = Paint.Align.CENTER
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
    }

    private val scaleGestureDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val samples = eventWindowPreview?.samples ?: return false
                if (samples.size <= 1) {
                    return false
                }

                val oldZoom = horizontalZoom
                horizontalZoom = (horizontalZoom * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                if (horizontalZoom == oldZoom) {
                    return false
                }

                val totalSpan = samples.lastIndex.toFloat()
                val oldVisibleSpan = visibleSpan(totalSpan, oldZoom)
                val newVisibleSpan = visibleSpan(totalSpan, horizontalZoom)
                val focusFraction = ((detector.focusX - plotLeft()) / plotWidth()).coerceIn(0f, 1f)
                val focusIndex = horizontalOffset + (focusFraction * oldVisibleSpan)
                horizontalOffset = focusIndex - (focusFraction * newVisibleSpan)
                clampHorizontalOffset(totalSpan)
                invalidate()
                return true
            }
        },
    )
    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onDoubleTap(e: MotionEvent): Boolean {
                resetViewport()
                return true
            }
        },
    )

    private var eventWindowPreview: EventWindowPreview? = null
    private var thresholdMps2: Double = DEFAULT_EVENT_TRIGGER_THRESHOLD_MPS2
    private var traceModes: Set<TraceMode> = setOf(TraceMode.MAGNITUDE)
    private var horizontalZoom = 1f
    private var horizontalOffset = 0f
    private var lastTouchX = 0f
    private var isDragging = false

    fun setData(
        eventWindowPreview: EventWindowPreview?,
        thresholdMps2: Double,
        traceModes: Set<TraceMode>,
    ) {
        this.eventWindowPreview = eventWindowPreview
        this.thresholdMps2 = thresholdMps2
        this.traceModes = traceModes.ifEmpty { setOf(TraceMode.MAGNITUDE) }
        contentDescription = if (eventWindowPreview == null) {
            context.getString(R.string.event_window_graph_empty)
        } else {
            context.getString(
                R.string.event_window_graph_content_description,
                eventWindowPreview.samples.size,
                traceModesLabel(this.traceModes),
            )
        }
        clampHorizontalOffset((eventWindowPreview?.samples?.lastIndex ?: 0).toFloat())
        invalidate()
    }

    fun resetZoom() {
        resetViewport()
    }

    fun viewState(): ViewState = ViewState(zoom = horizontalZoom, offset = horizontalOffset)

    fun restoreViewState(viewState: ViewState) {
        horizontalZoom = viewState.zoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        horizontalOffset = viewState.offset.coerceAtLeast(0f)
        clampHorizontalOffset((eventWindowPreview?.samples?.lastIndex ?: 0).toFloat())
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handledByScale = scaleGestureDetector.onTouchEvent(event)
        val handledByGesture = gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                val samples = eventWindowPreview?.samples
                if (!scaleGestureDetector.isInProgress && event.pointerCount == 1 && samples != null && samples.size > 1) {
                    val totalSpan = samples.lastIndex.toFloat()
                    if (horizontalZoom > MIN_ZOOM && totalSpan > 0f) {
                        val deltaX = event.x - lastTouchX
                        val visibleSpan = visibleSpan(totalSpan, horizontalZoom)
                        horizontalOffset -= (deltaX / plotWidth()) * visibleSpan
                        clampHorizontalOffset(totalSpan)
                        lastTouchX = event.x
                        isDragging = true
                        invalidate()
                    }
                }
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_POINTER_UP,
            -> {
                if (event.actionMasked == MotionEvent.ACTION_UP && !isDragging) {
                    performClick()
                }
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }

        return handledByScale || handledByGesture || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (220f * density).toInt()
        val resolvedHeight = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(resolveSize(suggestedMinimumWidth, widthMeasureSpec), resolvedHeight)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val left = plotLeft()
        val top = plotTop()
        val right = plotRight()
        val bottom = plotBottom()

        if (right <= left || bottom <= top) {
            return
        }

        canvas.drawRect(left, top, right, bottom, axisPaint)

        val preview = eventWindowPreview
        if (preview == null || preview.samples.isEmpty()) {
            val centerY = top + (bottom - top) / 2f - ((emptyPaint.descent() + emptyPaint.ascent()) / 2f)
            canvas.drawText(context.getString(R.string.event_window_graph_empty), (left + right) / 2f, centerY, emptyPaint)
            return
        }

        val samples = preview.samples
        val selectedModes = traceModes.ifEmpty { setOf(TraceMode.MAGNITUDE) }
        val triggerIndex = samples.indexOfFirst {
            it.sampleIndex == preview.triggerSampleIndex
        }.coerceAtLeast(0)
        val peakIndex = samples.indexOfFirst {
            it.sampleIndex == preview.peakSampleIndex
        }.coerceAtLeast(0)
        val totalSpan = samples.lastIndex.toFloat()
        clampHorizontalOffset(totalSpan)
        val viewport = viewportFor(totalSpan)

        val valueSets = selectedModes.associateWith { mode -> samples.map { sampleValue(it, mode) } }
        var yMin = Double.POSITIVE_INFINITY
        var yMax = Double.NEGATIVE_INFINITY
        selectedModes.forEach { mode ->
            val values = valueSets.getValue(mode)
            yMin = min(yMin, values.minOrNull() ?: 0.0)
            yMax = max(yMax, values.maxOrNull() ?: 0.0)
        }
        if (TraceMode.MAGNITUDE in selectedModes) {
            yMin = min(yMin, 0.0)
            yMax = max(yMax, thresholdMps2)
        }
        if (selectedModes.any { it != TraceMode.MAGNITUDE }) {
            yMin = min(yMin, 0.0)
            yMax = max(yMax, 0.0)
        }
        if (!yMin.isFinite() || !yMax.isFinite() || yMin == yMax) {
            yMin -= 0.5
            yMax += 0.5
        }

        drawAxisLabels(canvas, left, top, right, bottom, yMin, yMax, samples, triggerIndex, viewport)

        if (TraceMode.MAGNITUDE in selectedModes) {
            val thresholdY = yToCanvas(thresholdMps2, yMin, yMax, top, bottom)
            canvas.drawLine(left, thresholdY, right, thresholdY, thresholdPaint)
            canvas.drawText(
                context.getString(R.string.event_window_graph_threshold_label, thresholdMps2),
                left,
                thresholdY - (4f * density),
                labelPaint,
            )
        }
        if (selectedModes.any { it != TraceMode.MAGNITUDE } && yMin <= 0.0 && yMax >= 0.0) {
            val zeroY = yToCanvas(0.0, yMin, yMax, top, bottom)
            canvas.drawLine(left, zeroY, right, zeroY, axisPaint)
        }

        val triggerX = xToCanvas(triggerIndex.toFloat(), viewport, left, right)
        if (triggerX in left..right) {
            canvas.drawLine(triggerX, top, triggerX, bottom, guidePaint)
        }
        val peakX = xToCanvas(peakIndex.toFloat(), viewport, left, right)
        if (peakX in left..right) {
            canvas.drawLine(peakX, top, peakX, bottom, thresholdPaint)
        }

        selectedModes.forEach { mode ->
            val path = Path()
            var hasPoint = false
            samples.forEachIndexed { index, sample ->
                val x = xToCanvas(index.toFloat(), viewport, left, right)
                val y = yToCanvas(sampleValue(sample, mode), yMin, yMax, top, bottom)
                if (!hasPoint) {
                    path.moveTo(x, y)
                    hasPoint = true
                } else {
                    path.lineTo(x, y)
                }
            }
            linePaint.color = traceColor(mode)
            canvas.drawPath(path, linePaint)
        }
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
        viewport: Viewport,
    ) {
        val topLabelY = top + labelPaint.textSize
        val midLabelY = top + ((bottom - top) / 2f) + (labelPaint.textSize / 2f)
        val bottomLabelY = bottom
        canvas.drawText(formatAxisValue(yMax), paddingLeft.toFloat(), topLabelY, labelPaint)
        canvas.drawText(formatAxisValue((yMin + yMax) / 2.0), paddingLeft.toFloat(), midLabelY, labelPaint)
        canvas.drawText(formatAxisValue(yMin), paddingLeft.toFloat(), bottomLabelY, labelPaint)

        val startSample = samples[floor(viewport.startIndex).toInt().coerceIn(0, samples.lastIndex)]
        val endSample = samples[ceil(viewport.endIndex).toInt().coerceIn(0, samples.lastIndex)]
        val startElapsed = startSample.elapsedMs - samples[triggerIndex].elapsedMs
        val endElapsed = endSample.elapsedMs - samples[triggerIndex].elapsedMs
        val triggerX = xToCanvas(triggerIndex.toFloat(), viewport, left, right)
        val xLabelY = bottom + labelPaint.textSize + labelPadding

        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(formatRelativeTime(startElapsed), left, xLabelY, labelPaint)
        if (triggerX in left..right) {
            labelPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(context.getString(R.string.event_window_graph_trigger_label), triggerX, xLabelY, labelPaint)
        }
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

    private fun xToCanvas(index: Float, viewport: Viewport, left: Float, right: Float): Float {
        return if (viewport.visibleSpan <= 0f) {
            (left + right) / 2f
        } else {
            left + (((index - viewport.startIndex) / viewport.visibleSpan) * (right - left))
        }
    }

    private fun yToCanvas(value: Double, yMin: Double, yMax: Double, top: Float, bottom: Float): Float {
        if (yMax <= yMin) {
            return bottom
        }
        val normalized = ((value - yMin) / (yMax - yMin)).toFloat()
        return bottom - (normalized * (bottom - top))
    }

    private fun viewportFor(totalSpan: Float): Viewport {
        if (totalSpan <= 0f) {
            return Viewport(0f, 1f, 0f)
        }
        val visibleSpan = visibleSpan(totalSpan, horizontalZoom)
        val startIndex = horizontalOffset.coerceIn(0f, max(0f, totalSpan - visibleSpan))
        val endIndex = min(totalSpan, startIndex + visibleSpan)
        return Viewport(startIndex, visibleSpan, endIndex)
    }

    private fun visibleSpan(totalSpan: Float, zoom: Float): Float {
        return if (totalSpan <= 0f) 1f else max(1f, totalSpan / zoom)
    }

    private fun clampHorizontalOffset(totalSpan: Float) {
        if (totalSpan <= 0f) {
            horizontalOffset = 0f
            return
        }
        val visibleSpan = visibleSpan(totalSpan, horizontalZoom)
        horizontalOffset = horizontalOffset.coerceIn(0f, max(0f, totalSpan - visibleSpan))
    }

    private fun resetViewport() {
        horizontalZoom = MIN_ZOOM
        horizontalOffset = 0f
        invalidate()
    }

    private fun plotLeft(): Float = paddingLeft + contentPadding + (40f * density)

    private fun plotTop(): Float = paddingTop + contentPadding

    private fun plotRight(): Float = width - paddingRight - contentPadding

    private fun plotBottom(): Float = height - paddingBottom - contentPadding - (22f * density)

    private fun plotWidth(): Float = max(1f, plotRight() - plotLeft())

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

    private fun traceModesLabel(traceModes: Set<TraceMode>): String {
        return traceModes.map(::traceModeLabel).joinToString(separator = ", ")
    }

    private companion object {
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 8f
    }
}