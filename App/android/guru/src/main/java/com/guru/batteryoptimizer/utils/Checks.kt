package com.guru.batteryoptimizer.utils
import com.guru.batteryoptimizer.R
import com.guru.batteryoptimizer.MainActivity
import com.guru.batteryoptimizer.core.AppState.CheckStep
import com.guru.batteryoptimizer.core.AppState.DialogPhase
import com.guru.batteryoptimizer.core.applyDialogIcon
import com.guru.batteryoptimizer.core.inflateDialogView
import com.guru.batteryoptimizer.core.isMonetActive
import com.guru.batteryoptimizer.core.OverlayController
import com.guru.batteryoptimizer.core.setupScrollIndicators
import com.guru.batteryoptimizer.core.styleDialog
import com.guru.batteryoptimizer.fragments.DeviceStatus
import com.guru.batteryoptimizer.utils.GuruFunctions.Fmt.fmt

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SeslProgressBar
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.io.File

class Checks(private val activity: MainActivity, val guru: GuruAPIs, private val onLoadingDone: (suspend () -> Unit)? = null) {
    private val state get() = activity.appState
    private val scope get() = activity.lifecycleScope
    private var loadingDialog: AlertDialog? = null
    private var loadingDialogMessage: AppCompatTextView? = null
    private var fatalDialog: AlertDialog? = null
    private var loadingStarted = false
    private var rootCheckRunning = false
    private var checkAppInstalledRunning = false
    private var checksPassed: Boolean
        get() = state.checksPassed
        set(value) { state.checksPassed = value }
    val batteryHealthText: String
        get() {
            val health = state.batteryHealthRaw
            val cycles = state.batteryCyclesRaw
            return if (health != null && cycles != null)
                "${health.toIntOrNull()?.fmt() ?: health}% / ${cycles.toFloatOrNull()?.fmt() ?: cycles} ${activity.getString(R.string.device_batterycycles)}"
            else
                activity.getString(R.string.device_batteryunknown)
        }
    var lostRootDetected: Boolean
        get() = state.lostRootDetected
        set(value) { state.lostRootDetected = value }
    private fun applyDotsProgress(bar: SeslProgressBar?) {
        if (activity.isMonetActive()) bar?.indeterminateDrawable = ContextCompat.getDrawable(activity, R.drawable.progress_dots_monet)
    }
    private fun setOverlay(visible: Boolean) {
        state.themeOverlayVisible = visible
        state.themeOverlayAlpha = 1f
        if (activity.isDestroyed) return
        activity.themeOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        activity.themeOverlay.alpha = 1f
    }
    companion object {
        private fun sdk(major: Int, minor: Int = 0) = major * 100_000 + minor
        private val MAX_SDK = sdk(37)
        fun isAndroidUnsupported() = (if (Build.VERSION.SDK_INT >= 36) Build.VERSION.SDK_INT_FULL else sdk(Build.VERSION.SDK_INT)) > MAX_SDK
        private val supportedModels = listOf("SM-G960F", "SM-G960N", "SM-G965F", "SM-G965N", "SM-N960F", "SM-N960N", "SM-N770F")
        private const val SCRIPT_PATH = "/data/data/com.guru.batteryoptimizer/guru.sh"
        private const val MODULE_SCRIPT = "/data/adb/modules/battery-guru-optimizer-9810/boot-completed.sh"
        private const val BETA_NAME = "com.guru.batteryoptimizer.beta"
    }

    // ======= Entry Point =======
    fun start() {
        if (loadingStarted) return
        loadingStarted = true
        state.currentCheckStep = CheckStep.NOT_STARTED
        state.restoreLoadingDialog = false
        state.monitoringReadyFlag = false
        scope.launch { runCheckSequence() }
    }
    fun destroy() {
        listOf(loadingDialog, fatalDialog).forEach {
            it?.window?.setWindowAnimations(0)
            it?.dismiss()
        }
        loadingDialog = null
        fatalDialog = null
    }
    fun detach() {
        loadingDialog = null
        loadingDialogMessage = null
        fatalDialog = null
    }

