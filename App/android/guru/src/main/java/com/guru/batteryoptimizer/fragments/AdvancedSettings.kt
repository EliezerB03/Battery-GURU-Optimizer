package com.guru.batteryoptimizer.fragments
import com.guru.batteryoptimizer.R
import com.guru.batteryoptimizer.MainActivity
import com.guru.batteryoptimizer.core.AppState
import com.guru.batteryoptimizer.core.applyDialogIcon
import com.guru.batteryoptimizer.core.attachMenu
import com.guru.batteryoptimizer.core.dismissDialogWithHook
import com.guru.batteryoptimizer.utils.fitDrawableToText
import com.guru.batteryoptimizer.utils.hideSearchResultsFromView
import com.guru.batteryoptimizer.utils.GuruFunctions
import com.guru.batteryoptimizer.utils.GuruFunctions.Fmt.fmt
import com.guru.batteryoptimizer.core.inflateDialogView
import com.guru.batteryoptimizer.core.menuProviderFor
import com.guru.batteryoptimizer.core.refreshSearchOnShow
import com.guru.batteryoptimizer.core.setupScrollIndicators
import com.guru.batteryoptimizer.core.styleDialog
import com.guru.batteryoptimizer.utils.SearchableFragment
import com.guru.batteryoptimizer.utils.SearchItem
import com.guru.batteryoptimizer.utils.showSearchResultsInView
import com.guru.batteryoptimizer.widgets.CardItemView
import com.guru.batteryoptimizer.widgets.refreshSupportGroups
import com.guru.batteryoptimizer.widgets.SeekBarPlus
import com.guru.batteryoptimizer.widgets.SwitchItemView

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageButton
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatSpinner
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SeslSeekBar
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.reflect.view.SeslHapticFeedbackConstantsReflector
import kotlinx.coroutines.*

class AdvancedSettings : Fragment(R.layout.advanced_settings_lay), SearchableFragment {
    private val seekBarTickMark by lazy { AppCompatResources.getDrawable(requireContext(), androidx.appcompat.R.drawable.sesl_level_seekbar_tick_mark) }
    private data class SeekBarGroup(
        val seekBar: SeekBarPlus, val tvTitle: AppCompatTextView, val tvPercent: AppCompatTextView, val btnDown: ImageButton,
        val btnUp: ImageButton, val voltKey: String, val defaultProgress: Int = 4
    )
    private val litValues = arrayOf(455000,598000,715000,832000,949000,1053000,1248000,1456000,1690000,1794000)
    private val bigValues = arrayOf(650000,741000,858000,962000,1066000,1170000,1261000,1469000,1586000,1690000,1794000,1924000,2002000,2106000,2314000,2652000,2704000)
    private val viewScope get() = viewLifecycleOwner.lifecycleScope
    private val main      get() = requireActivity() as MainActivity
    private val appState  get() = main.appState
    private val hapticCursorMove by lazy {
        @SuppressLint("RestrictedApi")
        SeslHapticFeedbackConstantsReflector.semGetVibrationIndex(41)
    }
    private var longPressJob:        Job? = null
    private var dialog:              AlertDialog? = null
    private var dialogScrollView:    NestedScrollView? = null
    private var searchContainerView: View? = null
    private var searchEmptyView:     AppCompatTextView? = null
    private lateinit var scrollView:        NestedScrollView
    private lateinit var groups:            List<SeekBarGroup>
    private lateinit var litFreqItem:       CardItemView
    private lateinit var bigFreqItem:       CardItemView
    private lateinit var spinnerLitFreq:    AppCompatSpinner
    private lateinit var spinnerBigFreq:    AppCompatSpinner
    private lateinit var guruFunctions:     GuruFunctions
    private lateinit var switchFreqs:       SwitchItemView
    private lateinit var switchUv:          SwitchItemView
    private lateinit var litEntries:        Array<String>
    private lateinit var bigEntries:        Array<String>

