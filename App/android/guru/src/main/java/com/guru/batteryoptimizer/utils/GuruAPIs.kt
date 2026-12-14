package com.guru.batteryoptimizer.utils

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

class GuruAPIs(private val context: Context) {
    // ======= Objet Variables =======
    companion object { init { Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).setTimeout(10)) } }
    private var currentActivity: WeakReference<Activity>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val apkFile by lazy(LazyThreadSafetyMode.NONE) { File(context.cacheDir, "update.apk") }
    private fun runOnUiThread(block: () -> Unit) = mainHandler.post(block)
    @Volatile var cancelRunningOperations: Boolean = false

    // ======= Download State =======
    private var onProgressCallback: ((Int) -> Unit)? = null
    private var onCompleteCallback: (() -> Unit)? = null
    private var onCancelCallback: (() -> Unit)? = null
    private var onErrorCallback: (() -> Unit)? = null
    var isDownloading: Boolean = false
        private set
    var downloadProgress: Int = 0
        private set
    var downloadCompletedWhileDetached: Boolean = false
    private val downloadCancelFlag = AtomicBoolean(false)
    private val optimizeCancelFlag = AtomicBoolean(false)
    fun reattachDownloadCallbacks(
        onProgress: ((Int) -> Unit)?,
        onComplete: () -> Unit,
        onCancel: () -> Unit,
        onError: () -> Unit
    ) {
        onProgressCallback = onProgress
        onCompleteCallback = onComplete
        onCancelCallback   = onCancel
        onErrorCallback    = onError
    }
    fun detachDownloadCallbacks() {
        onProgressCallback = null
        onCompleteCallback = null
        onCancelCallback   = null
        onErrorCallback    = null
    }
    fun cancelActiveDownload() { downloadCancelFlag.set(true) }

    // ======= Reset State =======
    var isResetting: Boolean = false
        private set

    // ======= Optimizing Apps State =======
    var isAppOptimizing: Boolean = false
        private set
    var onOptimizeProgress: ((Int) -> Unit)? = null
    var onOptimizeComplete: (() -> Unit)? = null
    var onOptimizeCancel: (() -> Unit)? = null
    fun cancelActiveOptimize() { optimizeCancelFlag.set(true) }
    private fun optimizeCancelled() = cancelRunningOperations || optimizeCancelFlag.get()
    private fun finishOptimizeCancelled() {
        isAppOptimizing = false
        runOnUiThread { onOptimizeCancel?.invoke() }
    }

    // ======= Helpers =======
    private fun errorJson(e: Throwable) = JSONObject().put("success", false).put("error", e.message).toString()

    // ======= Download File Helper =======
    private fun downloadFile(urlStr: String, outFile: File, onProgress: ((Int) -> Unit)?, isCancelled: () -> Boolean) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout    = 10_000
            connect()
        }
        try {
            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            var lastPercent = -1
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buffer = ByteArray(32768)
                    var bytes: Int
                    while (input.read(buffer).also { bytes = it } != -1) {
                        if (isCancelled()) throw CancellationException("Download cancelled")
                        output.write(buffer, 0, bytes)
                        downloaded += bytes
                        if (totalBytes > 0) {
                            val percent = ((downloaded * 100) / totalBytes).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress?.invoke(percent)
                            }
                        }
                    }
                }
            }
        } finally { conn.disconnect() }
    }
    private fun downloadFileWithRetry(urlStr: String, outFile: File, onProgress: ((Int) -> Unit)?, isCancelled: () -> Boolean) {
        val retryDeadline = System.currentTimeMillis() + 10_000L
        var lastException: Exception? = null
        do {
            if (isCancelled()) throw CancellationException("Download cancelled")
            try {
                downloadFile(urlStr, outFile, onProgress, isCancelled)
                return
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                lastException = e
                if (System.currentTimeMillis() < retryDeadline) Thread.sleep(500L)
            }
        } while (System.currentTimeMillis() < retryDeadline)
        throw lastException
    }

    // ============ APIs (ROOT) ============
    // isRoot
    fun isRoot(): String = runCatching {
        val cached = Shell.getCachedShell()
        val hasRoot = if (cached != null && cached.isAlive) {
            runCatching {
                Shell.Builder.create()
                    .setFlags(Shell.FLAG_MOUNT_MASTER)
                    .setTimeout(5)
                    .build("su")
                    .use { it.isRoot }
            }.getOrDefault(false).also { if (!it) closeShell() }
        } else {
            closeShell()
            Shell.getShell().isRoot
        }
        JSONObject().put("success", true).put("hasRoot", hasRoot).toString()
    }.getOrElse { e -> JSONObject().put("success", false).put("hasRoot", false).put("error", e.message).toString() }
    // getDeviceInfo
    fun getDeviceInfo(): String = runCatching {
        val model = Shell.cmd("getprop ro.boot.em.model").exec().out.firstOrNull()?.trim().orEmpty()
        JSONObject().put("success", true).put("model", model).toString()
    }.getOrElse { errorJson(it) }
    // downloadUpdate
    fun downloadUpdate(
        url: String,
        onProgress: ((Int) -> Unit)? = null,
        onComplete: () -> Unit,
        onCancel: () -> Unit,
        onError: () -> Unit
    ) {
        downloadCancelFlag.set(false)
        isDownloading = true
        downloadProgress = 0
        reattachDownloadCallbacks(onProgress, onComplete, onCancel, onError)
        Thread {
            runCatching {
                downloadFileWithRetry(url, apkFile, onProgress = { percent ->
                    downloadProgress = percent
                    runOnUiThread { onProgressCallback?.invoke(percent) }
                }, isCancelled = { downloadCancelFlag.get() || cancelRunningOperations })
                isDownloading = false
                if (cancelRunningOperations) {
                    apkFile.delete()
                    return@runCatching
                }
                if (onCompleteCallback != null) runOnUiThread { onCompleteCallback?.invoke() }
                else downloadCompletedWhileDetached = true
            }.onFailure { e ->
                isDownloading = false
                apkFile.delete()
                if (!cancelRunningOperations) runOnUiThread { if (e is CancellationException) onCancelCallback?.invoke() else onErrorCallback?.invoke() }
            }
        }.start()
    }
    // installCachedUpdate
    fun installCachedUpdate(onError: () -> Unit) {
        Thread {
            if (cancelRunningOperations) return@Thread
            runCatching {
                Thread.sleep(100)
                if (cancelRunningOperations) return@Thread
                Thread.sleep(1500)
                if (cancelRunningOperations) return@Thread
                if (!apkFile.exists()) throw Exception("APK not found in cache")
                Shell.cmd("pm install -r ${apkFile.absolutePath}").exec()
                apkFile.delete()
                runOnUiThread {
                    android.os.Process.killProcess(android.os.Process.myPid())
                    System.exit(0)
                }
            }.onFailure { runOnUiThread { onError() } }
        }.start()
    }
    // resetToDefault
    fun resetToDefault() {
        if (isResetting) return
        isResetting = true
        Thread {
            if (cancelRunningOperations) { isResetting = false; return@Thread }
            try {
                val base = "/data/data/com.guru.batteryoptimizer"
                val dest = "$base/guru.sh"
                val escaped = GuruFunctions(this@GuruAPIs, context).buildScript(defaults = true).replace("'", "'\\''")
                Thread.sleep(1600)
                if (cancelRunningOperations) { isResetting = false; return@Thread }
                exec("printf '%s' '$escaped' > $dest; chmod 755 $dest; sh $dest; find $base -mindepth 1 -maxdepth 1 -exec rm -rf {} +")
                Thread.sleep(100)
                runOnUiThread { closeApp() }
            } catch (_: Exception) {}
        }.start()
    }
    // optimizeAllApps
    fun optimizeAllApps() {
        if (isAppOptimizing) return
        isAppOptimizing = true
        optimizeCancelFlag.set(false)
        Thread {
            if (optimizeCancelled()) { isAppOptimizing = false; return@Thread }
            try {
                Thread.sleep(500)
                if (optimizeCancelled()) { finishOptimizeCancelled(); return@Thread }
                val packages = exec("pm list packages | cut -d: -f2").lines().map { it.trim() }.filter { it.isNotEmpty() }
                var done = 0
                for (pkg in packages) {
                    if (optimizeCancelled()) { finishOptimizeCancelled(); return@Thread }
                    exec("cmd package compile -m speed-profile \"$pkg\" > /dev/null 2>&1")
                    val percent = ++done * 100 / packages.size
                    runOnUiThread { onOptimizeProgress?.invoke(percent) }
                }
                Thread.sleep(100)
                isAppOptimizing = false
                runOnUiThread { onOptimizeComplete?.invoke() }
            } catch (_: Exception) {}
        }.start()
    }
    // execSafe (exec function)
    private val execScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val pendingJobs = mutableMapOf<String, Deferred<String>>()
    private val execMutex = Mutex()
    suspend fun execSafe(key: String, command: String): String {
        val deferred = execMutex.withLock {
            pendingJobs[key]?.cancel()
            execScope.async { exec(command) }.also { pendingJobs[key] = it }
        }
        return try { deferred.await() }
        catch (_: CancellationException) { "" }
        finally { execMutex.withLock { if (pendingJobs[key] === deferred) pendingJobs.remove(key) } }
    }
    // exec (core function)
    fun exec(command: String): String = runCatching {
        Shell.cmd(command).exec().let { if (it.isSuccess) it.out.joinToString("\n") else "" }
    }.getOrDefault("")

    // ============ APIs (NON ROOT) ============
    // closeApp
    fun closeApp() {
        execScope.cancel()
        closeShell()
        runOnUiThread {
            currentActivity?.get()?.finish()
            mainHandler.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 250)
        }
    }
    fun attachActivity(activity: Activity) { currentActivity = WeakReference(activity) }
    // restartApp
    fun restartApp() {
        runOnUiThread {
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return@runOnUiThread
            context.startActivity(Intent.makeRestartActivityTask(intent.component))
            Runtime.getRuntime().exit(0)
        }
    }
    // closeShell
    fun closeShell() { try { Shell.getCachedShell()?.takeIf { it.isAlive }?.close() } catch (_: Exception) {} }
    // getAppInfo
    fun getAppInfo(): String = runCatching {
        val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        JSONObject()
            .put("success", true)
            .put("versionCode", pInfo.longVersionCode)
            .put("versionName", pInfo.versionName)
            .put("packageName", context.packageName)
            .put("updateUrl", "https://raw.githubusercontent.com/EliezerB03/Battery-GURU-Optimizer/master/App/updater.json")
            .toString()
    }.getOrElse { errorJson(it) }
}
