package com.guru.batteryoptimizer.fragments
import com.guru.batteryoptimizer.BuildConfig
import com.guru.batteryoptimizer.R
import com.guru.batteryoptimizer.MainActivity
import com.guru.batteryoptimizer.core.AppState
import com.guru.batteryoptimizer.core.applyDialogIcon
import com.guru.batteryoptimizer.core.attachMenu
import com.guru.batteryoptimizer.core.dismissDialogWithHook
import com.guru.batteryoptimizer.core.inflateDialogView
import com.guru.batteryoptimizer.core.isMonetActive
import com.guru.batteryoptimizer.core.menuProviderFor
import com.guru.batteryoptimizer.core.refreshSearchOnShow
import com.guru.batteryoptimizer.core.setupScrollIndicators
import com.guru.batteryoptimizer.core.styleDialog
import com.guru.batteryoptimizer.utils.fitDrawableToText
import com.guru.batteryoptimizer.utils.hideSearchResultsFromView
import com.guru.batteryoptimizer.utils.GuruFunctions
import com.guru.batteryoptimizer.utils.SearchableFragment
import com.guru.batteryoptimizer.utils.SearchItem
import com.guru.batteryoptimizer.utils.showSearchResultsInView
import com.guru.batteryoptimizer.widgets.CardItemView
import com.guru.batteryoptimizer.widgets.refreshSupportGroups
import com.guru.batteryoptimizer.widgets.semSetToolTipText
import com.guru.batteryoptimizer.widgets.SwitchItemView
import com.guru.batteryoptimizer.widgets.UpdatableWidget

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SeslProgressBar
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import org.json.JSONObject

class AboutGuru : Fragment(R.layout.about_guru_lay), SearchableFragment {
    private val viewScope get() = viewLifecycleOwner.lifecycleScope
    private val main     get() = requireActivity() as MainActivity
    private val appState get()  = main.appState
    private var iconPaletteApplied = false
    private var dialog:              AlertDialog? = null
    private var dialogScrollView:    NestedScrollView? = null
    private var searchContainerView: View? = null
    private var searchEmptyView:     AppCompatTextView? = null
    private lateinit var scrollView:           NestedScrollView
    private lateinit var appIconHeader:        AppCompatImageView
    private lateinit var github_sourcepage:    AppCompatImageButton
    private lateinit var github_developer:     AppCompatImageButton
    private lateinit var checkUpdate:          CardItemView
    private lateinit var checkUpdateWidget:    UpdatableWidget
    private lateinit var changelog:            CardItemView
    private lateinit var importSettings:       CardItemView
    private lateinit var exportSettings:       CardItemView
    private lateinit var importLauncher:       ActivityResultLauncher<Array<String>>
    private lateinit var exportLauncher:       ActivityResultLauncher<String>
    private lateinit var limitBackground:      SwitchItemView
    private lateinit var forceDoze:            SwitchItemView
    private lateinit var nsdOpt:               SwitchItemView
    private lateinit var resetSettings:        AppCompatButton
    private lateinit var guruFunctions:        GuruFunctions
    private companion object {
        val ABOUT_DIALOGS = setOf(
            AppState.FragmentDialog.ABOUT_INFO, AppState.FragmentDialog.CHANGELOG, AppState.FragmentDialog.LABS_WARNING,
            AppState.FragmentDialog.RESET, AppState.FragmentDialog.RESETTING, AppState.FragmentDialog.IMPORT_WARNING,
            AppState.FragmentDialog.IMPORT_ERROR, AppState.FragmentDialog.IMPORT_SUCESS, AppState.FragmentDialog.EXPORT_SUCESS
        )
        val BOOL_DEFAULTS = mapOf(
            "show_memory"           to true,
            "temp_fahrenheit_unit"  to false,
            "battapps_opt"          to true,
            "cachedapps_opt"        to true,
            "cpu_hotplug_opt"       to true,
            "power_effi_opt"        to true,
            "thermal_opt"           to true,
            "cpu_effiboost_opt"     to true,
            "gpu_effiboost_opt"     to true,
            "swap_opt"              to true,
            "storage_opt"           to true,
            "batteryprotect_opt"    to false,
            "frq_on"                to true,
            "volt_on"               to true,
            "limitprocess_opt"      to false,
            "forcedoze_opt"         to false,
            "nsd_opt"               to false
        )
        val VOLT_KEYS = listOf(
            "big_volt", "lit_volt", "g3d_volt", "mif_volt", "aud_volt", "cam_volt", "cp_volt",
            "disp_volt", "fsys0_volt", "int_volt", "intcam_volt", "iva_volt", "score_volt"
        )
        val INT_DEFAULTS = mapOf("batt_level" to 90, "frq_little" to 1690000, "frq_big" to 1690000) +
            VOLT_KEYS.associateWith { if (it == "cp_volt") 0 else -4 }
    }

