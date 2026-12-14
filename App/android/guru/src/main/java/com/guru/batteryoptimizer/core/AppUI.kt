package com.guru.batteryoptimizer.core
import com.guru.batteryoptimizer.MainActivity
import com.guru.batteryoptimizer.R
import com.guru.batteryoptimizer.utils.SearchableFragment
import com.guru.batteryoptimizer.utils.SearchManager

import android.app.Activity
import android.app.Application
import android.content.Context
import android.provider.Settings
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.core.view.MenuProvider
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment

// Dark/Light Theme Behavior
class AppUI : Application() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }
}

// ======= Shared Fragment Helpers =======
fun Context.isMonetActive(): Boolean = !Settings.Secure.getString(contentResolver, "theme_customization_overlay_packages").isNullOrEmpty()
fun AlertDialog.styleDialog() {
    seslSetBackgroundBlurEnabled(true)
    window?.setBackgroundDrawableResource(androidx.appcompat.R.drawable.sesl_dialog_inset_background)
}
fun Fragment.inflateDialogView(builder: AlertDialog.Builder, layout: Int): View =
    layoutInflater.cloneInContext(builder.context).inflate(layout, null)
fun Activity.inflateDialogView(builder: AlertDialog.Builder, layout: Int): View =
    layoutInflater.cloneInContext(builder.context).inflate(layout, null)
fun applyDialogIcon(context: Context, titleText: AppCompatTextView, drawableRes: Int, tint: Boolean = true, paddingDp: Float = 8f) {
    ContextCompat.getDrawable(context, drawableRes)?.let { drawable ->
        val fm       = titleText.paint.fontMetricsInt
        val baseSize = (-fm.ascent + fm.descent) + fm.leading
        val size     = (baseSize * 1.2f).toInt()
        val offsetV  = (size - baseSize) / 2
        drawable.setBounds(0, -offsetV, size, size - offsetV)
        if (tint) drawable.setTint(titleText.currentTextColor)
        titleText.setCompoundDrawablesRelative(drawable, null, null, null)
        titleText.compoundDrawablePadding = (paddingDp * context.resources.displayMetrics.density).toInt()
    }
}
fun Fragment.applyDialogIcon(titleText: AppCompatTextView, drawableRes: Int, tint: Boolean = true, paddingDp: Float = 8f) =
    applyDialogIcon(requireContext(), titleText, drawableRes, tint, paddingDp)
fun setupScrollIndicators(messageView: View): NestedScrollView? {
    val scrollView      = messageView.findViewById<NestedScrollView>(R.id.dialog_scroll) ?: return null
    val indicatorTop    = messageView.findViewById<View>(R.id.scrollIndicatorUp)
    val indicatorBottom = messageView.findViewById<View>(R.id.scrollIndicatorDown)
    fun update() {
        indicatorTop.visibility    = if (scrollView.canScrollVertically(-1)) View.VISIBLE else View.GONE
        indicatorBottom.visibility = if (scrollView.canScrollVertically(1))  View.VISIBLE else View.GONE
    }
    scrollView.post { update() }
    scrollView.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, _, _, _ -> update() })
    return scrollView
}
fun dismissDialogWithHook(dialog: AlertDialog?, onDismissed: (() -> Unit)?, clearState: () -> Unit): Boolean {
    val wasShowing = dialog?.isShowing == true
    if (wasShowing && onDismissed != null) {
        dialog.setOnDismissListener {
            clearState()
            onDismissed()
        }
    }
    dialog?.dismiss()
    return wasShowing
}
fun Fragment.attachMenu(provider: MenuProvider) {
    val host = requireActivity()
    host.removeMenuProvider(provider)
    host.addMenuProvider(provider, viewLifecycleOwner)
}
fun menuProviderFor(main: () -> MainActivity, isDialogShowing: () -> Boolean, showInfo: () -> Unit): MenuProvider = object : MenuProvider {
    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) { menuInflater.inflate(R.menu.header_buttons, menu) }
    override fun onMenuItemSelected(menuItem: MenuItem): Boolean = when (menuItem.itemId) {
        R.id.search_fragment -> { main().showSearchDialog(); true }
        R.id.info_fragment -> {
            if (!isDialogShowing()) {
                main().isBlocked = true
                showInfo()
            }
            true
        }
        else -> false
    }
}
fun MainActivity.refreshSearchOnShow(fragment: SearchableFragment) {
    if (!appState.isSearchModeActive) return
    val query = appState.searchQuery
    if (query.isBlank()) fragment.showSearchResults(emptyList(), isInitialState = true)
    else fragment.showSearchResults(SearchManager.search(query))
}
