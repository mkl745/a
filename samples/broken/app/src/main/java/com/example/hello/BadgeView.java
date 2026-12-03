package com.example.hello;

import android.content.Context;
import android.content.res.TypedArray;
import android.util.AttributeSet;
import android.widget.TextView;

public class BadgeView extends TextView {
    public BadgeView(Context context, AttributeSet attrs) {
        super(context, attrs);
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.BadgeView);
        try {
            setText(a.getString(R.styleable.BadgeView_badgeText));
            setTextColor(a.getColor(R.styleable.BadgeView_badgeColor, 0xFF000000));
        } finally {
            a.recycle();
        }
    }
}
