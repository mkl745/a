package com.example.planner

import android.content.Context
import com.example.planner.core.model.Sort

/** Small typed wrapper around SharedPreferences. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("planner", Context.MODE_PRIVATE)

    enum class Theme(val key: String, val style: Int) {
        SYSTEM("system", R.style.AppTheme), LIGHT("light", R.style.AppTheme_Light), DARK("dark", R.style.AppTheme_Dark);

        companion object {
            fun fromKey(key: String?) = values().firstOrNull { it.key == key } ?: SYSTEM
        }
    }

    var theme: Theme
        get() = Theme.fromKey(sp.getString("theme", null))
        set(value) = sp.edit().putString("theme", value.key).apply()

    var sort: Sort
        get() = Sort.fromKey(sp.getString("sort", null))
        set(value) = sp.edit().putString("sort", value.key).apply()

    var lastFilter: String?
        get() = sp.getString("last_filter", null)
        set(value) = sp.edit().putString("last_filter", value).apply()

    var seeded: Boolean
        get() = sp.getBoolean("seeded", false)
        set(value) = sp.edit().putBoolean("seeded", value).apply()

    var swipeHintShown: Boolean
        get() = sp.getBoolean("swipe_hint", false)
        set(value) = sp.edit().putBoolean("swipe_hint", value).apply()
}
