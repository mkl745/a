package com.example.planner.widget;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.AdapterView;
import android.widget.ListView;

/**
 * Horizontal swipe gestures for ListView rows (the framework has no ItemTouchHelper).
 * A row dragged past a third of its width, or flung, is animated off-screen and reported.
 */
public final class SwipeHelper implements View.OnTouchListener {
    public interface Callback {
        boolean canSwipe(int position);

        /** @param toRight true for a swipe towards the end (right in LTR). */
        void onSwiped(int position, boolean toRight);
    }

    private final ListView list;
    private final Callback callback;
    private final int slop;
    private final int minFling;
    private final int maxFling;
    private final long animTime;

    private float downX;
    private float downY;
    private int downPosition = AdapterView.INVALID_POSITION;
    private View downView;
    private boolean swiping;
    private VelocityTracker velocity;

    private SwipeHelper(ListView list, Callback callback) {
        this.list = list;
        this.callback = callback;
        ViewConfiguration vc = ViewConfiguration.get(list.getContext());
        slop = vc.getScaledTouchSlop();
        minFling = vc.getScaledMinimumFlingVelocity() * 8;
        maxFling = vc.getScaledMaximumFlingVelocity();
        animTime = list.getResources().getInteger(android.R.integer.config_shortAnimTime);
    }

    public static SwipeHelper attach(ListView list, Callback callback) {
        SwipeHelper helper = new SwipeHelper(list, callback);
        list.setOnTouchListener(helper);
        return helper;
    }

    @Override
    public boolean onTouch(View v, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = event.getRawX();
                downY = event.getRawY();
                downPosition = list.pointToPosition((int) event.getX(), (int) event.getY());
                downView = null;
                if (downPosition != AdapterView.INVALID_POSITION && callback.canSwipe(downPosition)) {
                    downView = list.getChildAt(downPosition - list.getFirstVisiblePosition());
                    velocity = VelocityTracker.obtain();
                    velocity.addMovement(event);
                }
                return false;
            }
            case MotionEvent.ACTION_MOVE: {
                if (downView == null || velocity == null) return false;
                velocity.addMovement(event);
                float dx = event.getRawX() - downX;
                float dy = event.getRawY() - downY;
                if (!swiping && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                    swiping = true;
                    list.requestDisallowInterceptTouchEvent(true);
                    MotionEvent cancel = MotionEvent.obtain(event);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    list.onTouchEvent(cancel);
                    cancel.recycle();
                }
                if (swiping) {
                    downView.setTranslationX(dx);
                    downView.setAlpha(Math.max(0.25f, 1f - Math.abs(dx) / downView.getWidth()));
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_UP: {
                if (!swiping || downView == null || velocity == null) {
                    reset();
                    return false;
                }
                velocity.addMovement(event);
                velocity.computeCurrentVelocity(1000, maxFling);
                float dx = event.getRawX() - downX;
                float vx = velocity.getXVelocity();
                boolean dismiss = Math.abs(dx) > downView.getWidth() / 3f
                        || (Math.abs(vx) > minFling && Math.signum(vx) == Math.signum(dx));
                final View view = downView;
                final int position = downPosition;
                final boolean toRight = dx > 0;
                if (dismiss) {
                    view.animate().translationX(toRight ? view.getWidth() : -view.getWidth()).alpha(0f)
                            .setDuration(animTime).setListener(new AnimatorListenerAdapter() {
                                @Override
                                public void onAnimationEnd(Animator animation) {
                                    view.animate().setListener(null);
                                    boolean rtl = list.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                                    callback.onSwiped(position, rtl != toRight);
                                }
                            });
                } else {
                    view.animate().translationX(0f).alpha(1f).setDuration(animTime).setListener(null);
                }
                reset();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                if (downView != null) downView.animate().translationX(0f).alpha(1f).setDuration(animTime).setListener(null);
                reset();
                return false;
            }
            default:
                return false;
        }
    }

    private void reset() {
        if (velocity != null) velocity.recycle();
        velocity = null;
        downView = null;
        downPosition = AdapterView.INVALID_POSITION;
        swiping = false;
    }
}