    // ======= Recreation Re-attach =======
    fun reattach() {
        when (state.dialogPhase) {
            DialogPhase.LOADING -> {
                state.themeOverlayFade?.cancel()
                state.themeOverlayFade = null
                setOverlay(true)
                if (state.restoreLoadingDialog) showLoadingDialog(state.loadingMessage, isRestore = true)
                if (!checksPassed && state.currentCheckStep != CheckStep.DONE) scope.launch { runCheckSequence(resume = true) }
            }
            DialogPhase.FATAL_ROOT -> showFatalDialog(R.string.checks_fatalroottitle, R.string.checks_fataltootmsg, noDim = true, isRestore = true)
            DialogPhase.FATAL_DEVICE -> showFatalDialog(R.string.checks_fataldevicetitle, R.string.checks_fataldevicemsg, noDim = true, isRestore = true)
            DialogPhase.FATAL_ANDROID -> showFatalDialog(R.string.checks_fatalandroidtitle, R.string.checks_fatalandroidmsg, noDim = true, isRestore = true)
            DialogPhase.APP_DISABLED -> showFatalDialog(R.string.checks_appdisabledtitle, R.string.checks_appdisabledmsg, noDim = !checksPassed, isRestore = true)
            DialogPhase.FATAL_ROOT_LOST -> {
                lostRootDetected = true
                showFatalDialog(R.string.checks_fatalrootlosttitle, R.string.checks_fatalrootlostmsg, noDim = !checksPassed, isRestore = true)
            }
            DialogPhase.WHATSNEW,
            DialogPhase.NONE -> {
                if (checksPassed || state.currentCheckStep == CheckStep.DONE) setOverlay(false)
                else if (!state.loadingStarted) {
                    loadingStarted = false
                    start()
                }
            }
        }
    }

    // ======= Root Checker =======
    fun reCheckRoot() {
        if (!checksPassed || lostRootDetected || rootCheckRunning) return
        scope.launch {
            rootCheckRunning = true
            try {
                val result = withContext(Dispatchers.IO) { JSONObject(guru.isRoot()) }
                if (result.optBoolean("success", false) && !result.optBoolean("hasRoot", false)) showRootLostDialog()
            } catch (_: Exception) {
            } finally {
                rootCheckRunning = false
                activity.isBlocked = false
            }
        }
    }
    fun attachFocusCheck(dialog: AlertDialog) {
        val original = dialog.window?.callback ?: return
        dialog.window?.callback = object : Window.Callback by original {
            override fun onWindowFocusChanged(hasFocus: Boolean) {
                original.onWindowFocusChanged(hasFocus)
                if (hasFocus && checksPassed && !lostRootDetected) reCheckRoot()
            }
        }
    }
    private fun showRootLostDialog() {
        if (lostRootDetected) return
        lostRootDetected = true
        DeviceStatus.rootLost.value = true
        state.onMonitoringError?.invoke()
        guru.cancelRunningOperations = true
        guru.cancelActiveDownload()
        scope.launch {
            activity.runOnUiThread {
                clearLoadingDialog()
                state.dialogPhase = DialogPhase.FATAL_ROOT_LOST
                showAfterDismissingDialogs {
                    showFatalDialog(R.string.checks_fatalrootlosttitle, R.string.checks_fatalrootlostmsg, noDim = !checksPassed)
                }
            }
        }
    }
    private fun showAfterDismissingDialogs(show: () -> Unit) {
        if (!activity.dismissActiveFragmentDialog(onDismissed = show) && !activity.updater.dismissActiveDialog(onDismissed = show)) show()
    }
    fun checkAppInstalled() {
        if (!checksPassed || lostRootDetected || checkAppInstalledRunning) return
        checkAppInstalledRunning = true
        scope.launch {
            try { checkGuruAppInstalled() }
            catch (_: Exception) {}
            finally {
                checkAppInstalledRunning = false
                activity.isBlocked = false
            }
        }
    }
    private suspend fun checkGuruAppInstalled(): Boolean {
        if (runCatching { activity.packageManager.getPackageInfo(BETA_NAME, 0) }.isFailure) return false
        guru.cancelRunningOperations = true
        guru.cancelActiveDownload()
        OverlayController.closeForOptimization(activity.applicationContext)
        clearLoadingDialog()
        withContext(Dispatchers.IO) { guru.exec("rm -f $SCRIPT_PATH") }
        state.dialogPhase = DialogPhase.APP_DISABLED
        activity.runOnUiThread { showAfterDismissingDialogs { showFatalDialog(R.string.checks_appdisabledtitle, R.string.checks_appdisabledmsg, noDim = !checksPassed) } }
        return true
    }

