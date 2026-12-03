package com.example.planner.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Paint;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.TextView;

import com.example.planner.R;
import com.example.planner.core.model.Recurrence;
import com.example.planner.core.model.Task;
import com.example.planner.core.util.Dates;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Shows tasks as cards: priority strip, check box, title, due date / repeat / tags, project chip. */
public class TaskAdapter extends BaseAdapter {
    public interface OnToggleListener {
        void onToggle(Task task, boolean done);
    }

    private final LayoutInflater inflater;
    private final Resources res;
    private final OnToggleListener toggleListener;
    private final int overdueColor;
    private final int secondaryColor;
    private List<Task> tasks = Collections.emptyList();
    private long today = Dates.INSTANCE.today();

    public TaskAdapter(Context context, OnToggleListener toggleListener) {
        this.inflater = LayoutInflater.from(context);
        this.res = context.getResources();
        this.toggleListener = toggleListener;
        this.overdueColor = context.getColor(com.example.planner.core.R.color.priority_urgent);
        android.content.res.TypedArray a = context.obtainStyledAttributes(new int[] {android.R.attr.textColorSecondary});
        this.secondaryColor = a.getColor(0, 0xFF757575);
        a.recycle();
    }

    public void setTasks(List<Task> tasks) {
        this.tasks = new ArrayList<Task>(tasks);
        this.today = Dates.INSTANCE.today();
        notifyDataSetChanged();
    }

    public List<Task> getTasks() {
        return Collections.unmodifiableList(tasks);
    }

    @Override
    public int getCount() {
        return tasks.size();
    }

    @Override
    public Task getItem(int position) {
        return tasks.get(position);
    }

    @Override
    public long getItemId(int position) {
        return tasks.get(position).getId();
    }

    @Override
    public boolean hasStableIds() {
        return true;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        View view = convertView;
        Holder h;
        if (view == null) {
            view = inflater.inflate(R.layout.item_task, parent, false);
            h = new Holder(view);
            view.setTag(h);
        } else {
            h = (Holder) view.getTag();
        }
        // Rows may be recycled mid-swipe.
        view.setTranslationX(0f);
        view.setAlpha(1f);

        final Task task = tasks.get(position);
        h.priority.setBackgroundColor(res.getColor(task.getPriority().getColorRes(), null));
        h.title.setText(task.getTitle());
        if (task.getDone()) {
            h.title.setPaintFlags(h.title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            h.title.setAlpha(0.6f);
        } else {
            h.title.setPaintFlags(h.title.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
            h.title.setAlpha(1f);
        }

        String meta = buildMeta(task);
        h.meta.setText(meta);
        h.meta.setVisibility(meta.isEmpty() ? View.GONE : View.VISIBLE);
        h.meta.setTextColor(task.isOverdue(today) ? overdueColor : secondaryColor);

        String project = task.getProjectName();
        if (project == null) {
            h.project.setVisibility(View.GONE);
        } else {
            h.project.setVisibility(View.VISIBLE);
            h.project.setText(project);
            Integer color = task.getProjectColor();
            h.project.setBackgroundTintList(color == null ? null : ColorStateList.valueOf((color & 0x00FFFFFF) | 0x44000000));
        }

        h.done.setOnCheckedChangeListener(null);
        h.done.setChecked(task.getDone());
        h.done.setContentDescription(task.getTitle());
        h.done.setOnCheckedChangeListener((button, checked) -> {
            if (toggleListener != null) toggleListener.onToggle(task, checked);
        });
        return view;
    }

    private String buildMeta(Task task) {
        StringBuilder sb = new StringBuilder();
        Long due = task.getDueDay();
        if (due != null) sb.append(Dates.INSTANCE.relative(res, due, today));
        if (task.getRecurrence() != Recurrence.NONE) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append("\u21bb ").append(res.getString(task.getRecurrence().getLabelRes()));
        }
        for (String tag : task.getTags()) {
            sb.append(sb.length() > 0 ? "  " : "").append('#').append(tag);
        }
        if (sb.length() == 0 && !task.getNotes().isEmpty()) {
            String firstLine = task.getNotes().split("\n", 2)[0];
            sb.append(firstLine);
        }
        return sb.toString();
    }

    private static final class Holder {
        final View priority;
        final CheckBox done;
        final TextView title;
        final TextView meta;
        final TextView project;

        Holder(View v) {
            priority = v.findViewById(R.id.priority);
            done = v.findViewById(R.id.done);
            title = v.findViewById(R.id.title);
            meta = v.findViewById(R.id.meta);
            project = v.findViewById(R.id.project);
        }
    }
}
