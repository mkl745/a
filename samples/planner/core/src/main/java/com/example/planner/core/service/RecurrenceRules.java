package com.example.planner.core.service;

import com.example.planner.core.model.Recurrence;

import java.time.DayOfWeek;
import java.time.LocalDate;

/** Date arithmetic for repeating tasks. Dates are epoch days; java.time is available from API 26. */
public final class RecurrenceRules {
    private RecurrenceRules() {}

    /** The occurrence right after {@code epochDay}. */
    public static long next(long epochDay, Recurrence rule) {
        LocalDate d = LocalDate.ofEpochDay(epochDay);
        switch (rule) {
            case DAILY:
                return d.plusDays(1).toEpochDay();
            case WEEKDAYS: {
                LocalDate n = d.plusDays(1);
                while (n.getDayOfWeek() == DayOfWeek.SATURDAY || n.getDayOfWeek() == DayOfWeek.SUNDAY) {
                    n = n.plusDays(1);
                }
                return n.toEpochDay();
            }
            case WEEKLY:
                return d.plusWeeks(1).toEpochDay();
            case MONTHLY:
                // 31 Jan -> 28/29 Feb -> 28/29 Mar: LocalDate clamps to the month's last day.
                return d.plusMonths(1).toEpochDay();
            case NONE:
            default:
                return epochDay;
        }
    }

    /**
     * The first occurrence after both {@code epochDay} and {@code today}: completing a daily task
     * that is three days overdue schedules it for tomorrow, not for two days ago.
     */
    public static long nextAfter(long epochDay, Recurrence rule, long today) {
        if (rule == Recurrence.NONE) return epochDay;
        long n = next(epochDay, rule);
        int guard = 0;
        while (n <= today && guard++ < 5000) n = next(n, rule);
        return n;
    }
}