    // ======= Battery Capacity =======
    private suspend fun fetchBatteryCapacity() {
        try {
            val raw = withContext(Dispatchers.IO) { guru.exec("v=; read -r v 2>/dev/null < /sys/class/power_supply/battery/charge_full; echo \"\$v\"") }.trim()
            state.batteryCapacityMah = raw.toLongOrNull()?.let { (it / 1000).toInt() }
        } catch (_: Exception) { state.batteryCapacityMah = null }
        finally { withContext(Dispatchers.Main) { state.onBatteryCapacityReady?.invoke() } }
    }

    // ======= Battery Health =======
    private suspend fun fetchBatteryHealth() {
        try {
            val values = withContext(Dispatchers.IO) { guru.exec("a=; b=; read a 2>/dev/null < /sys/class/power_supply/battery/fg_asoc; read b 2>/dev/null < /efs/FactoryApp/batt_discharge_level; echo \"\$a:\$b\"") }.trim().split(':')
            state.batteryHealthRaw = values.getOrNull(0)?.toIntOrNull()?.takeIf { it in 1..100 }?.toString()
            state.batteryCyclesRaw = values.getOrNull(1)?.toIntOrNull()?.toString()?.let { if (it.length >= 3) it.dropLast(2) + "." + it[it.length - 2] else it }
        } catch (_: Exception) {
            state.batteryHealthRaw = null
            state.batteryCyclesRaw = null
        } finally { withContext(Dispatchers.Main) { state.onBatteryHealthReady?.invoke() } }
    }

