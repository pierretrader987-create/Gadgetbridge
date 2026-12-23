package nodomain.freeyourgadget.gadgetbridge.activities.charts.sleep

import nodomain.freeyourgadget.gadgetbridge.model.ActivityKind
import nodomain.freeyourgadget.gadgetbridge.model.SleepSession
import java.util.Calendar
import java.util.Collections
import java.util.TimeZone
import java.util.TreeMap

/**
 * REM by time of night, accumulated over several nights.
 * Times are minutes since 18:00 local time, a night goes from 18:00 to 18:00.
 */
object RemSummary {
    const val SLOT_MINUTES = 10
    const val SLOTS = 24 * 60 / SLOT_MINUTES
    private const val ORIGIN_HOUR = 18

    /** Sessions starting between these hours are naps, and ignored. */
    private const val NAP_FROM_HOUR = 10
    private const val NAP_TO_HOUR = 18

    class Result(
        /** Nights used, all of them with REM. */
        val nights: Int,
        /** Nights without any detected REM, within the same period. */
        val excluded: Int,
        /** For each slot, the number of nights in REM during that slot. */
        val counts: IntArray,
    ) {
        fun percent(slot: Int): Int = if (nights == 0) 0 else Math.round(counts[slot] * 100f / nights)
    }

    /** A stretch of slots, [first] and [last] included. */
    data class Peak(val first: Int, val last: Int, val count: Int)

    /**
     * @param limit number of latest nights with REM to use, 0 for all
     */
    fun compute(sessions: List<SleepSession>, limit: Int, zone: TimeZone = TimeZone.getDefault()): Result {
        val calendar = Calendar.getInstance(zone)
        // night (year * 1000 + day of year of the evening) -> slots in REM, latest night first
        val nights = TreeMap<Int, BooleanArray>(Collections.reverseOrder())

        for (session in sessions) {
            calendar.timeInMillis = session.startTime
            if (calendar.get(Calendar.HOUR_OF_DAY) in NAP_FROM_HOUR until NAP_TO_HOUR) continue

            calendar.add(Calendar.HOUR_OF_DAY, -ORIGIN_HOUR)
            val night = calendar.get(Calendar.YEAR) * 1000 + calendar.get(Calendar.DAY_OF_YEAR)
            val slots = nights.getOrPut(night) { BooleanArray(SLOTS) }

            for (stage in session.stages) {
                if (stage.kind != ActivityKind.REM_SLEEP) continue
                calendar.timeInMillis = stage.startTime
                val from = ((calendar.get(Calendar.HOUR_OF_DAY) - ORIGIN_HOUR + 24) % 24) * 60 +
                        calendar.get(Calendar.MINUTE)
                val minutes = ((stage.endTime - stage.startTime) / 60_000L).toInt()
                // A slot counts if REM covers at least half of it
                for (slot in 0 until SLOTS) {
                    val overlap = minOf(from + minutes, (slot + 1) * SLOT_MINUTES) - maxOf(from, slot * SLOT_MINUTES)
                    if (overlap >= SLOT_MINUTES / 2) slots[slot] = true
                }
            }
        }

        val counts = IntArray(SLOTS)
        var used = 0
        var excluded = 0
        for (slots in nights.values) {
            if (limit > 0 && used >= limit) break
            if (slots.none { it }) {
                excluded++
                continue
            }
            used++
            for (i in 0 until SLOTS) if (slots[i]) counts[i]++
        }
        return Result(used, excluded, counts)
    }

    /**
     * Up to [max] most frequent stretches, the most frequent first. A stretch extends around its
     * highest slot while the slots stay at 75% of it at least, up to 40 minutes, and stretches are
     * kept 20 minutes apart.
     */
    fun peaks(counts: IntArray, max: Int = 3): List<Peak> {
        val taken = BooleanArray(counts.size)
        val peaks = mutableListOf<Peak>()
        while (peaks.size < max) {
            val top = counts.indices.filter { !taken[it] && counts[it] > 0 }.maxByOrNull { counts[it] } ?: break
            var first = top
            var last = top
            val threshold = counts[top] * 0.75
            fun free(i: Int) = i in counts.indices && !taken[i] && counts[i] >= threshold
            while (last - first < 3) {
                val left = if (free(first - 1)) counts[first - 1] else -1
                val right = if (free(last + 1)) counts[last + 1] else -1
                if (left < 0 && right < 0) break
                if (left > right) first-- else last++
            }
            for (i in (first - 2)..(last + 2)) if (i in counts.indices) taken[i] = true
            peaks.add(Peak(first, last, counts[top]))
        }
        return peaks
    }

    /** Clock time at the start of a slot. */
    fun slotTime(slot: Int): String {
        val minutes = (ORIGIN_HOUR * 60 + slot * SLOT_MINUTES) % (24 * 60)
        return "%02d:%02d".format(minutes / 60, minutes % 60)
    }

    /** Slot starting at a full hour. */
    fun slotOfHour(hour: Int): Int = ((hour - ORIGIN_HOUR + 24) % 24) * 60 / SLOT_MINUTES
}
