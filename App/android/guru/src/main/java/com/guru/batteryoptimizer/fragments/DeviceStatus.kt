package com.guru.batteryoptimizer.fragments
import com.guru.batteryoptimizer.R
import com.guru.batteryoptimizer.MainActivity
import com.guru.batteryoptimizer.core.AppState
import com.guru.batteryoptimizer.core.applyDialogIcon
import com.guru.batteryoptimizer.core.attachMenu
import com.guru.batteryoptimizer.core.dismissDialogWithHook
import com.guru.batteryoptimizer.core.inflateDialogView
import com.guru.batteryoptimizer.core.isMonetActive
import com.guru.batteryoptimizer.core.menuProviderFor
import com.guru.batteryoptimizer.core.OverlayController
import com.guru.batteryoptimizer.core.OverlayService
import com.guru.batteryoptimizer.core.refreshSearchOnShow
import com.guru.batteryoptimizer.core.setupScrollIndicators
import com.guru.batteryoptimizer.core.styleDialog
import com.guru.batteryoptimizer.utils.fitDrawableToText
import com.guru.batteryoptimizer.utils.GuruAPIs
import com.guru.batteryoptimizer.utils.hideSearchResultsFromView
import com.guru.batteryoptimizer.utils.GuruFunctions.Fmt.fmt
import com.guru.batteryoptimizer.utils.SearchableFragment
import com.guru.batteryoptimizer.utils.SearchItem
import com.guru.batteryoptimizer.utils.showSearchResultsInView
import com.guru.batteryoptimizer.widgets.CardItemView
import com.guru.batteryoptimizer.widgets.SeekBarPlus
import com.guru.batteryoptimizer.widgets.SwitchItemView

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatCheckBox
import androidx.appcompat.widget.AppCompatSpinner
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SeslProgressBar
import androidx.appcompat.widget.SeslSeekBar
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class DeviceStatus : Fragment(R.layout.device_status_lay), SearchableFragment {
    private var dialog:              AlertDialog? = null
    private var dialogScrollView:    NestedScrollView? = null
    private var showMemoryUsed:      Boolean = true
    private var lastMemLines:        List<String> = emptyList()
    private var lastRamFreqMHz:      Int = 0
    private var useFahrenheit:       Boolean = false
    private var currentCpuTempC:     Float = 0f
    private var currentGpuTempC:     Float = 0f
    private var currentBatteryTempC: Float = 0f
    private var monitoringJob:       Job? = null
    private var holdJob:             Job? = null
    private var searchContainerView: View? = null
    private var searchEmptyView:     AppCompatTextView? = null
    private var prevGpuFreq       = -1
    private var prevGpuUsage      = -1
    private var prevCpuTempC      = Float.MIN_VALUE
    private var prevGpuTempC      = Float.MIN_VALUE
    private var prevBattTempC     = Float.MIN_VALUE
    private var prevMemUsed       = -1L
    private var prevMemTotal      = -1L
    private var prevSwapUsed      = -1L
    private var prevSwapTotal     = -1L
    private var prevRamFreqMHz    = -1
    private val corePairs         = mutableListOf<Pair<CoreViewHolder, CoreViewHolder>>()
    private val memoryPairs       = mutableListOf<Pair<MemoryViewHolder, MemoryViewHolder>>()
    private val viewScope get()   = viewLifecycleOwner.lifecycleScope
    private val main      get()   = requireActivity() as MainActivity
    private val appState  get()   = main.appState
    private val guru      get()   = main.guru
    private val prevCoreFreq      = IntArray(8) { -1 }
    private val prevCoreUsage     = IntArray(8) { -1 }
    private lateinit var scrollView:          NestedScrollView
    private lateinit var eCoreContainer:      LinearLayout
    private lateinit var pCoreContainer:      LinearLayout
    private lateinit var gpuFreq:             AppCompatTextView
    private lateinit var gpuPercent:          AppCompatTextView
    private lateinit var gpuProgress:         SeslProgressBar
    private lateinit var showMemory:          CardItemView
    private lateinit var spinnerMemory:       AppCompatSpinner
    private lateinit var memoryContainer:     LinearLayout
    private lateinit var tvCpuTemp:           AppCompatTextView
    private lateinit var tvGpuTemp:           AppCompatTextView
    private lateinit var tvBatteryTemp:       AppCompatTextView
    private lateinit var switchFahrenheit:    SwitchItemView
    private lateinit var batteryCapacity:     CardItemView
    private lateinit var batteryHealth:       CardItemView
    private lateinit var prefs:               SharedPreferences
    private lateinit var overlayModeCard:     CardItemView
    private lateinit var overlayModeSpinner:  AppCompatSpinner
    private lateinit var overlayModeEntries:  Array<String>
    private lateinit var overlayTempsCard:    CardItemView
    private var overlayShownPos = 2
    data class CoreViewHolder(
        val coreProgressBar: SeslProgressBar,
        val coreNameView: AppCompatTextView, val freqCoreView: AppCompatTextView, val percentCoreView: AppCompatTextView
    )
    data class MemoryViewHolder(
        val memoryProgressBar: SeslProgressBar,
        val memoryNameView: AppCompatTextView, val memoryView: AppCompatTextView, val memoryFreqView: AppCompatTextView, val percentMemoryView: AppCompatTextView
    )
    companion object {
        private val ZRAM_ALG_REGEX  = "\\[(.*?)]".toRegex()
        private val WHITESPACE_REGEX = "\\s+".toRegex()
        private const val PROGRESS_MODE_STANDARD = 0
        // Shared sampling
        const val NEED_CPU = 1
        const val NEED_GPU = 2
        const val NEED_RAM = 4
        const val NEED_CPU_TEMP = 8
        const val NEED_GPU_TEMP = 16
        const val NEED_BATT_TEMP = 32
        private const val NEED_EXTRA = 64
        const val FULL_MASK = 127
        private const val INTERVAL_MS = 750L
        private const val OVERLAY_INTERVAL_MS = 750L
        private val sampleScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val _sample = MutableStateFlow<ParsedData?>(null)
        val sample: StateFlow<ParsedData?> = _sample
        private val kick = Channel<Unit>(Channel.CONFLATED)
        private val prevCpuTimes = Array(8) { LongArray(2) }
        private var fullUsers = 0
        private var overlayUsers = 0
        private var sampleJob: Job? = null
        @Volatile private var cpuPrimed = false
        @Volatile private var repeatSoon = false
        private var cmdMask = -1
        private var cmdText = ""
        @Volatile var overlayNeeds = 0
        @Volatile var screenOn = true
        val rootLost = MutableStateFlow(false)

        fun acquireSample(guru: GuruAPIs, full: Boolean) {
            if (full) fullUsers++ else overlayUsers++
            if (sampleJob?.isActive == true) {
                kick.trySend(Unit)
                return
            }
            kick.tryReceive()
            sampleJob = sampleScope.launch {
                while (isActive) {
                    val fullNow = fullUsers > 0
                    val needs = overlayNeeds
                    if (screenOn && (fullNow || needs != 0)) {
                        repeatSoon = false
                        _sample.value = withContext(Dispatchers.IO) {
                            val oldPriority = Process.getThreadPriority(Process.myTid())
                            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                            try { fetchSample(guru, fullNow, needs) } finally { Process.setThreadPriority(oldPriority) }
                        }
                        withTimeoutOrNull(if (repeatSoon) 30L else if (fullNow) INTERVAL_MS else OVERLAY_INTERVAL_MS) { kick.receive() }
                    } else kick.receive()
                }
            }
        }
        fun releaseSample(full: Boolean) {
            if (full) { if (fullUsers > 0) fullUsers-- } else if (overlayUsers > 0) overlayUsers--
            if (fullUsers + overlayUsers == 0) {
                sampleJob?.cancel()
                sampleJob = null
                cpuPrimed = false
                _sample.value = null
            }
        }
        fun kickSample() { kick.trySend(Unit) }
        private fun commandFor(mask: Int): String {
            if (mask == cmdMask) return cmdText
            fun on(bit: Int) = (mask and bit) != 0
            fun rd(path: String) = "read -r v < $path 2>/dev/null && echo \"\$v\" || echo 0\n"
            val sb = StringBuilder()
            sb.append("echo __FREQ__\n")
            if (on(NEED_CPU)) sb.append("for f in /sys/devices/system/cpu/cpu[0-7]/cpufreq/scaling_cur_freq; do read -r v < \"\$f\" 2>/dev/null && echo \"\$v\" || echo 0; done\n")
            sb.append("echo __GPU__\n")
            if (on(NEED_GPU)) {
                sb.append(rd("/sys/class/misc/mali0/device/utilization"))
                sb.append(rd("/sys/class/misc/mali0/device/clock"))
            }
            sb.append("echo __TEMP__\n")
            sb.append(if (on(NEED_CPU_TEMP)) rd("/sys/class/thermal/thermal_zone0/temp") else "echo 0\n")
            sb.append(if (on(NEED_GPU_TEMP)) rd("/sys/class/thermal/thermal_zone2/temp") else "echo 0\n")
            sb.append(if (on(NEED_BATT_TEMP)) rd("/sys/class/thermal/thermal_zone5/temp") else "echo 0\n")
            sb.append("echo __STAT__\n")
            if (on(NEED_CPU)) sb.append("while read -r n a b c d e f g h _; do case \"\$n\" in cpu[0-6]) echo \"\$n \$a \$b \$c \$d \$e \$f \$g \$h\";; cpu7) echo \"\$n \$a \$b \$c \$d \$e \$f \$g \$h\"; break;; esac; done < /proc/stat\n")
            sb.append("echo __MEM__\n")
            if (on(NEED_RAM)) {
                val extra = on(NEED_EXTRA)
                val keys = if (extra) "MemTotal:|MemAvailable:|SwapTotal:|SwapFree:" else "MemTotal:|MemAvailable:"
                val last = if (extra) "SwapFree:" else "MemAvailable:"
                sb.append("while read -r k v _; do case \"\$k\" in $keys) echo \"\$k \$v\"; [ \"\$k\" = $last ] && break;; esac; done < /proc/meminfo\n")
            }
            sb.append("echo __MEMFREQ__\n")
            sb.append(
                if (on(NEED_EXTRA)) "for f in /sys/class/devfreq/*mif*/cur_freq; do read -r v < \"\$f\" 2>/dev/null && echo \"\$v\" && break; done || echo 0\n"
                else "echo 0\n"
            )
            sb.append("echo __ROOT__\n")
            sb.append("[ -r /data/data ] && echo 1 || echo 0\n")
            cmdMask = mask
            cmdText = sb.toString()
            return cmdText
        }
        private fun kbVal(key: String, lines: List<String>): Long = lines.firstOrNull { it.startsWith(key) }
            ?.trim()?.split(WHITESPACE_REGEX)?.getOrNull(1)?.toLongOrNull() ?: 0L
        private fun fetchSample(guru: GuruAPIs, full: Boolean, needs: Int): ParsedData? {
            val want         = if (full) FULL_MASK else needs
            val lines        = guru.exec(commandFor(want)).lines()
            val idx          = listOf("__FREQ__", "__GPU__", "__TEMP__", "__STAT__", "__MEM__", "__MEMFREQ__", "__ROOT__").map { marker -> lines.indexOfFirst { it.trim() == marker } }
            if (idx.any { it < 0 }) return null
            val memFreqIdx   = idx[5]
            val freqLines    = lines.subList(idx[0] + 1, idx[1])
            val gpuLines     = lines.subList(idx[1] + 1, idx[2])
            val tempLines    = lines.subList(idx[2] + 1, idx[3])
            val statLines    = lines.subList(idx[3] + 1, idx[4])
            val memLines     = lines.subList(idx[4] + 1, memFreqIdx)
            val cpuFreqs     = (0..7).map { freqLines.getOrNull(it)?.trim()?.toLongOrNull()?.div(1000)?.toInt() ?: 0 }
            val gpuUtil      = gpuLines.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
            val gpuClockMhz  = gpuLines.getOrNull(1)?.trim()?.toLongOrNull()?.div(1000)?.toInt() ?: 0
            val cpuTempC     = (tempLines.getOrNull(0)?.trim()?.toFloatOrNull() ?: 0f) / 1000f
            val gpuTempC     = (tempLines.getOrNull(1)?.trim()?.toFloatOrNull() ?: 0f) / 1000f
            val batteryTempC = (tempLines.getOrNull(2)?.trim()?.toFloatOrNull() ?: 0f) / 1000f
            val ramFreqMHz   = ((lines.getOrNull(memFreqIdx + 1)?.trim()?.toLongOrNull() ?: 0L) / 1000L).toInt()
            val rootOk       = lines.getOrNull(idx[6] + 1)?.trim() != "0"
            var mask         = want
            val cpuUsages: List<Int>
            if ((want and NEED_CPU) != 0) {
                cpuUsages = parseProcStat(statLines)
                if (!cpuPrimed) {
                    cpuPrimed = true
                    repeatSoon = true
                    mask = mask and NEED_CPU.inv()
                }
            } else {
                cpuPrimed = false
                cpuUsages = List(8) { 0 }
            }
            return ParsedData(
                cpuFreqs, cpuUsages, gpuUtil, gpuClockMhz, cpuTempC, gpuTempC, batteryTempC,
                memLines, ramFreqMHz, kbVal("MemTotal:", memLines), kbVal("MemAvailable:", memLines), mask, rootOk
            )
        }
        private fun parseProcStat(lines: List<String>): List<Int> {
            val cpuUsages = IntArray(8)
            for (i in 0..7) {
                val line  = lines.firstOrNull { it.startsWith("cpu$i ") } ?: continue
                val parts = line.trim().split(WHITESPACE_REGEX)
                if (parts.size < 5) continue
                fun part(n: Int) = parts.getOrNull(n)?.toLongOrNull() ?: 0L
                val idle      = part(4) + part(5)
                val busy      = part(1) + part(2) + part(3) + part(6) + part(7)
                val total     = idle + busy
                val dTotal    = total - prevCpuTimes[i][0]
                val dIdle     = idle  - prevCpuTimes[i][1]
                cpuUsages[i]  = if (dTotal > 0) ((dTotal - dIdle) * 100 / dTotal).toInt().coerceIn(0, 100) else 0
                prevCpuTimes[i][0] = total
                prevCpuTimes[i][1] = idle
            }
            return cpuUsages.toList()
        }
    }

    // ======= Lifecycle =======
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        scrollView          = view.findViewById(R.id.scroll_view)
        eCoreContainer      = view.findViewById(R.id.e_cores_container)
        pCoreContainer      = view.findViewById(R.id.p_cores_container)
        gpuFreq             = view.findViewById(R.id.gpu_freq)
        gpuPercent          = view.findViewById(R.id.gpu_percent)
        gpuProgress         = view.findViewById(R.id.gpu_progress)
        showMemory          = view.findViewById(R.id.show_memory)
        spinnerMemory       = view.findViewById(R.id.spinner_memory)
        memoryContainer     = view.findViewById(R.id.memory_usage_container)
        tvCpuTemp           = view.findViewById(R.id.tv_cpu_temp)
        tvGpuTemp           = view.findViewById(R.id.tv_gpu_temp)
        tvBatteryTemp       = view.findViewById(R.id.tv_battery_temp)
        switchFahrenheit    = view.findViewById(R.id.switch_fahrenheit_unit)
        batteryCapacity     = view.findViewById(R.id.battery_cap)
        batteryHealth       = view.findViewById(R.id.battery_health)
        prefs               = requireContext().getSharedPreferences("guru_settings", Context.MODE_PRIVATE)
        val memoryEntries   = arrayOf(getString(R.string.device_spinner_show_memory_1), getString(R.string.device_spinner_show_memory_2))
        showMemoryUsed      = prefs.getBoolean("show_memory", true)
        initSpinner(spinnerMemory, showMemory, memoryEntries, if (showMemoryUsed) 0 else 1)
        spinnerMemory.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                showMemoryUsed = (position == 0)
                showMemory.summary = memoryEntries[position]
                prefs.edit().putBoolean("show_memory", showMemoryUsed).apply()
                resetMemoryCache()
                updateMemoryData(lastMemLines, lastRamFreqMHz)
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
        appState.attachScroll("device_info", scrollView)
        if (!isHidden) {
            requireActivity().invalidateOptionsMenu()
            main.updateTitle(getString(R.string.device_toolbartitle))
            attachMenu(menuProvider)
        }
        buildCorePairs()
        buildMemoryPairs()
        applyProgressMode(gpuProgress, circle = false)
        setupViews()
        fixSeparatorIcons(view)
        restoreDialogIfNeeded()
        appState.onMonitoringReady    = { startMonitoring() }
        appState.onMonitoringError    = { showMonitorLostValues() }
        fun showCapacity() { batteryCapacity.summary = appState.batteryCapacityMah?.let { "${it.fmt()} mAh" } ?: "Unknown" }
        fun showHealth()   { batteryHealth.summary = main.checks.batteryHealthText }
        appState.onBatteryCapacityReady = { showCapacity() }
        appState.onBatteryHealthReady   = { showHealth() }
        showCapacity()
        showHealth()
        setupOverlayOptions(view)
    }
    private fun initSpinner(spinner: AppCompatSpinner, card: CardItemView, entries: Array<String>, selected: Int) {
        card.isSummaryUserUpdatable = true
        spinner.adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, entries).apply {
            setDropDownViewResource(androidx.appcompat.R.layout.support_simple_spinner_dropdown_item)
        }
        spinner.setSelection(selected, false)
        card.summary = entries[selected]
        card.setOnClickListener { spinner.performClick() }
    }
    private val overlayTempKeys = listOf("overlay_show_cpu_temp", "overlay_show_gpu_temp", "overlay_show_batt_temp")
    private val overlayTempLabels = intArrayOf(R.string.device_overlay_cpuTemp, R.string.device_overlay_gpuTemp, R.string.device_overlay_batteryTemp)
    private val overlaySwitchIds = listOf(
        R.id.overlay_cpu_opt to "overlay_show_cpu",
        R.id.overlay_gpu_opt to "overlay_show_gpu",
        R.id.overlay_ram_opt to "overlay_show_ram"
    )
    private val overlayPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (OverlayService.running && key != null && (key == "overlay_compact" || key.startsWith("overlay_show_"))) syncOverlayUi(view)
    }
    private fun setupOverlayOptions(view: View) {
        prefs.registerOnSharedPreferenceChangeListener(overlayPrefsListener)
        overlayModeCard    = view.findViewById(R.id.overlay_mode_opt)
        overlayModeSpinner = view.findViewById(R.id.overlay_mode_spinner)
        overlayModeEntries = arrayOf(
            getString(R.string.device_spinner_showoverlay_1), getString(R.string.device_spinner_showoverlay_2), getString(R.string.device_spinner_showoverlay_3)
        )
        overlayShownPos = 2
        initSpinner(overlayModeSpinner, overlayModeCard, overlayModeEntries, 2)
        overlayModeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, v: View?, position: Int, id: Long) {
                if (position != overlayShownPos) applyOverlayMode(view, position)
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
        overlaySwitchIds.forEach { (id, key) ->
            view.findViewById<SwitchItemView>(id).apply {
                onCheckedChangedListener = null
                isChecked = prefs.getBoolean(key, true)
                onCheckedChangedListener = { sw, checked ->
                    val compact = overlayShownPos == 0
                    val othersActive = overlaySwitchIds.any { (_, k) -> k != key && prefs.getBoolean(k, true) } || (!compact && overlayTempKeys.any { prefs.getBoolean(it, true) })
                    if (!checked && !othersActive) {
                        sw.isChecked = true
                        Toast.makeText(requireContext(), getString(R.string.device_overlay_min_one_toast), Toast.LENGTH_SHORT).show()
                    } else prefs.edit().putBoolean(key, checked).apply()
                }
            }
            view.findViewById<AppCompatCheckBox>(R.id.overlay_autodim_check).apply {
                isChecked = prefs.getBoolean("overlay_autodim", true)
                setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("overlay_autodim", checked).apply() }
            }
        }
        overlayTempsCard = view.findViewById(R.id.overlay_temps_opt)
        overlayTempsCard.isSummaryUserUpdatable = true
        overlayTempsCard.setOnClickListener {
            if (dialog?.isShowing == true) return@setOnClickListener
            main.isBlocked = true
            showOverlayTempsDialog()
        }
        updateTempsSummary()
        setupOverlaySlider(view, R.id.overlay_transparency_seek, R.id.overlay_transparency_value, R.id.overlay_transparency_down, R.id.overlay_transparency_up,
            "overlay_transparency", 0, 50, 10)
        viewScope.launch { OverlayService.runningState.collect { syncOverlayUi(view) } }
    }
    private fun setupOverlaySlider(view: View, seekId: Int, valueId: Int, downId: Int, upId: Int, key: String, min: Int, max: Int, def: Int) {
        val bar = view.findViewById<SeekBarPlus>(seekId)
        val tv  = view.findViewById<AppCompatTextView>(valueId)
        bar.max = max
        bar.min = min
        bar.progress = prefs.getInt(key, def).coerceIn(min, max)
        tv.text = "${bar.progress.fmt()}%"
        bar.setMode(SeslSeekBar.MODE_EXPAND)
        bar.setTickMark(null)
        bar.setOnSeekBarChangeListener(object : SeslSeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeslSeekBar, progress: Int, fromUser: Boolean) {
                tv.text = "${progress.fmt()}%"
                if (fromUser) prefs.edit().putInt(key, progress).apply()
            }
            override fun onStartTrackingTouch(seekBar: SeslSeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeslSeekBar) {}
        })
        fun step(delta: Int) {
            val v = (bar.progress + delta).coerceIn(min, max)
            if (v == bar.progress) return
            bar.progress = v
            tv.text = "${v.fmt()}%"
            prefs.edit().putInt(key, v).apply()
        }
        setupHoldButton(view.findViewById(downId)) { step(-1) }
        setupHoldButton(view.findViewById(upId))   { step(1) }
    }
    @SuppressLint("ClickableViewAccessibility")
    private fun setupHoldButton(button: View, action: () -> Unit) {
        button.setOnClickListener { action() }
        button.setOnLongClickListener {
            holdJob?.cancel()
            holdJob = viewScope.launch {
                var interval = 300L
                while (isActive) {
                    action()
                    delay(interval)
                    interval = (interval * 0.85f).toLong().coerceAtLeast(25L)
                }
            }
            true
        }
        button.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) holdJob?.cancel()
            false
        }
    }
    // Overlay Window Mode Behavior
    private fun applyOverlayMode(root: View, position: Int) {
        val appContext = requireContext().applicationContext
        if (position == 2) {
            OverlayController.stop(appContext)
            renderOverlayMode(root, 2)
            return
        }
        OverlayService.setCompactMode(prefs, position == 0)
        renderOverlayMode(root, position)
        if (!OverlayService.running) {
            viewScope.launch {
                if (!OverlayController.start(appContext, guru)) syncOverlayUi(root)
            }
        }
    }
    private fun syncOverlayUi(root: View?) {
        root ?: return
        if (!::overlayModeCard.isInitialized) return
        renderOverlayMode(root, if (!OverlayService.running) 2 else if (prefs.getBoolean("overlay_compact", false)) 0 else 1)
    }
    private fun renderOverlayMode(root: View, position: Int) {
        overlayShownPos = position
        overlayModeCard.summary = overlayModeEntries[position]
        if (overlayModeSpinner.selectedItemPosition != position) overlayModeSpinner.setSelection(position, false)
        refreshOverlaySwitches(root)
        setOverlayOptionsEnabled(root, position)
        if (position == 0 && appState.fragmentDialog == AppState.FragmentDialog.DEVICE_OVERLAY_TEMPS && dialog?.isShowing == true) dismissActiveDialog()
    }
    private fun refreshOverlaySwitches(root: View) {
        overlaySwitchIds.forEach { (id, key) ->
            val sw = root.findViewById<SwitchItemView>(id) ?: return@forEach
            val listener = sw.onCheckedChangedListener
            sw.onCheckedChangedListener = null
            sw.isChecked = prefs.getBoolean(key, true)
            sw.onCheckedChangedListener = listener
        }
        updateTempsSummary()
    }
    private fun setOverlayOptionsEnabled(root: View, position: Int) {
        val on = position != 2
        val compact = position == 0
        val a = if (on) 1f else 0.4f
        overlaySwitchIds.forEach { (id, _) -> root.findViewById<SwitchItemView>(id)?.isEnabled = on }
        root.findViewById<CardItemView>(R.id.overlay_temps_opt)?.isEnabled = on && !compact
        root.findViewById<SeekBarPlus>(R.id.overlay_transparency_seek)?.isEnabled = on
        root.findViewById<AppCompatTextView>(R.id.overlay_transparency_title)?.alpha = a
        root.findViewById<AppCompatTextView>(R.id.overlay_transparency_value)?.alpha = a
        root.findViewById<ImageButton>(R.id.overlay_transparency_down)?.apply { isEnabled = on; alpha = a }
        root.findViewById<ImageButton>(R.id.overlay_transparency_up)?.apply { isEnabled = on; alpha = a }
        root.findViewById<AppCompatCheckBox>(R.id.overlay_autodim_check)?.apply { isEnabled = on; alpha = a }
    }
    override fun onStart() {
        super.onStart()
        appState.restoreScroll("device_info")
        if (appState.checksPassed || appState.currentCheckStep.ordinal >= AppState.CheckStep.CHECKING_SETTINGS.ordinal || appState.monitoringReadyFlag) startMonitoring()
        if (appState.lostRootDetected) appState.onMonitoringError?.invoke()
    }
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            main.resetScroll(scrollView)
            main.removeMenuProvider(menuProvider)
        } else {
            attachMenu(menuProvider)
            main.animateToolbar(false, getString(R.string.device_toolbartitle), 0)
            main.refreshSearchOnShow(this)
        }
    }
    override fun onStop() {
        super.onStop()
        holdJob?.cancel()
        appState.saveScroll("device_info")
        stopMonitoring()
    }
    override fun onDestroyView() {
        if (activity?.isChangingConfigurations == true) {
            dialog?.window?.setWindowAnimations(0)
            dialog?.dismiss()
        }
        super.onDestroyView()
        prefs.unregisterOnSharedPreferenceChangeListener(overlayPrefsListener)
        stopMonitoring()
        searchContainerView             = null
        searchEmptyView                 = null
        appState.onMonitoringReady      = null
        appState.onMonitoringError      = null
        appState.onBatteryCapacityReady = null
        appState.onBatteryHealthReady   = null
        appState.fragmentDialogScrollY  = dialogScrollView?.scrollY ?: appState.fragmentDialogScrollY
        appState.detachScroll("device_info", activity?.isChangingConfigurations == true)
        if (dialog?.isShowing != true && activity?.isChangingConfigurations != true) clearInfoDialogState()
        dialog            = null
        dialogScrollView  = null
    }
    // ======= Progress Mode =======
    private fun applyProgressMode(bar: SeslProgressBar, circle: Boolean) {
        val monet = requireContext().isMonetActive()
        bar.setMode(when {
            circle && monet -> SeslProgressBar.MODE_CIRCLE
            circle          -> SeslProgressBar.MODE_GRADIENT_CIRCLE
            monet           -> PROGRESS_MODE_STANDARD
            else            -> SeslProgressBar.MODE_GRADIENT_HORIZONTAL
        })
    }

    // ======= Monitoring =======
    private fun startMonitoring() {
        refreshZramAlgorithm()
        if (monitoringJob != null) return
        acquireSample(guru, full = true)
        monitoringJob = viewScope.launch { sample.collect { p -> if (p != null && p.mask == FULL_MASK) applyParsed(p) } }
    }
    private fun stopMonitoring() {
        if (monitoringJob == null) return
        monitoringJob?.cancel()
        monitoringJob = null
        releaseSample(full = true)
    }
    private fun resetMemoryCache() {
        prevMemUsed    = -1L
        prevMemTotal   = -1L
        prevSwapUsed   = -1L
        prevSwapTotal  = -1L
        prevRamFreqMHz = -1
    }
    private fun CoreViewHolder.showLost() {
        freqCoreView.text        = "N/A"
        percentCoreView.text     = "---%"
        coreProgressBar.progress = 0
    }
    private fun MemoryViewHolder.showLost(name: String) {
        memoryNameView.text        = name
        memoryView.text            = "N/A"
        memoryFreqView.text        = "N/A"
        percentMemoryView.text     = "---%"
        memoryProgressBar.progress = 0
    }
    private fun showMonitorLostValues() {
        stopMonitoring()
        prevCoreFreq.fill(-1)
        prevCoreUsage.fill(-1)
        prevGpuFreq    = -1
        prevGpuUsage   = -1
        prevCpuTempC   = Float.MIN_VALUE
        prevGpuTempC   = Float.MIN_VALUE
        prevBattTempC  = Float.MIN_VALUE
        resetMemoryCache()
        for ((left, right) in corePairs) { left.showLost(); right.showLost() }
        for ((ram, zram) in memoryPairs) { ram.showLost("RAM"); zram.showLost("ZRAM") }
        gpuFreq.text          = "N/A"
        gpuPercent.text       = "---%"
        gpuProgress.progress  = 0
        tvCpuTemp.text        = "N/A"
        tvGpuTemp.text        = "N/A"
        tvBatteryTemp.text    = "N/A"
    }
    private fun refreshZramAlgorithm() {
        viewScope.launch {
            val raw = withContext(Dispatchers.IO) { guru.exec("cat /sys/block/zram0/comp_algorithm 2>/dev/null || echo N/A") }
            appState.zramAlgorithm = ZRAM_ALG_REGEX.find(raw.trim())?.groupValues?.getOrNull(1)?.uppercase() ?: "N/A"
            if (lastMemLines.isNotEmpty() && !appState.lostRootDetected) updateMemoryData(lastMemLines, lastRamFreqMHz)
        }
    }

    // ======= Values (CPU/GPU/Memory/Battery) =======
    data class ParsedData(
        val cpuFreqs: List<Int>, val cpuUsages: List<Int>,
        val gpuUtil: Int, val gpuClockMhz: Int,
        val cpuTempC: Float, val gpuTempC: Float, val batteryTempC: Float,
        val memLines: List<String>, val ramFreqMHz: Int,
        val memTotalKb: Long, val memAvailKb: Long,
        val mask: Int,
        val rootOk: Boolean = true
    )
    private fun applyParsed(p: ParsedData) {
        for (i in 0..7) updateCoreData(i, p.cpuFreqs[i], p.cpuUsages[i])
        updateGpuData(p.gpuClockMhz, p.gpuUtil)
        updateMemoryData(p.memLines, p.ramFreqMHz)
        updateTemperatures(p.cpuTempC, p.gpuTempC, p.batteryTempC)
    }

    // ======= Restore Dialog =======
    private fun restoreDialogIfNeeded() {
        if (dialog?.isShowing == true) return
        when (appState.fragmentDialog) {
            AppState.FragmentDialog.DEVICE_INFO          -> showInfoDialog(restoreScrollY = appState.fragmentDialogScrollY, isRestore = true)
            AppState.FragmentDialog.DEVICE_OVERLAY_TEMPS -> showOverlayTempsDialog(isRestore = true)
            else -> {}
        }
    }
    private fun clearDialogState() {
        appState.fragmentDialog        = AppState.FragmentDialog.NONE
        appState.fragmentDialogScrollY = 0
        appState.pendingOverlayTemps   = null
    }
    private fun clearInfoDialogState() {
        if (appState.fragmentDialog == AppState.FragmentDialog.DEVICE_INFO || appState.fragmentDialog == AppState.FragmentDialog.DEVICE_OVERLAY_TEMPS) clearDialogState()
    }

    // ======= Dismiss Dialog (for Root Checker) =======
    fun dismissActiveDialog(onDismissed: (() -> Unit)? = null): Boolean =
        dismissDialogWithHook(dialog, onDismissed) { clearDialogState() }.also { dialog = null; dialogScrollView = null }

    // ======= Menu Helper =======
    private val menuProvider = menuProviderFor({ main }, { dialog?.isShowing == true }) { showInfoDialog() }
    // ======= Info Dialog =======
    private fun showInfoDialog(restoreScrollY: Int = 0, isRestore: Boolean = false) {
        if (main.checks.lostRootDetected) return
        appState.fragmentDialog = AppState.FragmentDialog.DEVICE_INFO
        val builder     = AlertDialog.Builder(requireContext())
        val titleView   = inflateDialogView(builder, R.xml.dialog_icon_title)
        val titleText   = titleView.findViewById<AppCompatTextView>(R.id.dialog_title).apply { text = getString(R.string.device_infotitle) }
        val messageView = inflateDialogView(builder, R.xml.dialog_message)
        messageView.findViewById<AppCompatTextView>(R.id.dialog_message).text = getString(R.string.device_infomsg)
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
    // ======= Overlay Temps Dialog =======
    private fun updateTempsSummary() {
        val names = overlayTempKeys.mapIndexedNotNull { i, k -> if (prefs.getBoolean(k, true)) getString(overlayTempLabels[i]) else null }
        val list = when (names.size) {
            0    -> getString(R.string.device_overlaytemps_none)
            1    -> names[0]
            else -> getString(R.string.device_overlaytemps_and, names.dropLast(1).joinToString(getString(R.string.device_overlaytemps_sep)), names.last())
        }
        overlayTempsCard.summary = getString(R.string.device_overlaytemps_selected, list)
    }
    private fun showOverlayTempsDialog(isRestore: Boolean = false) {
        if (main.checks.lostRootDetected) return
        appState.fragmentDialog = AppState.FragmentDialog.DEVICE_OVERLAY_TEMPS
        val sel = appState.pendingOverlayTemps?.takeIf { isRestore } ?: BooleanArray(overlayTempKeys.size) { prefs.getBoolean(overlayTempKeys[it], true) }
        appState.pendingOverlayTemps = sel
        val builder   = AlertDialog.Builder(requireContext())
        val titleView = inflateDialogView(builder, R.xml.dialog_icon_title)
        val titleText = titleView.findViewById<AppCompatTextView>(R.id.dialog_title).apply { text = getString(R.string.device_overlaytemps_dialogtitle) }
        applyDialogIcon(titleText, R.drawable.ic_thermal)
        val messageView = inflateDialogView(builder, R.xml.dialog_message)
        messageView.findViewById<AppCompatTextView>(R.id.dialog_message).text = getString(R.string.device_overlaytemps_message)
        setupScrollIndicators(messageView)
        val textGap = (5 * resources.displayMetrics.density).toInt()
        messageView.setPadding(messageView.paddingLeft, messageView.paddingTop, messageView.paddingRight, 0)
        messageView.findViewById<AppCompatTextView>(R.id.dialog_message).let { it.setPadding(it.paddingLeft, it.paddingTop, it.paddingRight, textGap) }
        val list = ListView(builder.context).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
            divider = null
            adapter = ArrayAdapter(builder.context, androidx.appcompat.R.layout.select_dialog_multichoice_material, Array(sel.size) { getString(overlayTempLabels[it]) })
            sel.forEachIndexed { i, on -> setItemChecked(i, on) }
            setOnItemClickListener { _, _, pos, _ ->
                sel[pos] = isItemChecked(pos)
                if (!sel[pos] && sel.none { it } && overlaySwitchIds.none { (_, k) -> prefs.getBoolean(k, true) }) {
                    sel[pos] = true
                    setItemChecked(pos, true)
                    Toast.makeText(requireContext(), getString(R.string.device_overlay_min_one_toast), Toast.LENGTH_SHORT).show()
                }
            }
        }
        val content = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            addView(messageView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = resources.getDimensionPixelSize(androidx.appcompat.R.dimen.sesl_dialog_body_text_padding_bottom)
            })
        }
        val d = builder
            .setCustomTitle(titleView)
            .setView(content)
            .setNegativeButton(getString(R.string.dialog_btn_cancel), null)
            .setPositiveButton(getString(R.string.dialog_btn_ok)) { _, _ ->
                prefs.edit().apply { overlayTempKeys.forEachIndexed { i, k -> putBoolean(k, sel[i]) } }.apply()
                updateTempsSummary()
            }
            .create()
        dialog = d
        d.styleDialog()
        d.setOnDismissListener { if (isAdded) clearInfoDialogState() }
        d.show()
        if (isRestore) d.window?.setWindowAnimations(R.style.DialogAnimationNoEnter)
        main.checks.attachFocusCheck(d)
    }

    // ======= Setup =======
    private fun setupViews() {
        switchFahrenheit.onCheckedChangedListener = null
        useFahrenheit = prefs.getBoolean("temp_fahrenheit_unit", false)
        switchFahrenheit.isChecked = useFahrenheit
        switchFahrenheit.onCheckedChangedListener = { _, isChecked ->
            useFahrenheit = isChecked
            prefs.edit().putBoolean("temp_fahrenheit_unit", useFahrenheit).apply()
            updateTempDisplay()
        }
    }

    // ======= Temperature Conversion =======
    private fun updateTempDisplay() {
        fun temp(celsius: Float) = if (useFahrenheit) "${((celsius * 9 / 5) + 32).fmt()} °F" else "${celsius.fmt()} °C"
        tvCpuTemp.text     = temp(currentCpuTempC)
        tvGpuTemp.text     = temp(currentGpuTempC)
        tvBatteryTemp.text = temp(currentBatteryTempC)
    }

    // ======= CPU Usage UI Building =======
    private fun buildCorePairs() {
        val coreLabel = getString(R.string.device_cpu_cores)
        for (pairCpuIndex in 0 until 4) {
            val cpuView = LayoutInflater.from(context).inflate(R.xml.cpu_cores_info, eCoreContainer, false)
            fun holder(progressId: Int, nameId: Int, freqId: Int, percentId: Int, coreIndex: Int) = CoreViewHolder(
                cpuView.findViewById<SeslProgressBar>(progressId).also { applyProgressMode(it, circle = true) },
                cpuView.findViewById<AppCompatTextView>(nameId).also { it.text = "$coreLabel ${(coreIndex + 1).fmt()}" },
                cpuView.findViewById(freqId),
                cpuView.findViewById(percentId)
            )
            val leftCoreIndex = pairCpuIndex * 2
            val left  = holder(R.id.core_progress_left,  R.id.core_name_left,  R.id.core_freq_left,  R.id.core_percent_left,  leftCoreIndex)
            val right = holder(R.id.core_progress_right, R.id.core_name_right, R.id.core_freq_right, R.id.core_percent_right, leftCoreIndex + 1)
            if (leftCoreIndex < 4) eCoreContainer.addView(cpuView) else pCoreContainer.addView(cpuView)
            corePairs.add(Pair(left, right))
        }
    }

    // ======= Memory Usage UI Building =======
    private fun buildMemoryPairs() {
        val memoryView = LayoutInflater.from(context).inflate(R.xml.memory_info, memoryContainer, false)
        fun holder(progressId: Int, nameId: Int, usedFreeId: Int, freqId: Int, percentId: Int) = MemoryViewHolder(
            memoryView.findViewById<SeslProgressBar>(progressId).also { applyProgressMode(it, circle = true) },
            memoryView.findViewById(nameId),
            memoryView.findViewById(usedFreeId),
            memoryView.findViewById(freqId),
            memoryView.findViewById(percentId)
        )
        val left  = holder(R.id.memory_progress_left,  R.id.memory_name_left,  R.id.memory_usedfree_left,  R.id.memory_freq_left,       R.id.memory_percent_left)
        val right = holder(R.id.memory_progress_right, R.id.memory_name_right, R.id.memory_usedfree_right, R.id.memory_algorithm_right, R.id.memory_percent_right)
        memoryContainer.addView(memoryView)
        memoryPairs.add(Pair(left, right))
    }

    // ======= Separator Icons =======
    private fun fixSeparatorIcons(view: View) {
        listOf(R.id.sep_cpu_usage, R.id.sep_gpu_usage, R.id.sep_memory_usage, R.id.sep_thermal, R.id.sep_battery_info, R.id.sep_overlay)
            .forEach { id -> view.findViewById<AppCompatTextView>(id)?.fitDrawableToText(extraDp = 8f) }
    }

    // ======= Update Data Methods =======
    private fun mhzText(mhz: Int): String = if (mhz == 0) getString(R.string.device_soc_idle_mhz) else "${mhz.fmt()} MHz"
    private fun MemoryViewHolder.bind(name: String, text: String, freq: String, percent: Int) {
        memoryNameView.text        = name
        memoryView.text            = text
        memoryFreqView.text        = freq
        percentMemoryView.text     = "${percent.fmt()}%"
        memoryProgressBar.progress = percent
    }
    fun updateCoreData(coreIndex: Int, coreFrequencyMHz: Int, cpuUsagePercent: Int) {
        val freqChanged  = prevCoreFreq[coreIndex]  != coreFrequencyMHz
        val usageChanged = prevCoreUsage[coreIndex] != cpuUsagePercent
        if (!freqChanged && !usageChanged) return
        prevCoreFreq[coreIndex]  = coreFrequencyMHz
        prevCoreUsage[coreIndex] = cpuUsagePercent
        val pairCpuIndex = coreIndex / 2
        if (pairCpuIndex in corePairs.indices) {
            val cpuHolder = if (coreIndex % 2 == 0) corePairs[pairCpuIndex].first else corePairs[pairCpuIndex].second
            if (freqChanged)  cpuHolder.freqCoreView.text = mhzText(coreFrequencyMHz)
            if (usageChanged) {
                cpuHolder.percentCoreView.text     = "${cpuUsagePercent.fmt()}%"
                cpuHolder.coreProgressBar.progress = cpuUsagePercent
            }
        }
    }
    fun updateGpuData(gpuFrequencyMHz: Int, gpuUsagePercent: Int) {
        val freqChanged  = prevGpuFreq  != gpuFrequencyMHz
        val usageChanged = prevGpuUsage != gpuUsagePercent
        if (!freqChanged && !usageChanged) return
        prevGpuFreq  = gpuFrequencyMHz
        prevGpuUsage = gpuUsagePercent
        if (freqChanged)  gpuFreq.text = mhzText(gpuFrequencyMHz)
        if (usageChanged) {
            gpuPercent.text      = "${gpuUsagePercent.fmt()}%"
            gpuProgress.progress = gpuUsagePercent
        }
    }
    private fun updateMemoryData(memLines: List<String>, ramFreqMHz: Int) {
        lastMemLines     = memLines
        lastRamFreqMHz   = ramFreqMHz
        val memTotal     = kbVal("MemTotal:",     memLines)
        val memAvailable = kbVal("MemAvailable:", memLines)
        val swapTotal    = kbVal("SwapTotal:",    memLines)
        val swapFree     = kbVal("SwapFree:",     memLines)
        val memUsed      = memTotal  - memAvailable
        val swapUsed     = swapTotal - swapFree
        if (memUsed      == prevMemUsed   && memTotal  == prevMemTotal  &&
            swapUsed     == prevSwapUsed  && swapTotal == prevSwapTotal &&
            ramFreqMHz   == prevRamFreqMHz) return
        prevMemUsed      = memUsed
        prevMemTotal     = memTotal
        prevSwapUsed     = swapUsed
        prevSwapTotal    = swapTotal
        prevRamFreqMHz   = ramFreqMHz
        val memPct       = if (memTotal  > 0) ((memUsed  * 100) / memTotal ).toInt().coerceIn(0, 100) else 0
        val swapPct      = if (swapTotal > 0) ((swapUsed * 100) / swapTotal).toInt().coerceIn(0, 100) else 0
        val freqText     = mhzText(ramFreqMHz)
        fun gbText(kb: Long) = (kb / 1048576f).fmt(decimals = 2)
        if (memoryPairs.isEmpty()) return
        val (ram, swap) = memoryPairs[0]
        val swapAlgorithm = getString(R.string.device_swapalgorithm_name, appState.zramAlgorithm)
        if (showMemoryUsed) {
            ram.bind(getString(R.string.device_ramused_name), "${gbText(memUsed)} / ${gbText(memTotal)} GB", freqText, memPct)
            swap.bind(getString(R.string.device_swapused_name), "${gbText(swapUsed)} / ${gbText(swapTotal)} GB", swapAlgorithm, swapPct)
        } else {
            ram.bind(getString(R.string.device_ramfree_name), "${gbText(memAvailable)} / ${gbText(memTotal)} GB", freqText, 100 - memPct)
            swap.bind(getString(R.string.device_swapfree_name), "${gbText(swapFree)} / ${gbText(swapTotal)} GB", swapAlgorithm, 100 - swapPct)
        }
    }
    fun updateTemperatures(cpuTempC: Float, gpuTempC: Float, batteryTempC: Float) {
        if (cpuTempC == prevCpuTempC && gpuTempC == prevGpuTempC && batteryTempC == prevBattTempC) return
        prevCpuTempC        = cpuTempC
        prevGpuTempC        = gpuTempC
        prevBattTempC       = batteryTempC
        currentCpuTempC     = cpuTempC
        currentGpuTempC     = gpuTempC
        currentBatteryTempC = batteryTempC
        updateTempDisplay()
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