    // ======= Dialog (Loading) =======
    private fun showLoadingDialog(message: String, isRestore: Boolean = false) {
        activity.runOnUiThread {
            if (loadingDialog?.isShowing == true) {
                loadingDialogMessage?.text = message
                return@runOnUiThread
            }
            try {
                val builder = AlertDialog.Builder(activity)
                val titleView = activity.inflateDialogView(builder, R.xml.dialog_loading_title)
                titleView.findViewById<AppCompatTextView>(R.id.dialog_title).text = activity.getString(R.string.checksloading_title)
                val messageView = activity.inflateDialogView(builder, R.xml.dialog_message)
                val msgTextView = messageView.findViewById<AppCompatTextView>(R.id.dialog_message)
                applyDotsProgress(titleView.findViewById(R.id.dialog_loading_progress))
                msgTextView.text = message
                loadingDialogMessage = msgTextView
                setupScrollIndicators(messageView)
                val dialog = builder.setCustomTitle(titleView).setView(messageView).setCancelable(false).create()
                loadingDialog = dialog
                dialog.styleDialog()
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                dialog.setOnDismissListener { dialog.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                dialog.show()
                if (isRestore) dialog.window?.setWindowAnimations(R.style.DialogAnimationNoEnter)
                dialog.window?.setDimAmount(0f)
                state.restoreLoadingDialog = true
                activity.isBlocked = true
            } catch (_: Exception) {
                loadingDialog = null
                loadingDialogMessage = null
            }
        }
    }

    // ======= Dialog (Dismiss) =======
    private fun clearLoadingDialog() {
        loadingDialog?.dismiss()
        loadingDialog = null
        loadingDialogMessage = null
    }
    private fun dismissLoadingDialog() {
        activity.runOnUiThread {
            clearLoadingDialog()
            state.restoreLoadingDialog = false
        }
    }
    private fun dismissWithFade() {
        activity.runOnUiThread {
            try {
                state.restoreLoadingDialog = false
                state.themeOverlayAnimating = false
                checksPassed = true
                state.currentCheckStep = CheckStep.DONE
                state.dialogPhase = DialogPhase.NONE
                clearLoadingDialog()
                if (activity.isDestroyed) {
                    setOverlay(false)
                    state.onOverlayDismiss?.invoke()
                    return@runOnUiThread
                }
                val overlay = activity.themeOverlay
                overlay.animate().cancel()
                overlay.visibility = View.VISIBLE
                overlay.alpha = 1f
                overlay.animate()
                    .alpha(0f)
                    .setDuration(300)
                    .withEndAction {
                        setOverlay(false)
                        activity.isBlocked = false
                        scope.launch { onLoadingDone?.invoke() }
                        reCheckRoot()
                    }
                    .start()
            } catch (_: Exception) {
                setOverlay(false)
                activity.isBlocked = false
                reCheckRoot()
            }
        }
    }

    // ======= Dialog (Fatal Error) =======
    private fun showFatalDialog(@StringRes title: Int, @StringRes message: Int, noDim: Boolean = false, isRestore: Boolean = false) {
        activity.runOnUiThread {
            if (fatalDialog?.isShowing == true || activity.isDestroyed) return@runOnUiThread
            state.restoreLoadingDialog = false
            state.themeOverlayAnimating = false
            try {
                activity.themeOverlay.animate().cancel()
                val dialog = buildIconDialog(activity.getString(title), activity.getString(message), R.drawable.ic_dialog_error)
                    .setPositiveButton(activity.getString(R.string.checks_closeapp)) { _, _ -> guru.closeApp() }
                    .create()
                fatalDialog = dialog
                dialog.styleDialog()
                dialog.show()
                if (isRestore) dialog.window?.setWindowAnimations(R.style.DialogAnimationNoEnter)
                if (noDim) dialog.window?.setDimAmount(0f)
                activity.isBlocked = false
            } catch (_: Exception) { guru.closeApp() }
        }
    }

    // ======= Dialog Builder =======
    fun buildIconDialog(title: String, message: String, icon: Int): AlertDialog.Builder {
        val builder = AlertDialog.Builder(activity)
        val titleView = activity.inflateDialogView(builder, R.xml.dialog_icon_title)
        val titleText = titleView.findViewById<AppCompatTextView>(R.id.dialog_title).apply { text = title }
        val messageView = activity.inflateDialogView(builder, R.xml.dialog_message)
        messageView.findViewById<AppCompatTextView>(R.id.dialog_message).text = message
        applyDialogIcon(activity, titleText, icon, tint = false)
        setupScrollIndicators(messageView)
        return builder.setCustomTitle(titleView).setView(messageView).setCancelable(false)
    }

    // ======= Deploy Script =======
    private fun gmsState() = runCatching {
        val service = ComponentName("com.google.android.gms", "com.google.android.gms.chimera.GmsIntentOperationService")
        if (activity.packageManager.getComponentEnabledSetting(service) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) "disable" else "enable"
    }.getOrDefault("")
    private suspend fun deployGuruScript() {
        try {
            val gf = GuruFunctions(guru, activity)
            gf.detectSupport()
            val escaped = gf.buildScript().replace("'", "'\\''")
            guru.exec("rm -f $MODULE_SCRIPT; mkdir -p \$(dirname $SCRIPT_PATH) && printf '%s' '$escaped' > $SCRIPT_PATH && chmod 755 $SCRIPT_PATH")
            guru.exec("[ -x $SCRIPT_PATH ] && GMS=${gmsState()} sh $SCRIPT_PATH")
        } catch (_: Exception) {}
    }

    // ======= Check Sequence =======
    private fun pending(step: CheckStep) = state.currentCheckStep.ordinal < step.ordinal
    private fun failCheck(phase: DialogPhase, @StringRes title: Int, @StringRes message: Int) {
        dismissLoadingDialog()
        state.dialogPhase = phase
        showFatalDialog(title, message, noDim = true)
    }
    private fun updatePhase(phase: DialogPhase, message: String) {
        state.dialogPhase    = phase
        state.loadingMessage = message
        state.restoreLoadingDialog = (phase == DialogPhase.LOADING)
        activity.runOnUiThread { loadingDialogMessage?.text = message }
    }
    private suspend fun runCheckSequence(resume: Boolean = false) {
        try {
            if (!resume) {
                showLoadingDialog(activity.getString(R.string.checks_checkingrequirements))
                delay(100)
            } else {
                if (!state.restoreLoadingDialog) showLoadingDialog(state.loadingMessage)
                state.restoreLoadingDialog = false
            }
            // Checking Root
            if (pending(CheckStep.CHECKING_ROOT)) {
                state.currentCheckStep = CheckStep.CHECKING_ROOT
                updatePhase(DialogPhase.LOADING, activity.getString(R.string.checks_checkingrequirements))
                if (!withContext(Dispatchers.IO) { JSONObject(guru.isRoot()) }.optBoolean("hasRoot", false)) {
                    failCheck(DialogPhase.FATAL_ROOT, R.string.checks_fatalroottitle, R.string.checks_fataltootmsg)
                    return
                }
            }
            delay(10)
            // Checking Device Support
            if (pending(CheckStep.CHECKING_DEVICE)) {
                state.currentCheckStep = CheckStep.CHECKING_DEVICE
                if (withContext(Dispatchers.IO) { JSONObject(guru.getDeviceInfo()) }.optString("model", "") !in supportedModels) {
                    failCheck(DialogPhase.FATAL_DEVICE, R.string.checks_fataldevicetitle, R.string.checks_fataldevicemsg)
                    return
                }
            }
            delay(10)
            // Checking Android Version
            if (pending(CheckStep.CHECKING_ANDROID)) {
                state.currentCheckStep = CheckStep.CHECKING_ANDROID
                if (isAndroidUnsupported()) {
                    withContext(Dispatchers.IO) { guru.exec("rm -f $SCRIPT_PATH") }
                    failCheck(DialogPhase.FATAL_ANDROID, R.string.checks_fatalandroidtitle, R.string.checks_fatalandroidmsg)
                    return
                }
            }
            delay(10)
            // Checking App Installed
            if (pending(CheckStep.CHECKING_APPINSTALLED)) {
                state.currentCheckStep = CheckStep.CHECKING_APPINSTALLED
                if (checkGuruAppInstalled()) return
            }
            delay(10)
            // Checking Settings
            if (pending(CheckStep.CHECKING_SETTINGS)) {
                state.currentCheckStep = CheckStep.CHECKING_SETTINGS
                val firstRun = !resume && !File(SCRIPT_PATH).exists()
                updatePhase(DialogPhase.LOADING, activity.getString(if (firstRun) R.string.checks_setupsettings else R.string.checks_checkingsettings))
                if (firstRun) delay(100)
                if (!resume) {
                    state.guruScriptJob?.cancel()
                    state.guruScriptJob = state.persistentScope.launch(Dispatchers.IO) {
                        deployGuruScript()
                        fetchBatteryHealth()
                        fetchBatteryCapacity()
                    }
                    state.guruScriptJob?.join()
                    withContext(Dispatchers.Main) { activity.applyTabSupport() }
                }
                withContext(Dispatchers.Main) { state.monitoringReadyFlag = true; state.onMonitoringReady?.invoke() }
                withTimeoutOrNull(1500) { DeviceStatus.sample.first { it != null && it.mask == DeviceStatus.FULL_MASK } }
            }
            delay(10)
            if (resume) {
                state.persistentScope.launch {
                    state.guruScriptJob?.join()
                    withContext(Dispatchers.Main) { dismissWithFade() }
                }
                return
            }
            delay(10)
            dismissWithFade()
        } catch (_: Exception) {
            state.restoreLoadingDialog = false
            dismissWithFade()
        }
    }
}
