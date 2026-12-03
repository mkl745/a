package com.example.planner.ui

import android.view.View
import android.view.ViewGroup

object Insets {
    /**
     * Keeps [view]'s own padding and adds the system window insets on top of it. With an action bar
     * in edge-to-edge mode the top inset already includes the bar's height; the bottom inset includes
     * the navigation bar and, while it is open, the keyboard.
     */
    fun padForSystemBars(view: View) {
        val l = view.paddingLeft
        val t = view.paddingTop
        val r = view.paddingRight
        val b = view.paddingBottom
        view.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(l + insets.systemWindowInsetLeft, t + insets.systemWindowInsetTop,
                r + insets.systemWindowInsetRight, b + insets.systemWindowInsetBottom)
            insets
        }
        if (view is ViewGroup) view.clipToPadding = false
        view.requestApplyInsets()
    }

    /** Moves a bottom-anchored overlay above the navigation bar / keyboard. */
    fun liftAboveSystemBars(view: View, baseMargin: Int) {
        view.setOnApplyWindowInsetsListener { v, insets ->
            val lp = v.layoutParams as ViewGroup.MarginLayoutParams
            @Suppress("DEPRECATION")
            lp.bottomMargin = baseMargin + insets.systemWindowInsetBottom
            lp.leftMargin = baseMargin + insets.systemWindowInsetLeft
            lp.rightMargin = baseMargin + insets.systemWindowInsetRight
            v.layoutParams = lp
            insets
        }
        view.requestApplyInsets()
    }
}
