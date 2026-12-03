package com.example.planner.ui

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.planner.R

/** A snackbar-like bar built from framework views: a message, an optional action, auto-hide. */
class UndoBar(private val activity: Activity) {
    private val density = activity.resources.displayMetrics.density
    private val bar = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply { setColor(0xFF323232.toInt()); cornerRadius = 8 * density }
        elevation = 6 * density
        setPadding((16 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
        minimumHeight = (48 * density).toInt()
        visibility = View.GONE
        isClickable = true
    }
    private val message = TextView(activity).apply { setTextColor(0xFFFFFFFF.toInt()); textSize = 14f }
    private val action = Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
        setTextColor(activity.getColor(R.color.accent))
    }
    private val hide = Runnable { dismiss() }

    init {
        bar.addView(message, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(action, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        val margin = (12 * density).toInt()
        content.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM).apply { setMargins(margin, margin, margin, margin) })
        Insets.liftAboveSystemBars(bar, margin)
    }

    fun show(text: CharSequence, actionText: CharSequence? = null, onAction: (() -> Unit)? = null) {
        bar.removeCallbacks(hide)
        message.text = text
        if (actionText != null && onAction != null) {
            action.visibility = View.VISIBLE
            action.text = actionText
            action.setOnClickListener { dismiss(); onAction() }
        } else {
            action.visibility = View.GONE
        }
        if (bar.visibility != View.VISIBLE) {
            bar.visibility = View.VISIBLE
            bar.translationY = 80 * density
            bar.alpha = 0f
            bar.animate().translationY(0f).alpha(1f).setDuration(180).start()
        }
        bar.announceForAccessibility(text)
        bar.postDelayed(hide, if (onAction != null) 5000L else 2500L)
    }

    fun dismiss() {
        bar.removeCallbacks(hide)
        if (bar.visibility != View.VISIBLE) return
        bar.animate().translationY(80 * density).alpha(0f).setDuration(150).withEndAction { bar.visibility = View.GONE }.start()
    }
}
