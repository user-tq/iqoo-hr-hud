package com.hrfloat.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.hrfloat.R
import com.hrfloat.data.HrSample
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class HrChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var samples: List<HrSample> = emptyList()
    private var fromTs = 0L
    private var toTs = 1L

    private val accent = ContextCompat.getColor(context, R.color.accent)
    private val labelColor = ContextCompat.getColor(context, R.color.text_secondary)

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1FFFFFFF")
        strokeWidth = dp(1f)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        strokeWidth = dp(2.2f)
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = dp(10f)
    }
    private val lastValuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        textSize = dp(11f)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = labelColor
        textSize = dp(12f)
        textAlign = Paint.Align.CENTER
    }
    private val emptyText = context.getString(R.string.chart_empty)

    fun setData(list: List<HrSample>, from: Long, to: Long) {
        samples = list
        fromTs = from
        toTs = max(to, from + 1L)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return

        val left = dp(34f)
        val right = width - dp(8f)
        val top = dp(12f)
        val bottom = height - dp(22f)
        if (right <= left || bottom <= top) return

        if (samples.isEmpty()) {
            canvas.drawText(emptyText, width / 2f, height / 2f, emptyPaint)
            return
        }

        var minValue = Int.MAX_VALUE
        var maxValue = Int.MIN_VALUE
        samples.forEach { sample ->
            if (sample.bpm < minValue) minValue = sample.bpm
            if (sample.bpm > maxValue) maxValue = sample.bpm
        }
        var yMin = max(30, minValue - 8).toFloat()
        var yMax = min(230, maxValue + 8).toFloat()
        if (yMax - yMin < 20f) {
            val mid = (yMax + yMin) / 2f
            yMin = mid - 10f
            yMax = mid + 10f
        }

        // 横向网格与心率刻度
        for (i in 0..3) {
            val fraction = i / 3f
            val y = bottom - (bottom - top) * fraction
            canvas.drawLine(left, y, right, y, gridPaint)
            val value = (yMin + (yMax - yMin) * fraction).roundToInt()
            canvas.drawText(value.toString(), dp(2f), y + dp(3.5f), labelPaint)
        }

        // 时间轴
        val span = toTs - fromTs
        val formatter = SimpleDateFormat(
            if (span <= 15 * 60 * 1000L) "HH:mm:ss" else "HH:mm",
            Locale.getDefault()
        )
        canvas.drawText(formatter.format(Date(fromTs)), left, height - dp(6f), labelPaint)
        val endText = formatter.format(Date(toTs))
        canvas.drawText(endText, right - labelPaint.measureText(endText), height - dp(6f), labelPaint)

        // 降采样，避免长时间范围绘制过多点
        val sampled = if (samples.size > 1200) {
            val step = samples.size / 1200 + 1
            samples.filterIndexed { index, _ -> index % step == 0 || index == samples.size - 1 }
        } else {
            samples
        }

        val path = Path()
        var firstX = 0f
        var lastX = 0f
        var lastY = 0f
        sampled.forEachIndexed { index, sample ->
            val x = (left + ((sample.ts - fromTs).toFloat() / span) * (right - left))
                .coerceIn(left, right)
            val y = (bottom - ((sample.bpm - yMin) / (yMax - yMin)) * (bottom - top))
                .coerceIn(top, bottom)
            if (index == 0) {
                path.moveTo(x, y)
                firstX = x
            } else {
                path.lineTo(x, y)
            }
            lastX = x
            lastY = y
        }

        if (sampled.size >= 2) {
            val fillPath = Path(path).apply {
                lineTo(lastX, bottom)
                lineTo(firstX, bottom)
                close()
            }
            fillPaint.shader = LinearGradient(
                0f, top, 0f, bottom,
                Color.argb(70, 255, 77, 94),
                Color.argb(0, 255, 77, 94),
                Shader.TileMode.CLAMP
            )
            canvas.drawPath(fillPath, fillPaint)
        }

        canvas.drawPath(path, linePaint)
        canvas.drawCircle(lastX, lastY, dp(3.5f), dotPaint)

        val valueText = sampled.last().bpm.toString()
        val textWidth = lastValuePaint.measureText(valueText)
        val labelX = min(lastX + dp(5f), right - textWidth)
        val labelY = max(lastY - dp(7f), top + dp(10f))
        canvas.drawText(valueText, labelX, labelY, lastValuePaint)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
