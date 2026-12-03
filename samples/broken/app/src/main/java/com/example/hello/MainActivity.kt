package com.example.hello

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.missing)
        val x: Int = "s"
        val words = listOf("Kotlin", "Java", "D8").joinToString(" + ")
        findViewById<TextView>(R.id.text).text = "${BuildConfig.GREETING}\n$words\n${Greeter.greet(BuildConfig.VERSION_NAME)}"
    }
}