    // ======= Lifecycle =======
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        scrollView      = view.findViewById(R.id.scroll_view)
        switchFreqs     = view.findViewById(R.id.switch_freqs)
        switchUv        = view.findViewById(R.id.switch_uv)
        litFreqItem     = view.findViewById(R.id.lit_freq)
        bigFreqItem     = view.findViewById(R.id.big_freq)
        spinnerLitFreq  = view.findViewById(R.id.spinner_lit_freq)
        spinnerBigFreq  = view.findViewById(R.id.spinner_big_freq)
        litEntries      = litValues.map { "${(it / 1000).fmt()} MHz" }.toTypedArray()
        bigEntries      = bigValues.map { "${(it / 1000).fmt()} MHz" }.toTypedArray()
        guruFunctions   = GuruFunctions(main.guru, requireContext())
        setupFreqSpinner(spinnerLitFreq, litFreqItem, litValues, litEntries, "frq_little") { hz -> io { applyLitFreq(hz) } }
        setupFreqSpinner(spinnerBigFreq, bigFreqItem, bigValues, bigEntries, "frq_big") { hz -> io { applyBigFreq(hz) } }
        fun sb(id: Int)  = view.findViewById<SeekBarPlus>(id)
        fun tv(id: Int)  = view.findViewById<AppCompatTextView>(id)
        fun btn(id: Int) = view.findViewById<ImageButton>(id)
        groups = listOf(
            SeekBarGroup(sb(R.id.seekBarBigVolt),    tv(R.id.tvBigVoltTitle),    tv(R.id.tvBigVoltPercent),    btn(R.id.tvBigVoltDown),    btn(R.id.tvBigVoltUp),    "big_volt"),
            SeekBarGroup(sb(R.id.seekBarLitVolt),    tv(R.id.tvLitVoltTitle),    tv(R.id.tvLitVoltPercent),    btn(R.id.tvLitVoltDown),    btn(R.id.tvLitVoltUp),    "lit_volt"),
            SeekBarGroup(sb(R.id.seekBarGpuVolt),    tv(R.id.tvGpuVoltTitle),    tv(R.id.tvGpuVoltPercent),    btn(R.id.tvGpuVoltDown),    btn(R.id.tvGpuVoltUp),    "g3d_volt"),
            SeekBarGroup(sb(R.id.seekBarMifVolt),    tv(R.id.tvMifVoltTitle),    tv(R.id.tvMifVoltPercent),    btn(R.id.tvMifVoltDown),    btn(R.id.tvMifVoltUp),    "mif_volt"),
            SeekBarGroup(sb(R.id.seekBarAudVolt),    tv(R.id.tvAudVoltTitle),    tv(R.id.tvAudVoltPercent),    btn(R.id.tvAudVoltDown),    btn(R.id.tvAudVoltUp),    "aud_volt"),
            SeekBarGroup(sb(R.id.seekBarCamVolt),    tv(R.id.tvCamVoltTitle),    tv(R.id.tvCamVoltPercent),    btn(R.id.tvCamVoltDown),    btn(R.id.tvCamVoltUp),    "cam_volt"),
            SeekBarGroup(sb(R.id.seekBarCPVolt),     tv(R.id.tvCPVoltTitle),     tv(R.id.tvCPVoltPercent),     btn(R.id.tvCPVoltDown),     btn(R.id.tvCPVoltUp),     "cp_volt",     0),
            SeekBarGroup(sb(R.id.seekBarDispVolt),   tv(R.id.tvDispVoltTitle),   tv(R.id.tvDispVoltPercent),   btn(R.id.tvDispVoltDown),   btn(R.id.tvDispVoltUp),   "disp_volt"),
            SeekBarGroup(sb(R.id.seekBarFsysVolt),   tv(R.id.tvFsysVoltTitle),   tv(R.id.tvFsysVoltPercent),   btn(R.id.tvFsysVoltDown),   btn(R.id.tvFsysVoltUp),   "fsys0_volt"),
            SeekBarGroup(sb(R.id.seekBarIntVolt),    tv(R.id.tvIntVoltTitle),    tv(R.id.tvIntVoltPercent),    btn(R.id.tvIntVoltDown),    btn(R.id.tvIntVoltUp),    "int_volt"),
            SeekBarGroup(sb(R.id.seekBarIntCamVolt), tv(R.id.tvIntCamVoltTitle), tv(R.id.tvIntCamVoltPercent), btn(R.id.tvIntCamVoltDown), btn(R.id.tvIntCamVoltUp), "intcam_volt"),
            SeekBarGroup(sb(R.id.seekBarIvaVolt),    tv(R.id.tvIvaVoltTitle),    tv(R.id.tvIvaVoltPercent),    btn(R.id.tvIvaVoltDown),    btn(R.id.tvIvaVoltUp),    "iva_volt"),
            SeekBarGroup(sb(R.id.seekBarScoreVolt),  tv(R.id.tvScoreVoltTitle),  tv(R.id.tvScoreVoltPercent),  btn(R.id.tvScoreVoltDown),  btn(R.id.tvScoreVoltUp),  "score_volt")
        )
        appState.attachScroll("advanced", scrollView)
        if (!isHidden) {
            requireActivity().invalidateOptionsMenu()
            main.updateTitle(getString(R.string.advanced_toolbartitle))
            attachMenu(menuProvider)
        }
        setupViews()
        applySupport()
        fixSeparatorIcons(view)
        restoreDialogIfNeeded()
    }
    override fun onStart() {
        super.onStart()
        appState.restoreScroll("advanced")
    }
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            main.resetScroll(scrollView)
            main.removeMenuProvider(menuProvider)
        } else {
            applySupport()
            attachMenu(menuProvider)
            main.animateToolbar(false, getString(R.string.advanced_toolbartitle), 2)
            main.refreshSearchOnShow(this)
        }
    }
    override fun onStop() {
        super.onStop()
        appState.saveScroll("advanced")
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
        appState.detachScroll("advanced", activity?.isChangingConfigurations == true)
        if (dialog?.isShowing != true && activity?.isChangingConfigurations != true) clearInfoDialogState()
        dialog           = null
        dialogScrollView = null
    }

    // ======= Restore Dialog =======
    private fun restoreDialogIfNeeded() {
        if (dialog?.isShowing == true) return
        if (appState.fragmentDialog == AppState.FragmentDialog.ADVANCED_INFO) showInfoDialog(restoreScrollY = appState.fragmentDialogScrollY, isRestore = true)
    }
    private fun clearDialogState() {
        appState.fragmentDialog        = AppState.FragmentDialog.NONE
        appState.fragmentDialogScrollY = 0
    }
    private fun clearInfoDialogState() { if (appState.fragmentDialog == AppState.FragmentDialog.ADVANCED_INFO) clearDialogState() }

    // ======= Dismiss Dialog (for Root Checker) =======
    fun dismissActiveDialog(onDismissed: (() -> Unit)? = null): Boolean =
        dismissDialogWithHook(dialog, onDismissed) { clearDialogState() }.also { dialog = null; dialogScrollView = null }

    // ======= Menu Helper =======
    private val menuProvider = menuProviderFor({ main }, { dialog?.isShowing == true }) { showInfoDialog() }
    // ======= Info Dialog =======
    private fun showInfoDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) {
        if (main.checks.lostRootDetected) return
        appState.fragmentDialog = AppState.FragmentDialog.ADVANCED_INFO
        val builder     = AlertDialog.Builder(requireContext())
        val titleView   = inflateDialogView(builder, R.xml.dialog_icon_title)
        val titleText   = titleView.findViewById<AppCompatTextView>(R.id.dialog_title).apply { text = getString(R.string.advanced_infotitle) }
        val messageView = inflateDialogView(builder, R.xml.dialog_message)
        messageView.findViewById<AppCompatTextView>(R.id.dialog_message).text = getString(R.string.advanced_infomsg)
        applyDialogIcon(titleText, R.drawable.ic_dialog_info)
        val scrollView  = setupScrollIndicators(messageView)
        val info = builder
            .setCustomTitle(titleView)
            .setView(messageView)
            .setPositiveButton(getString(R.string.dialog_btn_close)) { d, _ ->
                clearDialogState()
                d.dismiss()
            }
            .create()
        dialog = info
        info.styleDialog()
        info.setOnDismissListener { if (isAdded) clearInfoDialogState() }
        info.show()
        if (isRestore) info.window?.setWindowAnimations(R.style.DialogAnimationNoEnter)
        main.checks.attachFocusCheck(info)
        if (restoreScrollY > 0) scrollView?.post { scrollView.scrollTo(0, restoreScrollY) }
        dialogScrollView = scrollView
    }

    // ======= Setup =======
    private val voltContainers = mapOf(
        "big_volt" to R.id.container_BigVolt, "lit_volt" to R.id.container_LitVolt, "g3d_volt" to R.id.container_GpuVolt,
        "mif_volt" to R.id.container_MifVolt, "aud_volt" to R.id.container_AudVolt, "cam_volt" to R.id.container_CamVolt,
        "cp_volt" to R.id.container_CpVolt, "disp_volt" to R.id.container_DispVolt, "fsys0_volt" to R.id.container_FsysVolt,
        "int_volt" to R.id.container_IntVolt, "intcam_volt" to R.id.container_IntCamVolt, "iva_volt" to R.id.container_IvaVolt,
        "score_volt" to R.id.container_ScoreVolt
    )
    private fun applySupport() {
        val root = view ?: return
        fun show(v: View?, ok: Boolean) { v?.visibility = if (ok) View.VISIBLE else View.GONE }
        val frq = guruFunctions.isSupported("frq_on")
        show(switchFreqs, frq)
        show(litFreqItem.parent as? View, frq)
        show(bigFreqItem.parent as? View, frq)
        show(switchUv, guruFunctions.isSupported("volt_on"))
        voltContainers.forEach { (key, id) -> show(root.findViewById(id), guruFunctions.isSupported(key)) }
        root.refreshSupportGroups()
    }
    private fun savedFreqIndex(values: Array<Int>, key: String): Int =
        values.indexOf(guruFunctions.getInt(key, 1690000)).takeIf { it >= 0 } ?: values.indexOf(1690000)
    private fun setupFreqSpinner(
        spinner: AppCompatSpinner, item: CardItemView, values: Array<Int>, entries: Array<String>,
        prefKey: String, onChange: (Int) -> Unit
    ) {
        item.isSummaryUserUpdatable = true
        spinner.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, entries).apply {
            setDropDownViewResource(androidx.appcompat.R.layout.support_simple_spinner_dropdown_item)
        }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                if (values[position] == guruFunctions.getInt(prefKey, 1690000)) return
                item.summary = entries[position]
                onChange(values[position])
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
        item.setOnClickListener { spinner.performClick() }
        val idx = savedFreqIndex(values, prefKey)
        spinner.setSelection(idx, false)
        item.summary = entries[idx]
    }
    private fun setupViews() {
        val freqsOn = guruFunctions.getBool("frq_on",  true)
        val uvOn    = guruFunctions.getBool("volt_on", true)
        fun bind(item: SwitchItemView, on: Boolean, onToggle: (Boolean) -> Unit) {
            item.onCheckedChangedListener = null
            item.isChecked = on
            item.onCheckedChangedListener = { _, isChecked -> onToggle(isChecked) }
        }
        bind(switchFreqs, freqsOn) { setFreqsItemsEnabled(it); io { applyFreqsMaster(it) } }
        bind(switchUv, uvOn) { setUvItemsEnabled(it); io { applyVoltMaster(it) } }
        groups.forEach { group ->
            val bar = group.seekBar
            bar.progress = (-guruFunctions.getInt(group.voltKey, -group.defaultProgress)).coerceIn(bar.min, bar.max)
            group.tvPercent.text = toDisplayValue(bar.progress)
            bar.setMode(SeslSeekBar.MODE_LEVEL_BAR)
            bar.setTickMark(seekBarTickMark)
            bar.setOnSeekBarChangeListener(object : SeslSeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeslSeekBar, progress: Int, fromUser: Boolean) {
                    group.tvPercent.text = toDisplayValue(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeslSeekBar) {}
                override fun onStopTrackingTouch(seekBar: SeslSeekBar) { io { applyVolt(group.voltKey, -seekBar.progress) } }
            })
            setupAdjustButton(group, isIncrement = false)
            setupAdjustButton(group, isIncrement = true)
        }
        setFreqsItemsEnabled(freqsOn)
        setUvItemsEnabled(uvOn)
    }

    // ======= SeekBar Buttons =======
    @SuppressLint("ClickableViewAccessibility")
    private fun setupAdjustButton(group: SeekBarGroup, isIncrement: Boolean) {
        val button = if (isIncrement) group.btnUp else group.btnDown
        button.setOnClickListener { adjustSeekBar(group, isIncrement) }
        button.setOnLongClickListener {
            longPressJob?.cancel()
            longPressJob = viewScope.launch { while (isActive) { adjustSeekBar(group, isIncrement); delay(300) } }
            false
        }
        button.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) longPressJob?.cancel()
            false
        }
    }
    private fun adjustSeekBar(group: SeekBarGroup, isIncrement: Boolean) {
        val current  = group.seekBar.progress
        val newValue = (current + if (isIncrement) 1 else -1).coerceIn(group.seekBar.min, group.seekBar.max)
        if (newValue == current) return
        group.seekBar.progress = newValue
        group.tvPercent.text   = toDisplayValue(newValue)
        group.seekBar.performHapticFeedback(hapticCursorMove)
        io { applyVolt(group.voltKey, -newValue) }
    }

    // ======= Options State =======
    private fun setFreqsItemsEnabled(enabled: Boolean) {
        litFreqItem.isEnabled    = enabled
        bigFreqItem.isEnabled    = enabled
        spinnerLitFreq.isEnabled = enabled
        spinnerBigFreq.isEnabled = enabled
    }
    private fun setUvItemsEnabled(enabled: Boolean) {
        val alpha = if (enabled) 1f else 0.4f
        groups.forEach { group ->
            group.seekBar.isEnabled = enabled
            group.btnDown.isEnabled = enabled
            group.btnUp.isEnabled   = enabled
            group.btnDown.alpha     = alpha
            group.btnUp.alpha       = alpha
            group.tvTitle.alpha     = alpha
            group.tvPercent.alpha   = alpha
        }
    }

    // ======= Separator Icons =======
    private fun fixSeparatorIcons(view: View) {
        listOf(R.id.sep_freqs, R.id.sep_uv)
            .forEach { id -> view.findViewById<AppCompatTextView>(id)?.fitDrawableToText(extraDp = 8f) }
        view.findViewById<AppCompatImageView>(R.id.ic_warning_freq)?.let { icWarning ->
            val iconPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 50f, resources.displayMetrics).toInt()
            icWarning.layoutParams = icWarning.layoutParams.apply {
                width = iconPx
                height = iconPx
            }
        }
        view.findViewById<AppCompatTextView>(R.id.text_warning_advanced)?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
    }

    // ======= Apply Functions =======
    private fun io(block: suspend GuruFunctions.() -> Unit) { viewScope.launch(Dispatchers.IO) { guruFunctions.block() } }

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

    // ======= Helpers =======
    private fun toDisplayValue(progress: Int): String = if (progress == 0) "${0.fmt()}%" else "-${progress.fmt()}%"
}
