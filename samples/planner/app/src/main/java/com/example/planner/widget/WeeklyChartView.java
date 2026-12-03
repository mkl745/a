package com.example.planner.widget;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import com.example.planner.R;

/** Bar chart of the last seven days; the last bar (today) uses the highlight color. */
public class WeeklyChartView extends View {
    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint highlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private int[] values = new int[7];
    private String[] labels = new String[] {"", "", "", "", "", "", ""};
    private float reveal = 1f;

    public WeeklyChartView(Context context) {
        this(context, null);
    }

    public WeeklyChartView(Context context, AttributeSet attrs) {
        super(context, attrs);
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.WeeklyChartView);
        try {
            barPaint.setColor(a.getColor(R.styleable.WeeklyChartView_barColor, 0xFF3949AB));
            highlightPaint.setColor(a.getColor(R.styleable.WeeklyChartView_highlightColor, 0xFFFF7043));
            int labelColor = a.getColor(R.styleable.WeeklyChartView_labelColor, 0xFF757575);
            labelPaint.setColor(labelColor);
            valuePaint.setColor(labelColor);
        } finally {
            a.recycle();
        }
        float sp = getResources().getDisplayMetrics().scaledDensity;
        labelPaint.setTextSize(12 * sp);
        labelPaint.setTextAlign(Paint.Align.CENTER);
        valuePaint.setTextSize(11 * sp);
        valuePaint.setTextAlign(Paint.Align.CENTER);
        valuePaint.setFakeBoldText(true);
    }

    /** @param values seven counts, oldest first. */
    public void setData(int[] values, String[] labels) {
        if (values.length != 7 || labels.length != 7) throw new IllegalArgumentException("need 7 values and labels");
        boolean changed = !java.util.Arrays.equals(this.values, values);
        this.values = values.clone();
        this.labels = labels.clone();
        StringBuilder description = new StringBuilder();
        for (int i = 0; i < 7; i++) description.append(labels[i]).append(' ').append(values[i]).append(i < 6 ? ", " : "");
        setContentDescription(description);
        if (changed) animateIn(); else invalidate();
    }

    private void animateIn() {
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(450);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                reveal = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        anim.start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = getResources().getDisplayMetrics().density;
        float left = getPaddingLeft(), right = getWidth() - getPaddingRight();
        float top = getPaddingTop() + valuePaint.getTextSize() + 4 * density;
        float bottom = getHeight() - getPaddingBottom() - labelPaint.getTextSize() - 6 * density;
        float slot = (right - left) / 7f;
        float barWidth = Math.min(slot * 0.55f, 28 * density);
        int max = 1;
        for (int v : values) max = Math.max(max, v);
        float radius = 6 * density;

        for (int i = 0; i < 7; i++) {
            float cx = left + slot * i + slot / 2f;
            float h = (bottom - top) * values[i] / max * reveal;
            float minH = values[i] > 0 ? 3 * density : 1 * density;
            rect.set(cx - barWidth / 2f, bottom - Math.max(h, minH), cx + barWidth / 2f, bottom);
            canvas.drawRoundRect(rect, radius, radius, i == 6 ? highlightPaint : barPaint);
            if (values[i] > 0) canvas.drawText(String.valueOf(values[i]), cx, rect.top - 4 * density, valuePaint);
            canvas.drawText(labels[i], cx, getHeight() - getPaddingBottom() - 2 * density, labelPaint);
        }
    }
}
