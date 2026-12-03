package com.example.planner.core.util

import android.content.res.Resources
import com.example.planner.core.R
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

object Dates {
    fun today(): Long = LocalDate.now().toEpochDay()

    fun toLocalDate(epochDay: Long): LocalDate = LocalDate.ofEpochDay(epochDay)

    /** "Today", "Tomorrow", "3 days overdue", "In 4 days" or a medium date for anything further. */
    fun relative(res: Resources, epochDay: Long, today: Long = today()): String {
        val delta = epochDay - today
        return when {
            delta == 0L -> res.getString(R.string.due_today)
            delta == 1L -> res.getString(R.string.due_tomorrow)
            delta == -1L -> res.getString(R.string.due_yesterday)
            delta < 0 -> res.getString(R.string.due_overdue_days, -delta)
            delta < 7 -> res.getString(R.string.due_in_days, delta)
            else -> format(epochDay)
        }
    }

    fun format(epochDay: Long): String =
        LocalDate.ofEpochDay(epochDay).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))

    /** Short weekday names for the last 7 days, oldest first ("Mo", "Tu", ...). */
    fun lastSevenDayLabels(today: Long = today()): Array<String> = Array(7) { i ->
        val d = LocalDate.ofEpochDay(today - 6 + i)
        d.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()).take(2)
    }
}
