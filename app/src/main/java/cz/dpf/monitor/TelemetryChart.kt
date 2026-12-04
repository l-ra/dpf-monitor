package cz.dpf.monitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max

data class GraphSeries(
    val label: String,
    val color: Int,
    val points: List<ChartPoint>,
    val step: Boolean = false
)

/**
 * The X axis describes the REQUESTED window, not the min/max of recorded
 * samples. With only 1 hour of history, a 30-day chart puts that 1 hour near
 * its right edge rather than misleadingly stretching it over the whole view.
 */
class TelemetryChart(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(48, 64, 78); strokeWidth = density
    }
    private val axisText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(165, 187, 200); textSize = 10.5f * density
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.2f * density
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    /**
     * Same hue as the measured series, but lighter opacity and dashed.
     * This denotes "last known value assumed" while the ECU was unobserved.
     */
    private val assumed = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.7f * density
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        pathEffect = DashPathEffect(floatArrayOf(7f * density, 4f * density), 0f)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var lines: List<GraphSeries> = emptyList()
    private var window: ChartWindow = ChartWindow.endingAt(1, System.currentTimeMillis())
    var fixedRange: ClosedFloatingPointRange<Double>? = null

    /** Set the new X axis immediately when the user changes range. */
    fun setWindow(selectedWindow: ChartWindow) {
        window = selectedWindow
        lines = emptyList()
        invalidate()
    }

    fun update(series: List<GraphSeries>, selectedWindow: ChartWindow) {
        window = selectedWindow
        lines = series
        contentDescription = "Rozsah " + selectedWindow.days + " dnů: " +
            series.joinToString("; ") {
                it.label + ": " + (it.points.lastOrNull()?.value
                    ?.let { v -> "%.1f".format(Locale.ROOT, v) } ?: "bez dat")
            }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (224 * density).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(19, 31, 44))
        val left = 51f * density
        val right = width - 12f * density
        val top = 18f * density
        val bottom = height - 38f * density
        if (right <= left || bottom <= top) return

        val minT = window.fromMs
        val maxT = window.untilMs.coerceAtLeast(minT + 1L)
        val xx: (Long) -> Float = { time ->
            (left + (right - left) * ((time - minT).toDouble() /
                (maxT - minT)).toFloat()).coerceIn(left, right)
        }

        // Always draw the requested time range, even if the dataset is empty.
        val timeFormat = SimpleDateFormat(
            if (window.days == 1) "HH:mm" else "dd.MM.", Locale.forLanguageTag("cs-CZ")
        )
        for (i in 0..4) {
            val x = left + (right - left) * (i / 4f)
            canvas.drawLine(x, top, x, bottom, grid)
            if (i % 2 == 0) {
                val time = minT + (maxT - minT) * i / 4
                axisText.textAlign = when (i) {
                    0 -> Paint.Align.LEFT
                    4 -> Paint.Align.RIGHT
                    else -> Paint.Align.CENTER
                }
                canvas.drawText(timeFormat.format(Date(time)),
                    x, height - 12f * density, axisText)
            }
        }
        axisText.textAlign = Paint.Align.LEFT

        val all = lines.flatMap { it.points }.filter {
            it.value.isFinite() && it.timeMs in minT..maxT
        }
        if (all.isEmpty()) {
            axisText.textAlign = Paint.Align.CENTER
            canvas.drawText("V tomto období nejsou platná data",
                (left + right) / 2f, (top + bottom) / 2f, axisText)
            axisText.textAlign = Paint.Align.LEFT
            return
        }

        val lo: Double
        val hi: Double
        if (fixedRange != null) {
            lo = fixedRange!!.start
            hi = fixedRange!!.endInclusive.coerceAtLeast(lo + 0.001)
        } else {
            val minimum = all.minOf { it.value }
            val maximum = all.maxOf { it.value }
            val margin = max((maximum - minimum) * 0.12, 0.15)
            lo = minimum - margin
            hi = maximum + margin
        }
        val yy: (Double) -> Float = { v ->
            bottom - (bottom - top) * ((v - lo) / (hi - lo)).toFloat()
        }

        axisText.textAlign = Paint.Align.RIGHT
        for (i in 0..4) {
            val value = lo + (hi - lo) * i / 4.0
            val y = yy(value)
            canvas.drawLine(left, y, right, y, grid)
            canvas.drawText(
                if (hi - lo <= 3.0) "%.1f".format(Locale.ROOT, value)
                else "%.0f".format(Locale.ROOT, value),
                left - 6f * density, y + 4f * density, axisText
            )
        }
        axisText.textAlign = Paint.Align.LEFT

        for (series in lines) {
            val points = series.points.filter {
                it.value.isFinite() && it.timeMs in minT..maxT
            }.sortedBy { it.timeMs }
            if (points.isEmpty()) continue

            val observedPath = Path()
            val inferredPath = Path()
            var previous: ChartPoint? = null
            for (p in points) {
                val prev = previous
                if (prev == null) {
                    observedPath.moveTo(xx(p.timeMs), yy(p.value))
                } else if (ChartDownsampler.linkKind(prev, p) ==
                    ChartDownsampler.LinkKind.LAST_KNOWN_VALUE) {
                    // Carry last measured value horizontally across the
                    // unknown interval; the vertical edge at the next sample
                    // only indicates where a different value was observed.
                    // Both are dashed/translucent to avoid implying evidence.
                    inferredPath.moveTo(xx(prev.timeMs), yy(prev.value))
                    inferredPath.lineTo(xx(p.timeMs), yy(prev.value))
                    inferredPath.lineTo(xx(p.timeMs), yy(p.value))
                    observedPath.moveTo(xx(p.timeMs), yy(p.value))
                } else if (series.step) {
                    observedPath.lineTo(xx(p.timeMs), yy(prev.value))
                    observedPath.lineTo(xx(p.timeMs), yy(p.value))
                } else {
                    observedPath.lineTo(xx(p.timeMs), yy(p.value))
                }
                previous = p
            }
            assumed.color = series.color
            assumed.alpha = 125
            canvas.drawPath(inferredPath, assumed)
            line.color = series.color
            canvas.drawPath(observedPath, line)
            // Single measured point or end of observed series is always solid.
            val last = points.last()
            dot.color = series.color
            canvas.drawCircle(xx(last.timeMs), yy(last.value), 3f * density, dot)
        }
    }
}
