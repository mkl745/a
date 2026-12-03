package com.example.hello

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        // targetSdk 35+ is drawn edge-to-edge on Android 15+: the system window insets handed to
        // the content (status bar + action bar) must be applied as padding, or the first lines
        // end up behind the app bar. On older releases these insets are already consumed (0).
        val root = findViewById<View>(R.id.root)
        val pad = root.paddingTop
        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(pad + insets.systemWindowInsetLeft, pad + insets.systemWindowInsetTop,
                pad + insets.systemWindowInsetRight, pad + insets.systemWindowInsetBottom)
            insets
        }
        val words = listOf("Kotlin", "Java", "D8").joinToString(" + ")
        findViewById<TextView>(R.id.text).text = "${BuildConfig.GREETING}\n$words\n${Greeter.greet(BuildConfig.VERSION_NAME)}"
    }
}
