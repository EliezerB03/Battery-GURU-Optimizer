package com.guru.batteryoptimizer.core
import com.guru.batteryoptimizer.R
import com.guru.batteryoptimizer.fragments.DeviceStatus
import com.guru.batteryoptimizer.utils.GuruAPIs
import com.guru.batteryoptimizer.utils.GuruFunctions.Fmt.fmt

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Choreographer
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.animation.doOnCancel
import androidx.core.animation.doOnEnd
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

// Overlay Service (CPU / GPU / RAM / Temps over other apps). Sampling lives in DeviceStatus.
class OverlayService : Service() {
    companion object {
        const val ACTION_STOP = "com.guru.batteryoptimizer.OVERLAY_STOP"
        const val ACTION_OPTIMIZING = "com.guru.batteryoptimizer.OVERLAY_OPTIMIZING"
        private const val OPTIMIZE_CLOSE_MS = 2_000L
        private const val LOST_COLOR = 0xFFFF3B30.toInt()
        private const val CHANNEL_ID = "overlay_monitor"
        private const val NOTIF_ID = 4201
        private const val FADE_MS = 250L
        private const val MODE_MS = 350L
        private const val TOGGLE_COOLDOWN_MS = 370L
        private const val TEXT_DP = 12f
        private const val ICON_DP = 20f
        private const val ICON_GAP_DP = 8f
        private const val VALUE_GAP_DP = 11f
        private const val EXP_START_DP = 10f
        private const val EXP_END_DP = 16f
        private const val CMP_START_DP = 10f
        private const val CMP_END_DP = 14f
        private const val SEG_GAP_DP = 10f
        private const val C_VPAD_DP = 4f
        private const val DIM_DELAY_MS = 6_000L
        private const val DIM_ALPHA = 0.35f
        private const val BG_TOP = 0xFF010101.toInt()
        private const val BG_BOTTOM = 0xFF202020.toInt()
        private const val LINE_COLOR = 0x80FFFFFF.toInt()
        private const val BORDER_COLOR = 0x80FFFFFF.toInt()
        private const val ROOT_CHECK_MS = 15_000L
        private const val CLOSE_DELAY_MS = 2_500L
        private const val LOST_VALUE = "N/A"
        private const val LOST_PCT = "---%"
        private const val LOST_LOAD = "$LOST_PCT | $LOST_VALUE"
        private const val SETTLE_POS = 0.002f
        private const val ANIM_RATE = 20f
        private const val DECAY = 5.5f
        private const val WD = 4.9f
        private const val RATIO = DECAY / WD
        private val BOUNCE = TimeInterpolator { t -> if (t >= 1f) 1f else 1f - exp(-DECAY * t) * (cos(WD * t) + RATIO * sin(WD * t)) }
        private val NORMAL_PARENT  = intArrayOf(-1, -1, -1, -1, 3, 3, 3, -1, -1, -1)
        private val COMPACT_PARENT = IntArray(5) { -1 }
        private val UNSPEC = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        private val FADE_INTERPOLATOR = PathInterpolator(0.33f, 0f, 0.67f, 1f)
        private val _running = MutableStateFlow(false)
        val runningState: StateFlow<Boolean> = _running
        var running: Boolean
            get() = _running.value
            private set(value) { _running.value = value }
        fun setCompactMode(prefs: SharedPreferences, compact: Boolean) {
            val ed = prefs.edit()
            if (compact &&
                !prefs.getBoolean("overlay_show_cpu", true) && !prefs.getBoolean("overlay_show_gpu", true) &&
                !prefs.getBoolean("overlay_show_ram", true)
            ) ed.putBoolean("overlay_show_cpu", true)
            ed.putBoolean("overlay_compact", compact).apply()
        }
        private fun affectsOverlay(key: String?) =
            key == null || (key.startsWith("overlay_") && key != "overlay_x" && key != "overlay_y") ||
            key == "temp_fahrenheit_unit" || key == "show_memory"
    }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val notification: Notification by lazy(LazyThreadSafetyMode.NONE) {
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details).setContentTitle("GURU Overlay")
            .setContentText("Monitoring is running").setOngoing(true).setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Stop", PendingIntent.getService(this, 0, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
    }
    private val choreographer by lazy(LazyThreadSafetyMode.NONE) { Choreographer.getInstance() }
    private val sIdle get() = getString(R.string.device_soc_idle_mhz)
    private val sCpuMhz get() = widest("${9999.fmt()} MHz", sIdle)
    private val sCpuLoad get() = "${100.fmt()}% | $sCpuMhz"
    private val sGpuMhz get() = widest("${999.fmt()} MHz", sIdle)
    private val sGpuLoad get() = "${100.fmt()}% | $sGpuMhz"
    private val sUsedFree get() = widest(getString(R.string.device_overlay_used), getString(R.string.device_overlay_free))
    private val sRam get() = "${9.99f.fmt(decimals = 2)} / ${9.99f.fmt(decimals = 2)} GB"
    private val sTemp get() = "${100f.fmt()} °F"
    private val sPct get() = "${100.fmt()}%"
    private val measurePaint = Paint().apply {
        typeface = Typeface.DEFAULT_BOLD
        fontFeatureSettings = "tnum"
    }
    private fun widest(vararg options: String): String {
        measurePaint.textSize = TEXT_DP * resources.displayMetrics.density
        return options.maxBy { measurePaint.measureText(it) }
    }
    private lateinit var guru: GuruAPIs
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var lp: WindowManager.LayoutParams
    // Views
    private var card: FrameLayout? = null
    private var pill: FrameLayout? = null
    private var content: LinearLayout? = null
    private val labels = ArrayList<Pair<TextView, Int>>()
    private var compactView: LinearLayout? = null
    private lateinit var tvECores: TextView
    private lateinit var tvPCores: TextView
    private lateinit var tvGpu: TextView
    private lateinit var tvRam: TextView
    private lateinit var tvRamLabel: TextView
    private lateinit var tvTCpu: TextView
    private lateinit var tvTGpu: TextView
    private lateinit var tvTBatt: TextView
    private lateinit var tvKCpu: TextView
    private lateinit var tvKCpuF: TextView
    private lateinit var tvKGpu: TextView
    private lateinit var tvKGpuF: TextView
    private lateinit var tvKRam: TextView
    private lateinit var tvKRamL: TextView
    private lateinit var normalSlots: Array<View>
    private lateinit var compactSlots: Array<View>
    private lateinit var normalOrig: IntArray
    private lateinit var compactOrig: IntArray
    // States
    private var attached = false
    private var shown = false
    private var stopping = false
    private var layoutKey = -1
    private var widthDirty = false
    private var modeCompact = false
    private var compactTarget = false
    private var modeAnimating = false
    private var modeAnimator: ValueAnimator? = null
    private var lastToggle = 0L
    private var rootLost = false
    private var rootChecking = false
    private var optimizing = false
    private val locked get() = rootLost || optimizing
    private var lastRootCheck = SystemClock.elapsedRealtime()
    private var collectJob: Job? = null
    private var lastSample: DeviceStatus.ParsedData? = null
    private var showCpu = true
    private var showGpu = true
    private var showRam = true
    private var showCpuT = true
    private var showGpuT = true
    private var showBattT = true
    private var fahrenheit = false
    private var showUsed = true
    private var transparencyPct = 10
    private var autoDim = false
    private var dimmed = false
    private var alphaAnim: ValueAnimator? = null
    private var alphaTarget = -1f
    private var dimJob: Job? = null
    private var touching = false
    private var appliedDensity = 0f
    // Option Animation
    private var optSlots: Array<View> = emptyArray()
    private var optParent = NORMAL_PARENT
    private var optOrig = IntArray(0)
    private var optHoriz = false
    private var optRunning = false
    private var optLast = 0L
    private var mainBase = 0f
    private var mainCur = 0f
    private var crossTarget = 0f
    private var crossCur = 0f
    private val want = BooleanArray(10)
    private val goal = FloatArray(10)
    private val frac = FloatArray(10)
    private val nat  = IntArray(10)
    private var ancX = 0
    private var ancY = 0
    private val optArea = IntArray(4)
    private val optFrame = Choreographer.FrameCallback { tickOptions(it) }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val on = intent.action == Intent.ACTION_SCREEN_ON
            DeviceStatus.screenOn = on
            if (on) DeviceStatus.kickSample()
        }
    }
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (affectsOverlay(key)) {
            loadPrefs()
            applyAppearance()
            refresh()
        }
    }

    // ======= Lifecycle =======
    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        guru = GuruAPIs(applicationContext)
        prefs = getSharedPreferences("guru_settings", Context.MODE_PRIVATE)
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW).setName("GURU Overlay").build()
        )
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopGracefully()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_OPTIMIZING) {
            onOptimizeClose()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, notification)
        if (stopping) {
            stopping = false
            card?.animate()?.cancel()
        }
        if (card == null) {
            buildCard()
            loadPrefs()
            modeCompact = compactTarget
            applyModeVisibility()
            applyAppearance()
            prefs.registerOnSharedPreferenceChangeListener(prefsListener)
            DeviceStatus.screenOn = getSystemService(PowerManager::class.java)?.isInteractive ?: true
            registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            })
            scope.launch { DeviceStatus.rootLost.collect { if (it) onRootLost() } }
            DeviceStatus.acquireSample(guru, full = false)
            collectJob = scope.launch { DeviceStatus.sample.collect { onSample(it) } }
        } else refresh()
        running = true
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshSamples()
        appliedDensity = 0f
        applyAppearance()
        refresh()
        applyWindowSize()
        postClamp()
    }
    override fun onDestroy() {
        running = false
        prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        DeviceStatus.screenOn = true
        stopSampling()
        scope.cancel()
        removeCardWithFade()
        super.onDestroy()
    }

    // ======= Sampling =======
    private fun stopSampling() {
        DeviceStatus.overlayNeeds = 0
        val job = collectJob ?: return
        collectJob = null
        job.cancel()
        DeviceStatus.releaseSample(full = false)
    }
    private fun onSample(s: DeviceStatus.ParsedData?) {
        if (stopping || locked) return
        if (s != null && !s.rootOk) {
            onRootLost()
            return
        }
        lastSample = s
        refresh()
        if (SystemClock.elapsedRealtime() - lastRootCheck >= ROOT_CHECK_MS) verifyRoot()
    }

    // ======= Root Lost Behavior =======
    private fun onRootLost() {
        if (rootLost || stopping) return
        rootLost = true
        lockAndClose(CLOSE_DELAY_MS)
    }
    private fun lockAndClose(delayMs: Long) {
        lastSample = null
        stopSampling()
        refresh()
        scope.launch {
            delay(delayMs)
            stopGracefully()
        }
    }
    private fun verifyRoot() {
        if (rootChecking || stopping) return
        rootChecking = true
        lastRootCheck = SystemClock.elapsedRealtime()
        scope.launch {
            val lost = withContext(Dispatchers.IO) {
                runCatching {
                    val r = JSONObject(guru.isRoot())
                    r.optBoolean("success", false) && !r.optBoolean("hasRoot", false)
                }.getOrDefault(false)
            }
            rootChecking = false
            if (lost) onRootLost()
        }
    }

    // ======= Stop Behavior =======
    private fun stopGracefully() {
        if (stopping) return
        stopping = true
        running = false
        val v = card
        if (v == null || !attached || v.alpha <= 0.01f) {
            stopSelf()
            return
        }
        shown = false
        v.animate().cancel()
        fadeTo(v, 0f) { stopSelf() }
    }

    private fun onOptimizeClose() {
        if (locked || stopping) return
        optimizing = true
        lockAndClose(OPTIMIZE_CLOSE_MS)
    }

    // ======= Overlay Card UI Builder =======
    @SuppressLint("ClickableViewAccessibility")
    private fun buildCard() {
        touching = false
        labels.clear()
        val d = resources.displayMetrics.density
        fun dp(v: Float) = (v * d).toInt()
        val lineW = maxOf(1, d.toInt())
        fun padded(v: View, l: Float, t: Float, r: Float, b: Float) {
            v.tag = floatArrayOf(l, t, r, b)
            v.setPadding(dp(l), dp(t), dp(r), dp(b))
        }
        fun label(t: String) = TextView(this).apply {
            text = t
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, TEXT_DP)
            setTextColor(Color.WHITE)
            setSingleLine()
        }
        fun resLabel(res: Int) = label(getString(res)).also { labels += it to res }
        fun value(sample: String, gap: Float = VALUE_GAP_DP, align: Int = Gravity.END) = label("").apply {
            tag = sample to gap
            gravity = align
            fontFeatureSettings = "tnum"
        }
        fun icon(res: Int) = ImageView(this).apply {
            setImageDrawable(ContextCompat.getDrawable(this@OverlayService, res))
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, 0)
        }
        fun row(iconRes: Int?, lbl: TextView, v: TextView) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            padded(this, EXP_START_DP, 7f, EXP_END_DP, 7f)
            if (iconRes != null) addView(icon(iconRes))
            addView(lbl, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        fun subRow(lbl: TextView, v: TextView) = row(null, lbl, v).apply { padded(this, 0f, 5f, EXP_END_DP, 5f) }
        fun column(vararg rows: View) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            rows.forEach { addView(it) }
        }
        fun block(iconRes: Int, vararg rows: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            padded(this, EXP_START_DP, 4f, 0f, 4f)
            addView(icon(iconRes))
            addView(column(*rows), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        fun seg(iconRes: Int, body: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            padded(this, 0f, C_VPAD_DP, 0f, C_VPAD_DP)
            addView(icon(iconRes))
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        fun line(vertical: Boolean): View {
            if (!vertical) return FrameLayout(this).apply {
                clipChildren = false
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, lineW)
                addView(View(context).apply { setBackgroundColor(LINE_COLOR) }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, lineW, Gravity.CENTER_VERTICAL))
            }
            val w = lineW + dp(SEG_GAP_DP) * 2
            return FrameLayout(this).apply {
                minimumWidth = w
                layoutParams = LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.MATCH_PARENT)
                addView(View(context).apply { setBackgroundColor(LINE_COLOR) }, FrameLayout.LayoutParams(lineW, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL))
            }
        }
        // Expanded Mode
        tvECores   = value(sCpuLoad)
        tvPCores   = value(sCpuLoad)
        tvGpu      = value(sGpuLoad)
        tvRam      = value(sRam)
        tvRamLabel = label(getString(R.string.device_ramused_name))
        tvTCpu     = value(sTemp)
        tvTGpu     = value(sTemp)
        tvTBatt    = value(sTemp)
        val blockCpu  = block(R.drawable.ic_cpu, subRow(resLabel(R.string.device_overlay_ecores), tvECores), subRow(resLabel(R.string.device_overlay_pcores), tvPCores))
        val rowGpu    = row(R.drawable.ic_gpu, resLabel(R.string.device_overlay_gpuTemp), tvGpu)
        val rowRam    = row(R.drawable.ic_memory, tvRamLabel, tvRam)
        val rowTCpu   = subRow(resLabel(R.string.device_overlay_cpuTemp), tvTCpu)
        val rowTGpu   = subRow(resLabel(R.string.device_overlay_gpuTemp), tvTGpu)
        val rowTBatt  = subRow(resLabel(R.string.device_overlay_batteryTemp), tvTBatt)
        val blockTemp = block(R.drawable.ic_thermal, rowTCpu, rowTGpu, rowTBatt)
        val divCpu    = line(false)
        val divGpu    = line(false)
        val divRam    = line(false)
        val contentView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(blockCpu)
            addView(divCpu)
            addView(rowGpu)
            addView(divGpu)
            addView(rowRam)
            addView(divRam)
            addView(blockTemp)
        }
        // Compact Mode
        tvKCpu  = value(sPct, 0f, Gravity.START)
        tvKCpuF = value(sCpuMhz, 0f, Gravity.START)
        tvKGpu  = value(sPct, 0f, Gravity.START)
        tvKGpuF = value(sGpuMhz, 0f, Gravity.START)
        tvKRam  = value(sPct, 0f, Gravity.START)
        tvKRamL = value(sUsedFree, 0f, Gravity.START)
        val segCpu = seg(R.drawable.ic_cpu, column(tvKCpu, tvKCpuF))
        val segGpu = seg(R.drawable.ic_gpu, column(tvKGpu, tvKGpuF))
        val segRam = seg(R.drawable.ic_memory, column(tvKRam, tvKRamL))
        val sepA   = line(true)
        val sepB   = line(true)
        val compactContent = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            padded(this, CMP_START_DP, 0f, CMP_END_DP, 0f)
            addView(segCpu)
            addView(sepA)
            addView(segGpu)
            addView(sepB)
            addView(segRam)
        }
        normalSlots  = arrayOf(blockCpu, rowGpu, rowRam, blockTemp, rowTCpu, rowTGpu, rowTBatt, divCpu, divGpu, divRam)
        compactSlots = arrayOf(segCpu, segGpu, segRam, sepA, sepB)
        normalOrig   = IntArray(normalSlots.size)  { normalSlots[it].layoutParams.height }
        compactOrig  = IntArray(compactSlots.size) { compactSlots[it].layoutParams.width }
        content = contentView
        compactView = compactContent
        val pillView = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(BG_TOP, BG_BOTTOM)).apply {
                setStroke(lineW, BORDER_COLOR)
                cornerRadius = dp(27f).toFloat()
            }
            clipToOutline = true
            addView(contentView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(compactContent, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        pill = pillView
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= 30) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("overlay_x", dp(8f))
            y = prefs.getInt("overlay_y", dp(32f))
        }
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val now = SystemClock.elapsedRealtime()
                if (now - lastToggle >= TOGGLE_COOLDOWN_MS) {
                    lastToggle = now
                    setCompactMode(prefs, !compactTarget)
                }
                return true
            }
        })
        detector.setIsLongpressEnabled(false)
        var released = false
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        val dragArea = IntArray(4)
        fun savePos() { if (lp.x != startX || lp.y != startY) prefs.edit().putInt("overlay_x", lp.x).putInt("overlay_y", lp.y).apply() }
        card = FrameLayout(this).apply {
            alpha = 0f
            addView(pillView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            setOnTouchListener { _, e ->
                detector.onTouchEvent(e)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touching = true
                        armDim()
                        released = modeAnimating || optRunning || alpha < 1f
                        startX = lp.x
                        startY = lp.y
                        downX = e.rawX
                        downY = e.rawY
                        usableArea(dragArea)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!released) {
                            if (modeAnimating || optRunning || alpha < 1f) {
                                savePos()
                                released = true
                            } else {
                                lp.x = startX + (e.rawX - downX).toInt()
                                lp.y = startY + (e.rawY - downY).toInt()
                                clampPosition(dragArea)
                                ancX = lp.x
                                ancY = lp.y
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!released) savePos()
                        released = false
                        touching = false
                        armDim()
                        true
                    }
                    else -> false
                }
            }
        }
    }
    // ======= Metrics =======
    private fun refreshSamples() {
        if (card == null) return
        labels.forEach { (tv, res) -> tv.text = getString(res) }
        listOf(tvECores to sCpuLoad, tvPCores to sCpuLoad, tvGpu to sGpuLoad, tvRam to sRam, tvTCpu to sTemp, tvTGpu to sTemp, tvTBatt to sTemp,
            tvKCpu to sPct, tvKGpu to sPct, tvKRam to sPct, tvKCpuF to sCpuMhz, tvKGpuF to sGpuMhz, tvKRamL to sUsedFree)
            .forEach { (tv, sample) -> tv.tag = sample to (tv.tag as? Pair<*, *>)?.second }
    }
    private fun applyMetrics(v: View, d: Float) {
        fun px(x: Float) = (x * d).toInt()
        when (v) {
            is TextView -> {
                v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, TEXT_DP)
                val t = v.tag as? Pair<*, *>
                val sample = t?.first as? String
                if (sample != null) {
                    val gap = (t.second as? Float) ?: VALUE_GAP_DP
                    (v.layoutParams as? LinearLayout.LayoutParams)?.let {
                        it.width = v.paint.measureText(sample).toInt() + 1
                        it.marginStart = px(gap)
                        v.layoutParams = it
                    }
                }
            }
            is ImageView -> (v.layoutParams as? LinearLayout.LayoutParams)?.let {
                it.width = px(ICON_DP)
                it.height = px(ICON_DP)
                it.marginEnd = px(ICON_GAP_DP)
                v.layoutParams = it
            }
            is ViewGroup -> {
                (v.tag as? FloatArray)?.let { v.setPadding(px(it[0]), px(it[1]), px(it[2]), px(it[3])) }
                for (i in 0 until v.childCount) applyMetrics(v.getChildAt(i), d)
            }
        }
    }

    // ======= Window Size =======
    private fun View.curW() = layoutParams?.takeIf { it.width > 0 }?.width ?: width
    private fun View.curH() = layoutParams?.takeIf { it.height > 0 }?.height ?: height
    private fun fixSize(v: View, w: Int, h: Int) {
        val p = v.layoutParams ?: return
        if (p.width != w || p.height != h) {
            p.width = w
            p.height = h
            v.layoutParams = p
        }
    }
    private fun updateLp() {
        val v = card ?: return
        if (attached) try { wm.updateViewLayout(v, lp) } catch (_: Exception) {}
    }
    private fun postClamp() { if (attached) card?.post { clampPosition() } }
    private fun growWindow(w: Int, h: Int) {
        val nw = maxOf(lp.width, w)
        val nh = maxOf(lp.height, h)
        if (lp.width == nw && lp.height == nh) return
        lp.width = nw
        lp.height = nh
        updateLp()
    }
    private fun keepInside(area: IntArray, w: Int, h: Int) {
        val nx = ancX.coerceIn(area[0], maxOf(area[0], area[2] - w))
        val ny = ancY.coerceIn(area[1], maxOf(area[1], area[3] - h))
        if (nx == lp.x && ny == lp.y) return
        lp.x = nx
        lp.y = ny
        updateLp()
    }
    private fun applyWindowSize() {
        if (modeAnimating || optRunning || card == null) return
        val p = pill ?: return
        val active = (if (modeCompact) compactView else content) ?: return
        active.measure(UNSPEC, UNSPEC)
        val w = active.measuredWidth
        val h = active.measuredHeight
        fixSize(active, w, h)
        fixSize(p, w, h)
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            updateLp()
        }
    }
    private fun applyAppearance() {
        val v = card ?: return
        val density = resources.displayMetrics.density
        if (density != appliedDensity) {
            applyMetrics(v, density)
            appliedDensity = density
            applyWindowSize()
            postClamp()
        }
        val a = targetAlpha()
        if (a != alphaTarget) {
            alphaAnim?.cancel()
            alphaTarget = a
            pill?.alpha = a
        }
    }
    private fun targetAlpha(): Float {
        val base = 1f - transparencyPct / 100f
        return if (dimmed) minOf(base, DIM_ALPHA) else base
    }
    private fun armDim() {
        dimJob?.cancel()
        if (dimmed) setDimmed(false)
        if (!autoDim || card == null || touching) return
        dimJob = scope.launch {
            delay(DIM_DELAY_MS)
            setDimmed(true)
        }
    }
    private fun setDimmed(on: Boolean) {
        if (dimmed == on) return
        dimmed = on
        animateAlpha(targetAlpha())
    }
    private fun animateAlpha(to: Float) {
        val p = pill ?: return
        alphaAnim?.cancel()
        alphaTarget = to
        val from = p.alpha
        if (from == to) return
        alphaAnim = ValueAnimator.ofFloat(from, to).apply {
            duration = FADE_MS
            interpolator = FADE_INTERPOLATOR
            addUpdateListener { p.alpha = it.animatedValue as Float }
            start()
        }
    }

    // ======= Option toggles =======
    private fun wanted(okCpu: Boolean, okGpu: Boolean, okRam: Boolean, okTc: Boolean, okTg: Boolean, okTb: Boolean, anyTemp: Boolean): BooleanArray {
        want[0] = okCpu; want[1] = okGpu; want[2] = okRam
        if (modeCompact) {
            want[3] = okCpu && (okGpu || okRam); want[4] = okGpu && okRam
        } else {
            want[3] = anyTemp; want[4] = okTc; want[5] = okTg; want[6] = okTb
            want[7] = okCpu && (okGpu || okRam || anyTemp); want[8] = okGpu && (okRam || anyTemp); want[9] = okRam && anyTemp
        }
        return want
    }
    private fun slotDim(s: View) = if (optHoriz) s.measuredWidth else s.measuredHeight
    private fun setSlotDim(s: View, d: Int) {
        val q = s.layoutParams
        if (optHoriz) { if (q.width == d) return; q.width = d } else { if (q.height == d) return; q.height = d }
        s.layoutParams = q
    }
    private fun applySlot(i: Int) {
        val s = optSlots[i]
        val x = frac[i]
        setVis(s, x > 0f)
        if (x <= 0f || x == 1f) {
            setSlotDim(s, optOrig[i])
            s.alpha = 1f
            return
        }
        val d = nat[i] * x
        setSlotDim(s, if (!optHoriz && i >= 7) kotlin.math.ceil(d).toInt() else d.toInt())
        s.alpha = x
    }
    private fun bindSlots() {
        optHoriz  = modeCompact
        optSlots  = if (modeCompact) compactSlots else normalSlots
        optParent = if (modeCompact) COMPACT_PARENT else NORMAL_PARENT
        optOrig   = if (modeCompact) compactOrig else normalOrig
    }
    private fun applyOptions(want: BooleanArray) {
        settleOptions()
        bindSlots()
        for (i in optSlots.indices) {
            goal[i] = if (want[i]) 1f else 0f
            frac[i] = goal[i]
            applySlot(i)
        }
    }
    private fun settleOptions() {
        if (!optRunning) return
        optRunning = false
        choreographer.removeFrameCallback(optFrame)
        for (i in optSlots.indices) {
            frac[i] = goal[i]
            applySlot(i)
        }
        if (optHoriz == modeCompact) {
            applyWindowSize()
            postClamp()
        }
    }
    private fun retarget(want: BooleanArray) {
        val p = pill ?: return
        val active = (if (optHoriz) compactView else content) ?: return
        val n = optSlots.size
        var changed = false
        var stable = 0
        for (i in 0 until n) {
            if ((goal[i] > 0f) != want[i]) changed = true
            if (goal[i] >= 1f && frac[i] >= 0.98f) stable = stable or (1 shl i)
        }
        if (!changed) return
        for (i in 0 until n) if (!want[i] && goal[i] >= 1f && frac[i] == 1f) {
            optSlots[i].measure(UNSPEC, UNSPEC)
            nat[i] = slotDim(optSlots[i])
        }
        for (i in 0 until n) {
            val pr = optParent[i]
            val g = if (want[i]) 1f else 0f
            when {
                pr < 0 || (((stable shr pr) and 1) == 1 && want[pr]) -> goal[i] = g
                want[pr] -> { goal[i] = g; frac[i] = g }
                else -> goal[i] = frac[i]
            }
        }
        for (i in 0 until n) {
            val s = optSlots[i]
            setVis(s, goal[i] > 0f)
            setSlotDim(s, optOrig[i])
            s.alpha = 1f
        }
        active.measure(UNSPEC, UNSPEC)
        val toMain  = if (optHoriz) active.measuredWidth else active.measuredHeight
        val toCross = if (optHoriz) active.measuredHeight else active.measuredWidth
        mainBase = toMain.toFloat()
        crossTarget = toCross.toFloat()
        var bound = toMain
        for (i in 0 until n) {
            if (goal[i] > 0f && goal[i] != frac[i]) nat[i] = slotDim(optSlots[i])
            else if (goal[i] <= 0f && frac[i] > 0f) bound += (nat[i] * frac[i]).toInt()
        }
        for (i in 0 until n) applySlot(i)
        if (!optRunning) {
            ancX = lp.x
            ancY = lp.y
            mainCur = (if (optHoriz) p.curW() else p.curH()).toFloat()
            crossCur = (if (optHoriz) p.curH() else p.curW()).toFloat()
            usableArea(optArea)
            optLast = 0L
            optRunning = true
            choreographer.postFrameCallback(optFrame)
        }
        val bMain  = maxOf(bound, mainCur.toInt())
        val bCross = maxOf(toCross, crossCur.toInt())
        if (optHoriz) growWindow(bMain, bCross) else growWindow(bCross, bMain)
    }
    private fun tickOptions(t: Long) {
        if (!optRunning) return
        val p = pill
        val active = if (optHoriz) compactView else content
        if (card == null || p == null || active == null) {
            optRunning = false
            return
        }
        val dt = if (optLast == 0L) 0f else minOf((t - optLast) / 1_000_000_000f, 0.032f)
        optLast = t
        val k = 1f - exp(-ANIM_RATE * dt)
        var moving = false
        for (i in optSlots.indices) {
            val g = goal[i]
            var x = frac[i]
            if (x == g) continue
            x += (g - x) * k
            if (abs(x - g) < SETTLE_POS || (g == 0f && x <= 0f)) x = g else moving = true
            frac[i] = x
            applySlot(i)
        }
        mainCur += (mainBase - mainCur) * k
        if (mainCur < 1f) mainCur = 1f
        val mainDone = !moving && abs(mainBase - mainCur) < 0.5f
        if (mainDone) mainCur = mainBase
        crossCur += (crossTarget - crossCur) * k
        val crossDone = abs(crossTarget - crossCur) < 0.5f
        if (crossDone) crossCur = crossTarget
        val m = mainCur.toInt()
        val c = crossCur.toInt()
        val w = if (optHoriz) m else c
        val h = if (optHoriz) c else m
        fixSize(active, w, h)
        fixSize(p, w, h)
        keepInside(optArea, w, h)
        if (moving || !mainDone || !crossDone) choreographer.postFrameCallback(optFrame) else settleOptions()
    }

    // ======= Expanded <-> Compact Mode (double tap) =======
    private fun applyModeVisibility() {
        content?.apply { setVis(this, !modeCompact); alpha = 1f }
        compactView?.apply { setVis(this, modeCompact); alpha = 1f }
    }
    private fun applyModeInstant() {
        settleOptions()
        modeAnimator?.cancel()
        modeAnimator = null
        modeAnimating = false
        applyModeVisibility()
        applyWindowSize()
        postClamp()
    }
    private fun syncModeInstant(target: Boolean) {
        if (target == modeCompact) return
        modeCompact = target
        applyModeInstant()
    }
    private fun startModeTransition() {
        settleOptions()
        ancX = lp.x
        ancY = lp.y
        if (card == null) return
        val p = pill ?: return
        val incoming = (if (modeCompact) compactView else content) ?: return
        val outgoing = (if (modeCompact) content else compactView) ?: return
        modeAnimator?.cancel()
        incoming.measure(UNSPEC, UNSPEC)
        val toW = incoming.measuredWidth
        val toH = incoming.measuredHeight
        val fromW = p.curW()
        val fromH = p.curH()
        fixSize(incoming, toW, toH)
        growWindow(maxOf(fromW, toW + ((toW - fromW) * 0.08f).toInt()), maxOf(fromH, toH + ((toH - fromH) * 0.08f).toInt()))
        if (incoming.visibility != View.VISIBLE) {
            incoming.alpha = 0f
            incoming.visibility = View.VISIBLE
        }
        val inFrom = incoming.alpha
        val outFrom = if (outgoing.visibility == View.VISIBLE) outgoing.alpha else 0f
        val area = usableArea()
        modeAnimating = true
        var cancelled = false
        val anim = ValueAnimator.ofFloat(0f, 1f)
        anim.duration = MODE_MS
        anim.interpolator = BOUNCE
        anim.addUpdateListener {
            val t = it.animatedValue as Float
            val tc = minOf(t, 1f)
            val q = p.layoutParams
            q.width = fromW + ((toW - fromW) * t).toInt()
            q.height = fromH + ((toH - fromH) * t).toInt()
            p.layoutParams = q
            incoming.alpha = inFrom + (1f - inFrom) * tc
            outgoing.alpha = outFrom * (1f - tc)
            keepInside(area, q.width, q.height)
        }
        anim.doOnCancel { cancelled = true }
        anim.doOnEnd {
            if (cancelled) return@doOnEnd
            outgoing.visibility = View.GONE
            outgoing.alpha = 1f
            incoming.alpha = 1f
            modeAnimating = false
            modeAnimator = null
            applyWindowSize()
            postClamp()
        }
        modeAnimator = anim
        anim.start()
    }

    // ======= Usable Area Logic =======
    @Suppress("DEPRECATION")
    private fun usableArea(out: IntArray = IntArray(4)): IntArray {
        if (Build.VERSION.SDK_INT >= 30) {
            val m = wm.maximumWindowMetrics
            val b = m.bounds
            val i = m.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            out[0] = i.left
            out[1] = 0
            out[2] = b.width() - i.right
            out[3] = b.height() - i.bottom
            return out
        }
        val dm = android.util.DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(dm)
        fun dimen(name: String): Int {
            val id = resources.getIdentifier(name, "dimen", "android")
            return if (id > 0) resources.getDimensionPixelSize(id) else 0
        }
        out[0] = 0
        out[1] = 0
        out[2] = dm.widthPixels
        out[3] = dm.heightPixels - dimen("navigation_bar_height")
        return out
    }
    private fun clampPosition(area: IntArray? = null) {
        val v = card ?: return
        if (!attached || v.width == 0 || v.height == 0) return
        val a = area ?: usableArea()
        lp.x = lp.x.coerceIn(a[0], maxOf(a[0], a[2] - v.width))
        lp.y = lp.y.coerceIn(a[1], maxOf(a[1], a[3] - v.height))
        updateLp()
    }

    // ======= Fade In / Out =======
    private fun fadeTo(v: View, target: Float, onEnd: (() -> Unit)? = null) {
        v.animate().alpha(target).setDuration(FADE_MS).setInterpolator(FADE_INTERPOLATOR).withEndAction { onEnd?.invoke() }.start()
    }
    private fun showCard() {
        val v = card ?: return
        if (shown || stopping) return
        shown = true
        armDim()
        v.animate().cancel()
        if (attached) {
            fadeTo(v, 1f)
            return
        }
        v.alpha = 0f
        if (runCatching { wm.addView(v, lp) }.isFailure) {
            shown = false
            stopSelf()
            return
        }
        attached = true
        v.doOnPreDraw {
            clampPosition()
            v.postOnAnimation { if (shown) fadeTo(v, 1f) }
        }
    }
    private fun hideCard() {
        val v = card ?: return
        if (!shown) return
        shown = false
        v.animate().cancel()
        if (!attached) return
        fadeTo(v, 0f) {
            if (!shown) {
                removeView(v)
                if (card === v) attached = false
            }
        }
    }
    private fun removeView(v: View) { try { wm.removeView(v) } catch (_: Exception) {} }
    private fun removeCardWithFade() {
        optRunning = false
        choreographer.removeFrameCallback(optFrame)
        val v = card ?: return
        dimJob?.cancel()
        alphaAnim?.cancel()
        modeAnimator?.cancel()
        modeAnimator = null
        modeAnimating = false
        card = null
        v.animate().cancel()
        shown = false
        if (!attached) return
        attached = false
        if (v.alpha <= 0.01f) removeView(v) else fadeTo(v, 0f) { removeView(v) }
    }

    // ======= Options =======
    private fun loadPrefs() {
        showCpu    = prefs.getBoolean("overlay_show_cpu", true)
        showGpu    = prefs.getBoolean("overlay_show_gpu", true)
        showRam    = prefs.getBoolean("overlay_show_ram", true)
        showCpuT   = prefs.getBoolean("overlay_show_cpu_temp", true)
        showGpuT   = prefs.getBoolean("overlay_show_gpu_temp", true)
        showBattT  = prefs.getBoolean("overlay_show_batt_temp", true)
        fahrenheit = prefs.getBoolean("temp_fahrenheit_unit", false)
        showUsed   = prefs.getBoolean("show_memory", true)
        compactTarget   = prefs.getBoolean("overlay_compact", false)
        transparencyPct = prefs.getInt("overlay_transparency", 10).coerceIn(0, 50)
        autoDim = prefs.getBoolean("overlay_autodim", true)
        armDim()
        val m = listOf(showCpu to DeviceStatus.NEED_CPU, showGpu to DeviceStatus.NEED_GPU, showRam to DeviceStatus.NEED_RAM,
            showCpuT to DeviceStatus.NEED_CPU_TEMP, showGpuT to DeviceStatus.NEED_GPU_TEMP, showBattT to DeviceStatus.NEED_BATT_TEMP)
            .fold(0) { acc, (on, flag) -> if (on) acc or flag else acc }
        val added = m and DeviceStatus.overlayNeeds.inv()
        DeviceStatus.overlayNeeds = m
        if (added != 0) DeviceStatus.kickSample()
    }

    // ======= Render Logic =======
    private fun setVis(v: View, on: Boolean) {
        val t = if (on) View.VISIBLE else View.GONE
        if (v.visibility != t) v.visibility = t
    }
    private fun setTxt(tv: TextView, s: String, tint: Boolean = true) {
        if (tint) {
            val c = if (locked) LOST_COLOR else Color.WHITE
            if (tv.currentTextColor != c) tv.setTextColor(c)
        }
        if (tv.text.contentEquals(s)) return
        tv.text = s
        val p = tv.layoutParams
        if (p.width == 0) {
            tv.requestLayout()
            widthDirty = true
        } else {
            val w = tv.paint.measureText(s).toInt() + 1
            if (w > p.width) {
                p.width = w
                tv.layoutParams = p
                widthDirty = true
            }
        }
    }
    private fun fmtPct(x: Int) = "${x.fmt()}%"
    private fun fmtMhz(x: Int) = if (x == 0) sIdle else "${x.fmt()} MHz"
    private fun fmtTemp(c: Float) = if (fahrenheit) "${(c * 9 / 5 + 32).fmt()} °F" else "${c.fmt()} °C"
    private fun fmtGb(kb: Long) = (kb / 1048576f).fmt(decimals = 2)
    private fun avgUsage(p: DeviceStatus.ParsedData, from: Int, to: Int): Int {
        var sum = 0
        for (i in from until to) sum += p.cpuUsages[i]
        return sum / (to - from)
    }
    private fun maxFreq(p: DeviceStatus.ParsedData, from: Int, to: Int): Int {
        var max = 0
        for (i in from until to) if (p.cpuFreqs[i] > max) max = p.cpuFreqs[i]
        return max
    }
    private fun ramPct(p: DeviceStatus.ParsedData): Int {
        val used = p.memTotalKb - p.memAvailKb
        val usedPct = if (p.memTotalKb > 0) ((used * 100) / p.memTotalKb).toInt().coerceIn(0, 100) else 0
        return if (showUsed) usedPct else 100 - usedPct
    }
    private fun fillNormal(p: DeviceStatus.ParsedData?, okCpu: Boolean, okGpu: Boolean, okRam: Boolean, okTc: Boolean, okTg: Boolean, okTb: Boolean) {
        if (okCpu) {
            setTxt(tvECores, p?.let { "${fmtPct(avgUsage(it, 0, 4))} | ${fmtMhz(maxFreq(it, 0, 4))}" } ?: LOST_LOAD)
            setTxt(tvPCores, p?.let { "${fmtPct(avgUsage(it, 4, 8))} | ${fmtMhz(maxFreq(it, 4, 8))}" } ?: LOST_LOAD)
        }
        if (okGpu) setTxt(tvGpu, p?.let { "${fmtPct(it.gpuUtil)} | ${fmtMhz(it.gpuClockMhz)}" } ?: LOST_LOAD)
        if (okRam) {
            setTxt(tvRamLabel, getString(if (p == null) R.string.device_overlay_ram else if (showUsed) R.string.device_ramused_name else R.string.device_ramfree_name), tint = false)
            setTxt(tvRam, p?.let { "${fmtGb(if (showUsed) it.memTotalKb - it.memAvailKb else it.memAvailKb)} / ${fmtGb(it.memTotalKb)} GB" } ?: LOST_VALUE)
        }
        if (okTc) setTxt(tvTCpu, p?.let { fmtTemp(it.cpuTempC) } ?: LOST_VALUE)
        if (okTg) setTxt(tvTGpu, p?.let { fmtTemp(it.gpuTempC) } ?: LOST_VALUE)
        if (okTb) setTxt(tvTBatt, p?.let { fmtTemp(it.batteryTempC) } ?: LOST_VALUE)
    }
    private fun fillCompact(p: DeviceStatus.ParsedData?, okCpu: Boolean, okGpu: Boolean, okRam: Boolean) {
        if (okCpu) {
            setTxt(tvKCpu, p?.let { fmtPct(avgUsage(it, 0, 8)) } ?: LOST_PCT)
            setTxt(tvKCpuF, p?.let { fmtMhz(maxFreq(it, 0, 8)) } ?: LOST_VALUE)
        }
        if (okGpu) {
            setTxt(tvKGpu, p?.let { fmtPct(it.gpuUtil) } ?: LOST_PCT)
            setTxt(tvKGpuF, p?.let { fmtMhz(it.gpuClockMhz) } ?: LOST_VALUE)
        }
        if (okRam) {
            setTxt(tvKRam, p?.let { fmtPct(ramPct(it)) } ?: LOST_PCT)
            setTxt(tvKRamL, if (p == null) LOST_VALUE else getString(if (showUsed) R.string.device_overlay_used else R.string.device_overlay_free))
        }
    }
    private fun refresh() {
        if (card == null || stopping) return
        val targetCompact = compactTarget
        val p = if (locked) null else lastSample
        if (!locked && p == null) {
            syncModeInstant(targetCompact)
            if (!rootChecking) hideCard()
            return
        }
        val m = p?.mask ?: DeviceStatus.FULL_MASK
        val full = !targetCompact
        val okCpu = showCpu  && (m and DeviceStatus.NEED_CPU) != 0
        val okGpu = showGpu  && (m and DeviceStatus.NEED_GPU) != 0
        val okRam = showRam  && (m and DeviceStatus.NEED_RAM) != 0
        val okTc  = full && showCpuT  && (m and DeviceStatus.NEED_CPU_TEMP) != 0
        val okTg  = full && showGpuT  && (m and DeviceStatus.NEED_GPU_TEMP) != 0
        val okTb  = full && showBattT && (m and DeviceStatus.NEED_BATT_TEMP) != 0
        val anyTemp = okTc || okTg || okTb
        if (!(okCpu || okGpu || okRam || anyTemp)) {
            if (!(showCpu || showGpu || showRam || (full && (showCpuT || showGpuT || showBattT)))) {
                syncModeInstant(targetCompact)
                hideCard()
            }
            return
        }
        val modeChanged = targetCompact != modeCompact
        if (modeChanged) modeCompact = targetCompact
        if (modeCompact) fillCompact(p, okCpu, okGpu, okRam)
        else fillNormal(p, okCpu, okGpu, okRam, okTc, okTg, okTb)
        val key = (if (okCpu) 1 else 0) or (if (okGpu) 2 else 0) or (if (okRam) 4 else 0) or
                  (if (okTc) 8 else 0) or (if (okTg) 16 else 0) or (if (okTb) 32 else 0) or
                  (if (modeCompact) 128 else 0)
        val keyChanged = key != layoutKey
        if (keyChanged) {
            val first = layoutKey < 0
            layoutKey = key
            val w = wanted(okCpu, okGpu, okRam, okTc, okTg, okTb, anyTemp)
            if (!first && !modeChanged && !modeAnimating && attached && shown) retarget(w) else applyOptions(w)
        }
        val relayout = keyChanged || widthDirty
        widthDirty = false
        if (modeChanged && attached && shown) startModeTransition()
        else if (modeChanged) applyModeInstant()
        else if (relayout && !optRunning) {
            applyWindowSize()
            postClamp()
        }
        showCard()
    }
}

// ======= Overlay Controller =======
object OverlayController {
    suspend fun start(context: Context, guru: GuruAPIs): Boolean {
        if (!Settings.canDrawOverlays(context)) withContext(Dispatchers.IO) { guru.exec("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow") }
        if (!Settings.canDrawOverlays(context)) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {}
            return false
        }
        return runCatching { ContextCompat.startForegroundService(context, Intent(context, OverlayService::class.java)) }.isSuccess
    }
    fun stop(context: Context) {
        if (!OverlayService.running) return
        runCatching { context.startService(Intent(context, OverlayService::class.java).setAction(OverlayService.ACTION_STOP)) }
            .onFailure { context.stopService(Intent(context, OverlayService::class.java)) }
    }
    fun closeForOptimization(context: Context) {
        if (!OverlayService.running) return
        runCatching { context.startService(Intent(context, OverlayService::class.java).setAction(OverlayService.ACTION_OPTIMIZING)) }
            .onFailure { stop(context) }
    }
}