    // ======= Lifecycle =======
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { handleImport(it) } }
        exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> uri?.let { handleExport(it) } }
    }
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        scrollView           = view.findViewById(R.id.scroll_view)
        appIconHeader        = view.findViewById(R.id.about_app_icon_header)
        view.findViewById<AppCompatTextView>(R.id.about_app_version_header).text = getString(R.string.about_appversion, BuildConfig.VERSION_NAME)
        view.findViewById<AppCompatTextView>(R.id.about_app_developer_header).text = getString(R.string.about_developer, "EliezerB03")
        github_sourcepage    = view.findViewById(R.id.github)
        github_developer     = view.findViewById(R.id.developer)
        checkUpdate          = view.findViewById(R.id.check_update)
        checkUpdateWidget    = view.findViewById(R.id.check_update_widget)
        checkUpdateWidget.onWidgetInflated = { applyDotsProgress(it as? SeslProgressBar) }
        changelog            = view.findViewById(R.id.changelog)
        importSettings       = view.findViewById(R.id.import_settings)
        exportSettings       = view.findViewById(R.id.export_settings)
        limitBackground      = view.findViewById(R.id.limitbackground_opt)
        forceDoze            = view.findViewById(R.id.forcedoze_opt)
        resetSettings        = view.findViewById(R.id.reset_settings)
        nsdOpt               = view.findViewById(R.id.nsd_opt)
        guruFunctions        = GuruFunctions(main.guru, requireContext())
        applyAppIcon()
        appState.attachScroll("about", scrollView)
        if (!isHidden) {
            requireActivity().invalidateOptionsMenu()
            main.updateTitle(getString(R.string.about_toolbartitle))
            attachMenu(menuProvider)
        }
        val setChecking = { checking: Boolean ->
            checkUpdate.isClickable = !checking
            checkUpdate.isFocusable = !checking
        }
        main.updater.onWidgetStateChanged = { state -> applyWidgetState(state) }
        main.updater.onCheckingStateChanged = setChecking
        applyWidgetState(appState.updaterWidgetState)
        setChecking(appState.updaterWidgetState == AppState.UpdaterWidgetState.CHECKING_UPDATE)
        setupViews()
        applySupport()
        fixSeparatorIcons(view)
        restoreDialogIfNeeded()
    }
    override fun onStart() {
        super.onStart()
        appState.restoreScroll("about")
    }
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            main.resetScroll(scrollView)
            main.removeMenuProvider(menuProvider)
        } else {
            applySupport()
            attachMenu(menuProvider)
            main.animateToolbar(false, getString(R.string.about_toolbartitle), 3)
            main.refreshSearchOnShow(this)
        }
    }
    override fun onResume() {
        super.onResume()
        if (isIconPaletteActive() != iconPaletteApplied) applyAppIcon()
    }
    override fun onStop() {
        super.onStop()
        appState.saveScroll("about")
    }
    override fun onDestroyView() {
        if (activity?.isChangingConfigurations == true) {
            dialog?.window?.setWindowAnimations(0)
            dialog?.dismiss()
        }
        super.onDestroyView()
        searchContainerView = null
        searchEmptyView     = null
        appState.fragmentDialogScrollY = dialogScrollView?.scrollY ?: appState.fragmentDialogScrollY
        appState.detachScroll("about", activity?.isChangingConfigurations == true)
        (activity as? MainActivity)?.updater?.onWidgetStateChanged = null
        (activity as? MainActivity)?.updater?.onCheckingStateChanged = null
        if (dialog?.isShowing != true && activity?.isChangingConfigurations != true && appState.fragmentDialog in ABOUT_DIALOGS) clearDialogState()
        dialog           = null
        dialogScrollView = null
    }

    // ======= Restore Dialog =======
    private fun restoreDialogIfNeeded() {
        if (dialog?.isShowing == true) return
        val scrollY = appState.fragmentDialogScrollY
        when (appState.fragmentDialog) {
            AppState.FragmentDialog.ABOUT_INFO      -> showInfoDialog(restoreScrollY = scrollY, isRestore = true)
            AppState.FragmentDialog.CHANGELOG       -> showChangelogDialog(restoreScrollY = scrollY, isRestore = true)
            AppState.FragmentDialog.LABS_WARNING    -> showWarningDialog(restoreScrollY = scrollY, isRestore = true)
            AppState.FragmentDialog.RESET           -> showResetDialog(restoreScrollY = scrollY, isRestore = true)
            AppState.FragmentDialog.RESETTING       -> showResettingDialog(restoreScrollY = scrollY, startReset = false, isRestore = true)
            AppState.FragmentDialog.IMPORT_WARNING  -> showImportWarningDialog(restoreScrollY = scrollY, isRestore = true)
            AppState.FragmentDialog.IMPORT_ERROR    -> showImportErrorDialog(restoreScrollY = scrollY, isRestore = true)
            AppState.FragmentDialog.IMPORT_SUCESS   -> showImportSuccessDialog(restoreScrollY = scrollY, isRestore = true)
            AppState.FragmentDialog.EXPORT_SUCESS   -> showExportSuccessDialog(restoreScrollY = scrollY, isRestore = true)
            else -> {}
        }
    }

    // ======= Dismiss Dialog (for Root Checker) =======
    fun dismissActiveDialog(onDismissed: (() -> Unit)? = null): Boolean =
        dismissDialogWithHook(dialog, onDismissed) { clearDialogState() }.also { dialog = null; dialogScrollView = null }

    // ======= Dialog Builder =======
    private fun clearDialogState() {
        appState.fragmentDialog        = AppState.FragmentDialog.NONE
        appState.fragmentDialogScrollY = 0
    }
    private class DialogParts(val builder: AlertDialog.Builder, val titleView: View, val messageView: View, val scrollView: NestedScrollView?)
    private fun prepareDialog(
        @StringRes title: Int, @DrawableRes icon: Int, @StringRes message: Int?, messageText: String? = null,
        paddingDp: Float = 8f, tintIcon: Boolean = true
    ): DialogParts {
        val builder     = AlertDialog.Builder(requireContext())
        val titleView   = inflateDialogView(builder, R.xml.dialog_icon_title)
        val titleText   = titleView.findViewById<AppCompatTextView>(R.id.dialog_title).apply { text = getString(title) }
        val messageView = inflateDialogView(builder, R.xml.dialog_message)
        messageView.findViewById<AppCompatTextView>(R.id.dialog_message).text = messageText ?: getString(message!!)
        applyDialogIcon(titleText, icon, tintIcon, paddingDp)
        return DialogParts(builder, titleView, messageView, setupScrollIndicators(messageView))
    }
    private fun AlertDialog.clearStateOnDismiss(state: AppState.FragmentDialog) {
        setOnDismissListener {
            if (isAdded && appState.fragmentDialog == state) clearDialogState()
        }
    }
    private fun presentDialog(d: AlertDialog, scrollView: NestedScrollView?, restoreScrollY: Int, isRestore: Boolean) {
        d.show()
        if (isRestore) d.window?.setWindowAnimations(R.style.DialogAnimationNoEnter)
        main.checks.attachFocusCheck(d)
        if (restoreScrollY > 0) scrollView?.post { scrollView.scrollTo(0, restoreScrollY) }
        dialogScrollView = scrollView
    }
    private fun showNotice(
        state: AppState.FragmentDialog, @StringRes title: Int, @StringRes message: Int?, @StringRes button: Int, @DrawableRes icon: Int,
        restoreScrollY: Int, isRestore: Boolean, messageText: String? = null, iconPaddingDp: Float = 8f, tintIcon: Boolean = true,
        cancelable: Boolean = true, onPositive: (() -> Unit)? = null
    ) {
        if (main.checks.lostRootDetected) return
        appState.fragmentDialog = state
        val p = prepareDialog(title, icon, message, messageText, iconPaddingDp, tintIcon)
        val d = p.builder
            .setCustomTitle(p.titleView)
            .setView(p.messageView)
            .setCancelable(cancelable)
            .setPositiveButton(getString(button)) { dlg, _ ->
                clearDialogState()
                dlg.dismiss()
                onPositive?.invoke()
            }
            .create()
        dialog = d
        d.styleDialog()
        if (!cancelable) d.setCanceledOnTouchOutside(false)
        d.clearStateOnDismiss(state)
        presentDialog(d, p.scrollView, restoreScrollY, isRestore)
    }
    private fun showConfirm(
        state: AppState.FragmentDialog, @StringRes title: Int, @DrawableRes icon: Int, @StringRes message: Int,
        @StringRes negative: Int, @StringRes positive: Int, restoreScrollY: Int, isRestore: Boolean,
        paddingDp: Float = 8f, tintIcon: Boolean = true, positiveColor: Int? = null, onConfirm: (AlertDialog?) -> Unit
    ) {
        if (main.checks.lostRootDetected) return
        appState.fragmentDialog = state
        val p = prepareDialog(title, icon, message, paddingDp = paddingDp, tintIcon = tintIcon)
        val d = p.builder
            .setCustomTitle(p.titleView)
            .setView(p.messageView)
            .setNegativeButton(getString(negative)) { dlg, _ ->
                clearDialogState()
                dlg.dismiss()
            }
            .setPositiveButton(getString(positive), null)
            .create()
        dialog = d
        d.styleDialog()
        d.setOnShowListener {
            if (!isAdded) return@setOnShowListener
            d.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
                positiveColor?.let { setTextColor(it) }
                setOnClickListener {
                    if (!isAdded) return@setOnClickListener
                    val current = dialog
                    clearDialogState()
                    dialog           = null
                    dialogScrollView = null
                    main.isBlocked = true
                    onConfirm(current)
                }
            }
        }
        d.clearStateOnDismiss(state)
        presentDialog(d, p.scrollView, restoreScrollY, isRestore)
    }
    private fun View.onTapUnlessDialog(action: () -> Unit) = setOnClickListener {
        if (dialog?.isShowing == true) return@setOnClickListener
        main.isBlocked = true
        action()
    }

    // ======= Menu Helper =======
    private val menuProvider = menuProviderFor({ main }, { dialog?.isShowing == true }) { showInfoDialog() }
    // ======= Info Dialog =======
    private fun showInfoDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showNotice(
        AppState.FragmentDialog.ABOUT_INFO, R.string.about_infotitle, R.string.about_infomsg,
        R.string.dialog_btn_ok, R.drawable.ic_dialog_info, restoreScrollY, isRestore
    )

    // ======= Changelog Dialog =======
    private fun showChangelogDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showNotice(
        AppState.FragmentDialog.CHANGELOG, R.string.about_changelogtitle, null,
        R.string.dialog_btn_close, R.drawable.ic_dialog_changelog, restoreScrollY, isRestore,
        messageText = """
            ⦁ Added customizable overlay window feature
            ⦁ Added Android 12 / One UI 4 support
            ⦁ Refactored and improved 'Battery optimizations mode on apps' option
            ⦁ Improved various checker for ROOT/Unsupported options or features
            ⦁ Various optimizations and bug fixes
        """.trimIndent()
    )

    // ======= Warning Dialog =======
    private fun showWarningDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showNotice(
        AppState.FragmentDialog.LABS_WARNING, R.string.about_labs_warningtitle, R.string.about_labs_warningmsg,
        R.string.dialog_btn_ok, R.drawable.ic_dialog_warning, restoreScrollY, isRestore, iconPaddingDp = 10f
    )

    // ======= Reset Dialog =======
    private fun showResetDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showConfirm(
        AppState.FragmentDialog.RESET, R.string.about_resettitle, R.drawable.ic_dialog_reset, R.string.about_resetmsg,
        R.string.dialog_btn_close, R.string.about_reset_btn_confirm, restoreScrollY, isRestore,
        paddingDp = 10f, tintIcon = false, positiveColor = ContextCompat.getColor(requireContext(), android.R.color.holo_red_light)
    ) {
        it?.dismiss()
        showResettingDialog()
    }

    // ======= Resetting Dialog =======
    private fun showResettingDialog(restoreScrollY: Int = 0, startReset: Boolean = true, isRestore: Boolean = false) {
        if (main.checks.lostRootDetected || dialog?.isShowing == true) return
        appState.fragmentDialog = AppState.FragmentDialog.RESETTING
        val builder     = AlertDialog.Builder(requireContext())
        val titleView   = inflateDialogView(builder, R.xml.dialog_loading_title)
        titleView.findViewById<AppCompatTextView>(R.id.dialog_title).text = getString(R.string.about_resettingtitle)
        applyDotsProgress(titleView.findViewById(R.id.dialog_loading_progress))
        val messageView = inflateDialogView(builder, R.xml.dialog_message)
        messageView.findViewById<AppCompatTextView>(R.id.dialog_message).text = getString(R.string.about_resettingmsg)
        val scrollView  = setupScrollIndicators(messageView)
        val d = builder
            .setCustomTitle(titleView)
            .setView(messageView)
            .setCancelable(false)
            .create()
        dialog = d
        d.styleDialog()
        d.setCanceledOnTouchOutside(false)
        presentDialog(d, scrollView, restoreScrollY, isRestore)
        main.isBlocked = true
        if (startReset) main.guru.resetToDefault()
    }

    // ======= Import Warning Dialog =======
    private fun showImportWarningDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showConfirm(
        AppState.FragmentDialog.IMPORT_WARNING, R.string.about_import_warningtitle, R.drawable.ic_dialog_update, R.string.about_import_warningmsg,
        R.string.dialog_btn_cancel, R.string.about_import_warning_btn_import, restoreScrollY, isRestore
    ) {
        importLauncher.launch(arrayOf("application/octet-stream", "*/*"))
        it?.dismiss()
    }

    // ======= Import Error =======
    private fun showImportErrorDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showNotice(
        AppState.FragmentDialog.IMPORT_ERROR, R.string.about_import_errortitle, R.string.about_import_errormsg,
        R.string.dialog_btn_close, R.drawable.ic_dialog_error, restoreScrollY, isRestore, tintIcon = false
    )
    // ======= Import Success =======
    private fun showImportSuccessDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showNotice(
        AppState.FragmentDialog.IMPORT_SUCESS, R.string.about_import_successtitle, R.string.about_import_successmsg,
        R.string.about_btn_restart, R.drawable.ic_dialog_info, restoreScrollY, isRestore,
        cancelable = false, onPositive = { main.guru.restartApp() }
    )
    // ======= Export Success Dialogs =======
    private fun showExportSuccessDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) = showNotice(
        AppState.FragmentDialog.EXPORT_SUCESS, R.string.about_export_successtitle, R.string.about_export_successmsg,
        R.string.dialog_btn_ok, R.drawable.ic_dialog_info, restoreScrollY, isRestore
    )

    // ======= Setup =======
    private fun applySupport() {
        val root = view ?: return
        listOf(R.id.limitbackground_opt to "limitprocess_opt", R.id.forcedoze_opt to "forcedoze_opt", R.id.nsd_opt to "nsd_opt")
            .forEach { (id, key) -> root.findViewById<View>(id)?.visibility = if (guruFunctions.isSupported(key)) View.VISIBLE else View.GONE }
        root.refreshSupportGroups()
    }
    private fun io(block: suspend GuruFunctions.() -> Unit) { viewScope.launch(Dispatchers.IO) { guruFunctions.block() } }
    private fun bindSwitch(item: SwitchItemView, key: String, onChange: (Boolean) -> Unit) {
        item.onCheckedChangedListener = null
        item.isChecked = guruFunctions.getBool(key, false)
        item.onCheckedChangedListener = { _, checked -> onChange(checked) }
    }
    private fun warnIfEnabled(checked: Boolean) {
        if (checked && dialog?.isShowing != true) {
            main.isBlocked = true
            showWarningDialog()
        }
    }
    private fun openUrl(url: String) = startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    private fun setupViews() {
        github_sourcepage.setOnClickListener { openUrl("https://github.com/EliezerB03/Battery-GURU-Optimizer?tab=readme-ov-file#%E3%85%A4") }
        github_developer.setOnClickListener { openUrl("https://github.com/EliezerB03") }
        github_sourcepage.semSetToolTipText(getString(R.string.about_githubsummary))
        github_developer.semSetToolTipText(getString(R.string.about_developersummary))
        checkUpdate.setOnClickListener { main.updater.checkForUpdates() }
        changelog.onTapUnlessDialog { showChangelogDialog() }
        importSettings.onTapUnlessDialog { showImportWarningDialog() }
        exportSettings.onTapUnlessDialog { exportLauncher.launch("bg-settings.bgs") }
        bindSwitch(limitBackground, "limitprocess_opt") { checked -> warnIfEnabled(checked); io { applyLimitBackground(checked) } }
        bindSwitch(forceDoze,       "forcedoze_opt")    { checked -> warnIfEnabled(checked); io { applyForceDoze(checked) } }
        bindSwitch(nsdOpt,          "nsd_opt")          { checked -> io { applyNSDOpt(checked) } }
        resetSettings.onTapUnlessDialog { showResetDialog() }
    }

    // ======= Helpers =======
    private fun isIconPaletteActive(): Boolean = requireContext().isMonetActive() && Settings.System.getInt(requireContext().contentResolver, "colortheme_app_icon", 0) == 1
    private fun applyDotsProgress(bar: SeslProgressBar?) { if (requireContext().isMonetActive()) bar?.indeterminateDrawable = ContextCompat.getDrawable(requireContext(), R.drawable.progress_dots_monet) }
    private fun applyAppIcon() {
        val palette = isIconPaletteActive()
        iconPaletteApplied = palette
        val ctx  = requireContext()
        val original = ContextCompat.getDrawable(ctx, R.mipmap.ic_launcher) ?: return
        val mono = if (palette) (original as? AdaptiveIconDrawable)?.monochrome?.mutate() else null
        val base = if (mono != null) {
            val night = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val bg = ContextCompat.getColor(ctx, if (night) android.R.color.system_accent1_500 else android.R.color.system_accent1_400)
            val fg = ContextCompat.getColor(ctx, if (night) android.R.color.system_accent1_1000 else android.R.color.system_accent1_0)
            mono.setTint(fg)
            AdaptiveIconDrawable(ColorDrawable(bg), mono)
        } else original
        val layers = listOfNotNull(base, ContextCompat.getDrawable(ctx, R.drawable.embo_shadow_app), ContextCompat.getDrawable(ctx, R.drawable.embo_highlight_app))
        appIconHeader.setImageDrawable(LayerDrawable(layers.toTypedArray()))
    }
    private fun applyWidgetState(state: AppState.UpdaterWidgetState) {
        val (layout, summary) = when (state) {
            AppState.UpdaterWidgetState.CHECKING_UPDATE  -> R.drawable.widget_check_progress  to R.string.updater_widget_checkingupdate
            AppState.UpdaterWidgetState.UP_TO_DATE       -> R.drawable.widget_check_mark      to R.string.updater_widget_uptodate
            AppState.UpdaterWidgetState.UPDATE_AVAILABLE -> R.drawable.widget_check_available to R.string.updater_widget_updateavailable
            AppState.UpdaterWidgetState.INSTALL_UPDATE   -> R.drawable.widget_check_available to R.string.updater_widget_installupdate
            AppState.UpdaterWidgetState.CONNECTION_ERROR -> R.drawable.widget_check_error     to R.string.updater_widget_connectionerror
            AppState.UpdaterWidgetState.NONE -> {
                checkUpdateWidget.showWidget = false
                return
            }
        }
        checkUpdateWidget.showWidget = true
        checkUpdateWidget.setWidgetLayoutResource(layout)
        checkUpdate.summary = getString(summary)
    }
    private fun fixSeparatorIcons(view: View) {
        listOf(R.id.sep_updates, R.id.sep_importexport, R.id.sep_labs)
            .forEach { id -> view.findViewById<AppCompatTextView>(id)?.fitDrawableToText(extraDp = 8f) }
    }

    // ======= Import/Export Function =======
    private fun getFileInfo(uri: Uri): Pair<String?, Long> =
        requireContext().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) to (if (cursor.isNull(1)) -1L else cursor.getLong(1)) else null to -1L
        } ?: (null to -1L)
    private fun handleImport(uri: Uri) {
        try {
            val (fileName, fileSize) = getFileInfo(uri)
            require(fileName?.endsWith(".bgs", ignoreCase = true) == true && fileSize in 0..2L * 1024 * 1024)
            val bytes = requireContext().contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Cannot read file")
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            val requiredInts = listOf("batt_level", "frq_little", "frq_big")
            require((BOOL_DEFAULTS.keys + requiredInts).all { json.has(it) })
            requireContext().getSharedPreferences("guru_settings", Context.MODE_PRIVATE).edit().apply {
                BOOL_DEFAULTS.keys.forEach { key -> putBoolean(key, json.getBoolean(key)) }
                requiredInts.forEach { key -> putInt(key, json.getInt(key)) }
                VOLT_KEYS.forEach { key -> if (json.has(key)) putInt(key, json.getInt(key)) }
            }.apply()
            showImportSuccessDialog()
        } catch (_: Exception) { showImportErrorDialog() }
    }
    private fun handleExport(uri: Uri) {
        try {
            val prefs = requireContext().getSharedPreferences("guru_settings", Context.MODE_PRIVATE)
            val json = JSONObject()
            BOOL_DEFAULTS.forEach { (key, default) -> json.put(key, prefs.getBoolean(key, default)) }
            INT_DEFAULTS.forEach  { (key, default) -> json.put(key, prefs.getInt(key, default))     }
            requireContext().contentResolver.openOutputStream(uri)?.use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
            showExportSuccessDialog()
        } catch (_: Exception) {}
    }

    // ======= Search Results Function =======
    override fun showSearchResults(results: List<SearchItem>, isInitialState: Boolean) {
        if (!isAdded) return
        val result = showSearchResultsInView(results, searchContainerView, searchEmptyView, isInitialState)
        searchContainerView = result.first
        searchEmptyView     = result.second
    }
    override fun hideSearchResults() {
        if (!isAdded) return
        hideSearchResultsFromView(searchContainerView, searchEmptyView)
        searchContainerView = null
        searchEmptyView     = null
    }
}
