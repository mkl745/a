package com.example.planner.core.service;

import com.example.planner.core.model.Stats;
import com.example.planner.core.model.Task;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure function from the task list to dashboard numbers (no Android dependencies, easy to test). */
public final class StatsCalculator {
    private StatsCalculator() {}

    public static Stats compute(List<Task> tasks, long today) {
        int done = 0, overdue = 0, dueToday = 0;
        int[] last7 = new int[7];
        Set<Long> completionDays = new HashSet<>();
        Map<String, Integer> openPerProject = new HashMap<>();

        for (Task t : tasks) {
            if (t.getDone()) {
                done++;
                Long day = t.getCompletedDay();
                if (day != null) {
                    completionDays.add(day);
                    long age = today - day;
                    if (age >= 0 && age < 7) last7[6 - (int) age]++;
                }
                continue;
            }
            Long due = t.getDueDay();
            if (due != null && due < today) overdue++;
            if (due != null && due == today) dueToday++;
            String project = t.getProjectName();
            if (project != null) {
                Integer n = openPerProject.get(project);
                openPerProject.put(project, n == null ? 1 : n + 1);
            }
        }

        // Streak: consecutive days, ending today (or yesterday, so it survives until midnight),
        // on which at least one task was completed.
        int streak = 0;
        long day = completionDays.contains(today) ? today : today - 1;
        while (completionDays.contains(day)) {
            streak++;
            day--;
        }

        String busiest = null;
        int best = 0;
        for (Map.Entry<String, Integer> e : openPerProject.entrySet()) {
            if (e.getValue() > best || (e.getValue() == best && busiest != null && e.getKey().compareToIgnoreCase(busiest) < 0)) {
                best = e.getValue();
                busiest = e.getKey();
            }
        }

        int total = tasks.size();
        float rate = total == 0 ? 0f : (float) done / total;
        return new Stats(total, total - done, done, overdue, dueToday, rate, streak, last7, busiest);
    }
}
