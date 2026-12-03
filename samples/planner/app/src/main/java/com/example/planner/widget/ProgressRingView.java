package com.example.planner.widget;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.example.planner.R;

/** Circular progress indicator with the percentage in the middle. */
public class ProgressRingView extends View {
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private float progress;
    private float shown;
    private ValueAnimator animator;

    public ProgressRingView(Context context) {
        this(context, null);
    }

    public ProgressRingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.ProgressRingView);
        float width;
        try {
            ring.setColor(a.getColor(R.styleable.ProgressRingView_ringColor, 0xFFFF7043));
            track.setColor(a.getColor(R.styleable.ProgressRingView_trackColor, 0xFFE0E0E0));
            text.setColor(a.getColor(R.styleable.ProgressRingView_centerTextColor, 0xFF212121));
            width = a.getDimension(R.styleable.ProgressRingView_ringWidth, 8 * density);
        } finally {
            a.recycle();
        }
        for (Paint p : new Paint[] {track, ring}) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(width);
            p.setStrokeCap(Paint.Cap.ROUND);
        }
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
    }

    /** @param value 0..1 */
    public void setProgress(float value) {
        final float target = Math.max(0f, Math.min(1f, value));
        if (target == progress && animator == null) return;
        progress = target;
        setContentDescription(Math.round(target * 100) + "%");
        if (animator != null) animator.cancel();
        animator = ValueAnimator.ofFloat(shown, target);
        animator.setDuration(600);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                shown = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        animator.start();
    }

    public float getProgress() {
        return progress;
    }

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) animator.cancel();
        animator = null;
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float inset = ring.getStrokeWidth() / 2f + 1;
        float size = Math.min(getWidth() - getPaddingLeft() - getPaddingRight(), getHeight() - getPaddingTop() - getPaddingBottom());
        float l = getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight() - size) / 2f;
        float t = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom() - size) / 2f;
        oval.set(l + inset, t + inset, l + size - inset, t + size - inset);
        canvas.drawArc(oval, 0, 360, false, track);
        if (shown > 0f) canvas.drawArc(oval, -90, 360 * shown, false, ring);
        text.setTextSize(size * 0.24f);
        float y = oval.centerY() - (text.descent() + text.ascent()) / 2f;
        canvas.drawText(Math.round(shown * 100) + "%", oval.centerX(), y, text);
    }
}
