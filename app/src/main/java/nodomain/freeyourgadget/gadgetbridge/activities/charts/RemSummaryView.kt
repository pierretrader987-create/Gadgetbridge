package nodomain.freeyourgadget.gadgetbridge.activities.charts

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import nodomain.freeyourgadget.gadgetbridge.R
import nodomain.freeyourgadget.gadgetbridge.activities.charts.sleep.RemSummary

/** Bars of the percentage of nights in REM, per time of night. 23:00 to 09:00, wider if needed. */
class RemSummaryView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    private var result: RemSummary.Result? = null

    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.chart_rem_sleep_dark)
    }
    private val grid = Paint().apply { color = 0x40888888; strokeWidth = dp(1f) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(11f)
        color = themeTextColor()
    }

    fun setResult(value: RemSummary.Result) {
        result = value
        invalidate()
    }

    private fun dp(value: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun themeTextColor(): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.textColorPrimary, value, true)
        return if (value.resourceId != 0) ContextCompat.getColor(context, value.resourceId) else value.data
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val data = result ?: return
        if (data.nights == 0) return

        val perHour = 60 / RemSummary.SLOT_MINUTES
        var first = RemSummary.slotOfHour(23)
        var end = RemSummary.slotOfHour(9)
        val used = data.counts.indices.filter { data.counts[it] > 0 }
        if (used.isNotEmpty()) {
            first = minOf(first, used.first() / perHour * perHour)
            end = maxOf(end, (used.last() / perHour + 1) * perHour)
        }

        // vertical scale: highest slot, rounded up to the next 10%
        val top = maxOf(10, (data.counts.indices.maxOf { data.percent(it) } + 9) / 10 * 10)

        val left = dp(34f)
        val right = width - dp(14f)
        val upper = dp(8f)
        val lower = height - dp(20f)
        val slotWidth = (right - left) / (end - first)

        text.textAlign = Paint.Align.RIGHT
        for (i in 0..2) {
            val y = lower - (lower - upper) * i / 2
            canvas.drawLine(left, y, right, y, grid)
            canvas.drawText("${top * i / 2}%", left - dp(4f), y + dp(4f), text)
        }

        text.textAlign = Paint.Align.CENTER
        for (slot in first..end step perHour) {
            val x = left + (slot - first) * slotWidth
            canvas.drawLine(x, upper, x, lower, grid)
            if ((slot - first) / perHour % 2 == 0) {
                canvas.drawText(RemSummary.slotTime(slot), x, height - dp(5f), text)
            }
        }

        for (slot in first until end) {
            if (data.counts[slot] == 0) continue
            val x = left + (slot - first) * slotWidth
            val y = lower - (lower - upper) * data.percent(slot) / top
            canvas.drawRect(x + dp(0.5f), y, x + slotWidth - dp(0.5f), lower, bar)
        }
    }
}
