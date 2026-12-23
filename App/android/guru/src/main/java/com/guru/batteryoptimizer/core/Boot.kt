package com.guru.batteryoptimizer.core
import com.guru.batteryoptimizer.utils.Checks

import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import com.topjohnwu.superuser.Shell
import java.io.File

// Boot Action Behavior
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) try { context.startService(Intent(context, BootService::class.java)) } catch (_: Exception) {}
    }
}

// Boot Service Behavior
class BootService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private companion object {
        const val SCRIPT = "/data/data/com.guru.batteryoptimizer/guru.sh"
        const val MODULE_SCRIPT = "/data/adb/modules/battery-guru-optimizer-9810/boot-completed.sh"
        const val BETA_NAME = "com.guru.batteryoptimizer.beta"
        const val VOLT_MARKER = "voltset_on"
        val PATH_RE   = Regex("""/(?:sys|proc)/[^\s'";|)]+""")
        val HEADER_RE = Regex("""^#-+< (.+) >-+#$""")
        val MARKER_RE = Regex("""^# (\w+)=""")
        val VOLT_RE   = Regex("""^# \w+_volt=""")
        val EXTRA = mapOf(
            "cachedappsopt_on"    to "s:cached_apps_freezer",
            "nsdopt_on"           to "s:nsd_on",
            "forceappsbattopt_on" to "s:forced_app_standby_enabled",
            "thermalset_on"       to "c:gms",
            "battappsmode_set"    to "c:cmd"
        )
        val SETTINGS_KEYS = EXTRA.values.filter { it.startsWith("s:") }.joinToString("|") { it.substring(2) }
    }
    private class Chunk(val title: String?, val lines: MutableList<String>) {
        val paths by lazy(LazyThreadSafetyMode.NONE) { lines.flatMap { l -> PATH_RE.findAll(l).map { it.value } } }
    }

    private fun releaseWakeLock() { wakeLock?.takeIf { it.isHeld }?.release() }
    override fun onCreate() {
        super.onCreate()
        wakeLock = getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BootService::WakeLock")?.also { it.acquire(60_000) }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Thread {
            var shell: Shell? = null
            try {
                Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_MOUNT_MASTER).setTimeout(10))
                shell = Shell.getShell()
                if (shell.isRoot) {
                    Shell.cmd("rm -f $MODULE_SCRIPT").exec()
                    if (File(SCRIPT).exists()) { if (isBlocked()) Shell.cmd("rm -f $SCRIPT").exec() else runScript() }
                }
            } catch (_: Exception) {
            } finally {
                try { shell?.takeIf { it.isAlive }?.close() } catch (_: Exception) {}
                releaseWakeLock()
                stopSelf()
            }
        }.start()
        return START_NOT_STICKY
    }
    private fun isBlocked() = Checks.isAndroidUnsupported() || runCatching { packageManager.getPackageInfo(BETA_NAME, 0) }.isSuccess
    private fun gmsState() = runCatching {
        val service = ComponentName("com.google.android.gms", "com.google.android.gms.chimera.GmsIntentOperationService")
        if (packageManager.getComponentEnabledSetting(service) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) "disable" else "enable"
    }.getOrDefault("")
    private fun runScript() {
        val tmp = File(cacheDir, "guru.sh.tmp")
        val fixed = runCatching { sanitizedScript() }.getOrNull()?.also { tmp.writeText(it) }
        Shell.cmd(*listOfNotNull(fixed?.let { "cat '${tmp.absolutePath}' > $SCRIPT" }, "chmod 755 $SCRIPT", "GMS=${gmsState()} $SCRIPT").toTypedArray()).exec()
        tmp.delete()
    }
    private fun sanitizedScript(): String? {
        val lines = Shell.cmd("cat $SCRIPT").exec().out
        if (lines.isEmpty()) return null
        val chunks = arrayListOf(Chunk(null, ArrayList()))
        for (l in lines) {
            val h = HEADER_RE.matchEntire(l.trim())
            when {
                h != null -> chunks += Chunk(h.groupValues[1], arrayListOf(l))
                l.startsWith("# ====") && chunks.last().title != null -> chunks += Chunk(null, arrayListOf(l))
                else -> chunks.last().lines += l
            }
        }
        val paths = chunks.filter { it.title != null }.flatMapTo(HashSet()) { it.paths }
        val out = Shell.cmd(buildString {
            append("echo ok; ")
            paths.forEach { append("[ -e '$it' ] && echo 'p:$it'; ") }
            append("[ -d /data/data/com.google.android.gms ] && echo c:gms; ")
            append("[ -x /system/bin/cmd ] && echo c:cmd; ")
            append("settings list global 2>/dev/null | grep -oE '^($SETTINGS_KEYS)=' | sed 's/^/s:/;s/=\$//'")
        }).exec().out.mapTo(HashSet()) { it.trim() }
        if ("ok" !in out) return null
        fun exists(p: String) = "p:$p" in out
        var changed = false
        val result = ArrayList<String>(lines.size)
        for (c in chunks) {
            if (c.title == null) { result += c.lines; continue }
            val marker = c.lines.firstNotNullOfOrNull { l -> MARKER_RE.find(l)?.groupValues?.get(1)?.takeIf { it in EXTRA || it == VOLT_MARKER } }
            if (marker == VOLT_MARKER) {
                val kept = ArrayList<String>(c.lines.size)
                var i = 0
                while (i < c.lines.size) {
                    val l = c.lines[i]
                    val next = c.lines.getOrNull(i + 1)
                    val nextPath = next?.let { PATH_RE.find(it)?.value }
                    if (next != null && nextPath != null && VOLT_RE.containsMatchIn(l)) {
                        if (exists(nextPath)) { kept += l; kept += next }
                        i += 2
                    } else { kept += l; i++ }
                }
                if (kept.none { VOLT_RE.containsMatchIn(it) }) { changed = true; continue }
                if (kept.size != c.lines.size) changed = true
                result += kept
                continue
            }
            val need = marker?.let { EXTRA[it] }
            if (c.paths.all(::exists) && (need == null || need in out)) result += c.lines else changed = true
        }
        return if (changed) result.joinToString("\n", postfix = "\n") else null
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
    }
}
