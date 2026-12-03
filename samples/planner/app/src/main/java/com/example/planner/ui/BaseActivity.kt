package com.example.planner.ui

import android.app.Activity
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import com.example.planner.Prefs
import com.example.planner.core.repo.PlannerRepository

/**
 * Shared plumbing for every screen:
 *  - applies the theme chosen in Settings (and recreates when it changes),
 *  - pads the content for system bars / cutouts / keyboard (targetSdk 36 is edge-to-edge on Android 15+),
 *  - calls [refresh] on resume and whenever the repository reports a change.
 */
abstract class BaseActivity : Activity(), PlannerRepository.Listener {
    protected val repo: PlannerRepository by lazy { PlannerRepository.get(this) }
    protected val prefs: Prefs by lazy { Prefs(this) }
    private var appliedTheme: Prefs.Theme? = null
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedTheme = prefs.theme
        setTheme(appliedTheme!!.style)
        super.onCreate(savedInstanceState)
    }

    override fun setContentView(layoutResID: Int) {
        super.setContentView(layoutResID)
        val content = findViewById<View>(android.R.id.content)
        val root = (content as android.view.ViewGroup).getChildAt(0)
        Insets.padForSystemBars(root)
        if (parentActivityIntent != null) actionBar?.setDisplayHomeAsUpEnabled(true)
    }

    override fun onStart() {
        super.onStart()
        repo.addListener(this)
        started = true
    }

    override fun onResume() {
        super.onResume()
        if (appliedTheme != prefs.theme) { recreate(); return }
        refresh()
    }

    override fun onStop() {
        repo.removeListener(this)
        started = false
        super.onStop()
    }

    override fun onChanged() {
        if (started && !isFinishing) refresh()
    }

    /** Reload whatever the screen shows. Called on the main thread. */
    protected open fun refresh() {}

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { onNavigateUp(); return true }
        return super.onOptionsItemSelected(item)
    }
}
