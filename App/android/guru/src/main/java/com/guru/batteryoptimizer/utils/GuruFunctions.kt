package com.guru.batteryoptimizer.utils

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.system.Os
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// Global Values
private const val BATT_PATH = "/sys/class/power_supply/battery/batt_full_capacity"
private const val FREQ_LIT = "/sys/devices/system/cpu/cpufreq/policy0/scaling_max_freq"
private const val FREQ_BIG = "/sys/devices/system/cpu/cpufreq/policy4/scaling_max_freq"
private const val FREQ_LIT_OFF = 1794000
private const val FREQ_BIG_OFF = 2704000
private const val FREQ_DEFAULT = 1690000
private const val APPOPS_OP = "RUN_ANY_IN_BACKGROUND"
private const val APPS_PARALLEL = 8
private const val OWN_PKGS = "com.guru.batteryoptimizer|com.guru.batteryoptimizer.beta"
private const val CRITICAL_PKGS = "android|com.android.systemui|com.android.phone|com.android.server.telecom|com.android.providers.telephony|com.android.providers.contacts"
private val battAppsLock = Mutex()

class GuruFunctions(private val guru: GuruAPIs, private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("guru_settings", Context.MODE_PRIVATE)
    private val scriptPath = "/data/data/com.guru.batteryoptimizer/guru.sh"

    // ======= SharedPreferences =======
    fun getBool(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)
    private fun saveBool(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
    private fun saveInt(key: String, value: Int) = prefs.edit().putInt(key, value).apply()
    private fun saveAll(block: SharedPreferences.Editor.() -> Unit) = prefs.edit().apply(block).apply()

    // ======= Script Helpers =======
    private val ECHO_RE = Regex("""(?m)^echo '?([^'\n>]*?)'? > (\S+)$""")
    private val SET_RE = Regex("""(?m)^settings put global (\S+) (\S+)$""")
    private val PM_RE = Regex("""(?m)^pm (enable|disable) (\S+)$""")
    private val DOZE_RE = Regex("""(?m)^dumpsys deviceidle (force-idle|unforce)$""")
    private val LIMIT_RE = Regex("""(?m)^service call activity \S+ i32 (-?\d+)$""")
    private fun lazyWrites(text: String): String {
        var out = SET_RE.replace(ECHO_RE.replace(text, "w '$1' $2"), "s $1 $2")
        out = PM_RE.replace(out) { "[ \"\$GMS\" = ${it.groupValues[1]} ] || ${it.value}" }
        out = DOZE_RE.replace(out) { "[ \"\$(dumpsys deviceidle get force)\" = ${it.groupValues[1] == "force-idle"} ] || ${it.value}" }
        return LIMIT_RE.replace(out) { "dumpsys activity settings | grep -qw 'mOverrideMaxCachedProcesses=${it.groupValues[1]}' || ${it.value}" }
    }
    private fun sedValue(path: String, value: String) = "sed -i \"s|^w '[^']*' ${path}\$|w '${value}' ${path}|\" $scriptPath"
    private fun awkBlock(marker: String, block: String): String {
        val tmpBlock  = "${scriptPath}.${marker}.tmp"
        val tmpScript = "${scriptPath}.tmp"
        val escapedBlock = lazyWrites(block).replace(Regex("""\$(?!\()"""), "\\$")
        return buildString {
            append("cat > $tmpBlock << 'AWKEOF'\n")
            append("$escapedBlock\n")
            append("AWKEOF\n")
            append("awk -v blk=\"$tmpBlock\" -v marker=\"^# ${marker}=\" '")
            append("BEGIN{skip=0} ")
            append("{ if(\$0 ~ marker){ skip=1; while((getline line < blk) > 0) print line; next } ")
            append("if(skip){ if(\$0 ~ /^$/ || \$0 ~ /^#-+/){ skip=0; print \$0; next } else next } ")
            append("print \$0 }' ")
            append("$scriptPath > $tmpScript && mv $tmpScript $scriptPath; rm -f $tmpBlock")
        }
    }

    // ======= Option Base Structure =======
    private class OptionDef(
        val key: String, val marker: String, val title: String, val default: Boolean, val onSave: String,
        val offSave: String, val onCmd: String, val offCmd: String, val check: String = "", val skey: String = ""
    )
    private fun opt(
        key: String, marker: String, title: String, default: Boolean, on: String, off: String, join: String = "; ",
        onCmd: String = on.replace("\n", join), offCmd: String = off.replace("\n", join), check: String = "", skey: String = ""
    ) = OptionDef(key, marker, title, default, "# $marker=1\n$on", "# $marker=0\n$off", onCmd, offCmd, check, skey)
    private suspend fun applyToggle(opt: OptionDef, enabled: Boolean) {
        if (!isSupported(opt.key)) return
        saveBool(opt.key, enabled)
        val block   = if (enabled) opt.onSave else opt.offSave
        val liveCmd = if (enabled) opt.onCmd  else opt.offCmd
        guru.execSafe(opt.key, "${awkBlock(opt.marker, block)}; $liveCmd")
    }

    // ======= General Settings =======
    private val OPT_BATT_APPS_MODE = opt("battappsmode_opt", "battappsmode_set", "BATTERY OPTIMIZATIONS ON APPS", true,
        on = "", off = "", check = "[ -x /system/bin/cmd ]")
    private val OPT_CACHED_APPS = opt("cachedapps_opt", "cachedappsopt_on", "FREEZE CACHED APPS", true,
        on  = "settings put global cached_apps_freezer enabled",
        off = "settings put global cached_apps_freezer disabled",
        skey = "cached_apps_freezer")
    private val OPT_WAKELOCK_BLOCK = opt("wakelock_opt", "wakelock_block_on", "WAKELOCK BLOCKER OPTIMIZATIONS", true,
        on  = """P=/sys/devices/virtual/misc/boeffla_wakelock_blocker/wakelock_blocker; cur=${'$'}(cat ${'$'}P); [ "${'$'}(settings get global bgo_wl_prev)" = "null" ] && settings put global bgo_wl_prev "${'$'}{cur:-none}"; for w in wlan_ctrl_wake wlan_scan_wake wlan_evt_wake; do cur=${'$'}(cat ${'$'}P); case ";${'$'}cur;" in *";${'$'}w;"*) ;; *) if [ -z "${'$'}cur" ]; then echo "${'$'}w" > ${'$'}P; else echo "${'$'}cur;${'$'}w" > ${'$'}P; fi;; esac; done""",
        off = """P=/sys/devices/virtual/misc/boeffla_wakelock_blocker/wakelock_blocker; prev=${'$'}(settings get global bgo_wl_prev); if [ "${'$'}prev" != "null" ]; then if [ "${'$'}prev" = "none" ]; then echo '' > ${'$'}P; else echo "${'$'}prev" > ${'$'}P; fi; settings delete global bgo_wl_prev; fi""")
    private val OPT_CPU_HOTPLUG = opt("cpu_hotplug_opt", "hotplugset_on", "CPU HOTPLUG OPTIMIZATIONS", true,
        on  = "echo '0' > /sys/power/cpuhotplug/governor/user_mode\necho '0' > /sys/power/cpuhotplug/governor/enabled",
        off = "echo '1' > /sys/power/cpuhotplug/governor/user_mode\necho '1' > /sys/power/cpuhotplug/governor/enabled")
    private val OPT_POWER_EFF = opt("power_effi_opt", "powereffiset_on", "CPU POWER EFFICIENT", true,
        on  = "echo 'Y' > /sys/module/workqueue/parameters/power_efficient",
        off = "echo 'N' > /sys/module/workqueue/parameters/power_efficient")
    private val OPT_THERMAL = opt("thermal_opt", "thermalset_on", "THERMAL OPTIMIZATIONS", true,
        on  = "echo 85 > /sys/devices/platform/battery/power_supply/battery/siop_level\npm disable com.google.android.gms/.chimera.GmsIntentOperationService",
        off = "echo 100 > /sys/devices/platform/battery/power_supply/battery/siop_level\npm enable com.google.android.gms/.chimera.GmsIntentOperationService",
        check = "[ -d /data/data/com.google.android.gms ]")
    private val OPT_CPU_EFFI = opt("cpu_effiboost_opt", "cpueffiset_on", "CPU EFFICIENCY BOOST", true,
        on  = "echo '90' > /sys/kernel/ehmp/up_threshold\necho '80' > /sys/kernel/ehmp/down_threshold\necho '4096' > /sys/kernel/ehmp/min_residency\necho '0' > /sys/kernel/ehmp/global_boost\necho '0 0 0 0' > /sys/kernel/ehmp/kernel_prefer_perf",
        off = "echo '79' > /sys/kernel/ehmp/up_threshold\necho '128' > /sys/kernel/ehmp/down_threshold\necho '8192' > /sys/kernel/ehmp/min_residency\necho '0' > /sys/kernel/ehmp/global_boost\necho '0 0 0 0' > /sys/kernel/ehmp/kernel_prefer_perf")
    private val OPT_GPU_EFFI = opt("gpu_effiboost_opt", "gpueffiset_on", "GPU EFFICIENCY BOOST", true,
        on  = "echo '1' > /sys/devices/platform/17500000.mali/dvfs_governor\necho '99' > /sys/devices/platform/17500000.mali/highspeed_load\necho '5' > /sys/devices/platform/17500000.mali/highspeed_delay\necho '150' > /sys/devices/platform/17500000.mali/dvfs_period\necho '100' > /sys/kernel/gpu/gpu_poweroff_delay\necho '1' > /sys/kernel/gpu/gpu_cl_boost_disable",
        off = "echo '3' > /sys/devices/platform/17500000.mali/dvfs_governor\necho '94' > /sys/devices/platform/17500000.mali/highspeed_load\necho '0' > /sys/devices/platform/17500000.mali/highspeed_delay\necho '100' > /sys/devices/platform/17500000.mali/dvfs_period\necho '50' > /sys/kernel/gpu/gpu_poweroff_delay\necho '0' > /sys/kernel/gpu/gpu_cl_boost_disable")
    private val OPT_SWAP = opt("swap_opt", "swapset_on", "SWAP OPTIMIZATIONS", true,
        on  = "echo '20' > /proc/sys/vm/dirty_ratio\necho '5' > /proc/sys/vm/dirty_background_ratio\necho '2500' > /proc/sys/vm/dirty_expire_centisecs\necho '2500' > /proc/sys/vm/dirty_writeback_centisecs\necho '60' > /proc/sys/vm/swappiness",
        off = "echo '0' > /proc/sys/vm/dirty_ratio\necho '0' > /proc/sys/vm/dirty_background_ratio\necho '200' > /proc/sys/vm/dirty_expire_centisecs\necho '500' > /proc/sys/vm/dirty_writeback_centisecs\necho '100' > /proc/sys/vm/swappiness")
    private val OPT_STORAGE = opt("storage_opt", "storageset_on", "STORAGE OPTIMIZATIONS", true,
        on  = "echo '1' > /sys/block/sda/queue/rotational\necho '1' > /sys/block/sda/queue/add_random\necho '2' > /sys/block/sda/queue/rq_affinity",
        off = "echo '0' > /sys/block/sda/queue/rotational\necho '0' > /sys/block/sda/queue/add_random\necho '1' > /sys/block/sda/queue/rq_affinity")

    // ======= About GURU (Labs) =======
    private val OPT_LIMIT_BG = run {
        fun sdk(major: Int, minor: Int = 0) = major * 100_000 + minor
        val code = when (if (Build.VERSION.SDK_INT >= 36) Build.VERSION.SDK_INT_FULL else sdk(Build.VERSION.SDK_INT)) {
            sdk(33) -> 44
            sdk(34), sdk(35) -> 51
            sdk(36) -> 52
            sdk(37) -> 58
            else -> null
        }
        opt("limitprocess_opt", "limitprocess_on", "LIMIT BACKGROUND APP PROCESS (LABS)", false,
            on = "service call activity $code i32 4", off = "service call activity $code i32 -1",
            check = if (code != null) "" else "false")
    }
    private val OPT_FORCE_DOZE = opt("forcedoze_opt", "forcedoze_on", "FORCE DOZE (LABS)", false,
        on  = "dumpsys deviceidle force-idle",
        off = "dumpsys deviceidle unforce")
    private val OPT_NSD = opt("nsd_opt", "nsdopt_on", "NETWORK SERVICE DISCOVERY (LABS)", false,
        on  = "settings put global nsd_on 1",
        off = "settings put global nsd_on 0",
        skey = "nsd_on")
    private val GENERAL_OPTS = listOf(OPT_CACHED_APPS, OPT_WAKELOCK_BLOCK, OPT_CPU_HOTPLUG, OPT_POWER_EFF, OPT_THERMAL, OPT_CPU_EFFI, OPT_GPU_EFFI, OPT_SWAP, OPT_STORAGE)
    private val LABS_OPTS = listOf(OPT_LIMIT_BG, OPT_FORCE_DOZE, OPT_NSD)

    // ======= Compatibility Detection =======
    private val PATH_RE = Regex("""/(?:sys|proc)/[^\s'";|)]+""")
    private fun voltPath(name: String) = "/sys/power/percent_margin/${name}_margin_percent"
    private fun optPaths(o: OptionDef) = PATH_RE.findAll(o.onSave + "\n" + o.offSave).map { it.value }.toSet()
    fun isSupported(key: String): Boolean = getBool("sup_$key", true)
    fun hasAdvancedOptions(): Boolean = isSupported("frq_on") || isSupported("volt_on")
    suspend fun detectSupport() {
        val kernel = Os.uname()
        val stamp = "${Build.FINGERPRINT}|${kernel.release}|${kernel.version}|${context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime}"
        if (prefs.getString("sup_stamp", null) == stamp) return initBattAppsMode()
        val opts = listOf(OPT_BATT_APPS_MODE) + GENERAL_OPTS + LABS_OPTS
        val optP = opts.associateWith { optPaths(it) }
        val paths = (optP.values.flatten() + listOf(BATT_PATH, FREQ_LIT, FREQ_BIG) + voltNames.map { voltPath(it) }).distinct()
        val skeys = opts.map { it.skey }.filter { it.isNotEmpty() }
        val cmd = buildString {
            append(paths.joinToString("; ") { "[ -e $it ] && echo p:$it" }).append("; ")
            opts.filter { it.check.isNotEmpty() }.forEach { append("(${it.check}) >/dev/null 2>&1 && echo c:${it.key}; ") }
            if (skeys.isNotEmpty()) append("settings list global 2>/dev/null | grep -oE '^(${skeys.joinToString("|")})=' | sed 's/^/s:/;s/=\$//'; ")
            append("true")
        }
        val out = guru.execSafe("detect_support", cmd).lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (out.isEmpty()) return
        saveAll {
            putString("sup_stamp", stamp)
            opts.forEach { o ->
                putBoolean("sup_${o.key}", optP.getValue(o).all { "p:$it" in out }
                    && (o.check.isEmpty() || "c:${o.key}" in out)
                    && (o.skey.isEmpty() || "s:${o.skey}" in out))
            }
            putBoolean("sup_batteryprotect_opt", "p:$BATT_PATH" in out)
            putBoolean("sup_frq_on", "p:$FREQ_LIT" in out && "p:$FREQ_BIG" in out)
            voltNames.forEach { putBoolean("sup_${it}_volt", "p:${voltPath(it)}" in out) }
            putBoolean("sup_volt_on", voltNames.any { "p:${voltPath(it)}" in out })
        }
        initBattAppsMode()
    }

    // ======= Apply Functions (General Settings) =======
    private fun appsCmd(scope: String, mode: String, skipCritical: Boolean): String {
        val excluded = if (skipCritical) "$OWN_PKGS|$CRITICAL_PKGS" else OWN_PKGS
        val done = if (mode == "ignore") " | grep -vxF \"\$(cmd appops query-op $APPOPS_OP ignore)\"" else ""
        return "pm list packages $scope | sed 's/^package://' | grep -vxE '$excluded'$done | xargs -n4 -P$APPS_PARALLEL sh -c 'for p; do cmd appops set \"\$p\" $APPOPS_OP $mode; done' sh"
    }
    fun getBattAppsMode(): Int = getInt("battappsmode_opt", 0).coerceIn(0, 2)
    private fun battAppsBlock(mode: Int): String = "# battappsmode_set=$mode" + when (mode) {
        1    -> "\n${appsCmd("-3", "ignore", false)} >/dev/null 2>&1 &"
        2    -> "\n${appsCmd("", "ignore", true)} >/dev/null 2>&1 &"
        else -> ""
    }
    private fun battAppsLiveCmd(mode: Int, prev: Int): String = when {
        mode == prev -> ""
        mode == 0    -> if (prev == 1) appsCmd("-3", "allow", false) else appsCmd("", "allow", true)
        mode == 1    -> if (prev == 0) appsCmd("-3", "ignore", false) else appsCmd("-s", "allow", true)
        else         -> if (prev == 0) appsCmd("", "ignore", true) else appsCmd("-s", "ignore", true)
    }
    suspend fun initBattAppsMode() {
        battAppsLock.withLock {
            if (!isSupported("battappsmode_opt") || prefs.contains("battappsmode_opt")) return
            saveInt("battappsmode_opt", 0)
            guru.execSafe("battappsmode_init", appsCmd("", "allow", true))
        }
    }
    suspend fun applyBattAppsMode(mode: Int) {
        battAppsLock.withLock {
            if (!isSupported("battappsmode_opt")) return
            val prev = getBattAppsMode()
            if (prev == mode) return
            saveInt("battappsmode_opt", mode)
            val cmd = listOf(awkBlock("battappsmode_set", battAppsBlock(mode)), battAppsLiveCmd(mode, prev)).filter { it.isNotEmpty() }.joinToString("; ")
            guru.execSafe("battappsmode_opt", cmd)
        }
    }
    suspend fun applyCachedAppsOpt(enabled: Boolean)    = applyToggle(OPT_CACHED_APPS,    enabled)
    suspend fun applyWakelockBlocker(enabled: Boolean)  = applyToggle(OPT_WAKELOCK_BLOCK, enabled)
    suspend fun applyCpuHotplug(enabled: Boolean)       = applyToggle(OPT_CPU_HOTPLUG,    enabled)
    suspend fun applyPowerEff(enabled: Boolean)         = applyToggle(OPT_POWER_EFF,      enabled)
    suspend fun applyThermalOpt(enabled: Boolean)       = applyToggle(OPT_THERMAL,        enabled)
    suspend fun applyCpuEffiBoost(enabled: Boolean)     = applyToggle(OPT_CPU_EFFI,       enabled)
    suspend fun applyGpuEffiBoost(enabled: Boolean)     = applyToggle(OPT_GPU_EFFI,       enabled)
    suspend fun applySwapOpt(enabled: Boolean)          = applyToggle(OPT_SWAP,           enabled)
    suspend fun applyStorageOpt(enabled: Boolean)       = applyToggle(OPT_STORAGE,        enabled)
    // Battery Protection (Unique Logic)
    private fun battProtectBlock(protectEnabled: Boolean, level: Int) =
        "# batteryprotect_on=${if (protectEnabled) 1 else 0}\n# battery_litmit=${level}%\n" +
        "echo '${if (protectEnabled) level else 100}' > /sys/class/power_supply/battery/batt_full_capacity"
    suspend fun applyBattLevel(level: Int, protectEnabled: Boolean) {
        if (!isSupported("batteryprotect_opt")) return
        saveAll { putBoolean("batteryprotect_opt", protectEnabled); putInt("batt_level", level) }
        val battCapacity = if (protectEnabled) level else 100
        val scriptCmd = "sed -i \"s|^# batteryprotect_on=.*|# batteryprotect_on=${if (protectEnabled) 1 else 0}|\" $scriptPath" +
            "; sed -i \"s|^# battery_litmit=.*|# battery_litmit=${level}%|\" $scriptPath" +
            "; ${sedValue("/sys/class/power_supply/battery/batt_full_capacity", "$battCapacity")}"
        guru.execSafe("batt_level", "$scriptCmd; echo '$battCapacity' > /sys/class/power_supply/battery/batt_full_capacity")
    }

    // ======= Apply Functions (Advanced Settings - Unique Logics) =======
    // Freqs Settings
    private fun freqBlock(enabled: Boolean, litHz: Int, bigHz: Int) =
        "# frqset_on=${if (enabled) 1 else 0}\n# lit=${litHz / 1000}\n" +
        "echo '${if (enabled) litHz else FREQ_LIT_OFF}' > $FREQ_LIT\n# big=${bigHz / 1000}\n" +
        "echo '${if (enabled) bigHz else FREQ_BIG_OFF}' > $FREQ_BIG"
    private suspend fun applyFreqs(enabled: Boolean, litHz: Int, bigHz: Int, liveLit: Boolean, liveBig: Boolean) {
        if (!isSupported("frq_on")) return
        val live = listOfNotNull(
            if (liveLit) "echo '${if (enabled) litHz else FREQ_LIT_OFF}' > $FREQ_LIT" else null,
            if (liveBig) "echo '${if (enabled) bigHz else FREQ_BIG_OFF}' > $FREQ_BIG" else null
        ).joinToString("; ")
        guru.execSafe("frq_master", awkBlock("frqset_on", freqBlock(enabled, litHz, bigHz)) + (if (live.isNotEmpty()) "; $live" else ""))
    }
    suspend fun applyFreqsMaster(enabled: Boolean) {
        saveBool("frq_on", enabled)
        applyFreqs(enabled, getInt("frq_little", FREQ_DEFAULT), getInt("frq_big", FREQ_DEFAULT), liveLit = true, liveBig = true)
    }
    suspend fun applyLitFreq(valueHz: Int) {
        saveInt("frq_little", valueHz)
        val enabled = getBool("frq_on", true)
        applyFreqs(enabled, valueHz, getInt("frq_big", FREQ_DEFAULT), liveLit = enabled, liveBig = false)
    }
    suspend fun applyBigFreq(valueHz: Int) {
        saveInt("frq_big", valueHz)
        val enabled = getBool("frq_on", true)
        applyFreqs(enabled, getInt("frq_little", FREQ_DEFAULT), valueHz, liveLit = false, liveBig = enabled)
    }
    // UV Settings
    private val voltNames    = listOf("big","lit","g3d","mif","aud","cam","cp","disp","fsys0","int","intcam","iva","score")
    private val voltDefaults = mapOf("cp" to 0).withDefault { -4 }
    private fun voltActive() = voltNames.filter { isSupported("${it}_volt") }
    private fun voltSaved(name: String) = getInt("${name}_volt", voltDefaults.getValue(name))
    private fun voltEcho(name: String, value: Int) = "echo '$value' > /sys/power/percent_margin/${name}_margin_percent"
    private fun voltBlock(enabled: Boolean, defaults: Boolean = false) =
        (listOf("# voltset_on=${if (enabled) 1 else 0}") + voltActive().flatMap { name ->
            val v = if (defaults) voltDefaults.getValue(name) else voltSaved(name)
            listOf("# ${name}_volt=$v", voltEcho(name, if (enabled) v else 0))
        }).joinToString("\n")
    suspend fun applyVoltMaster(enabled: Boolean) {
        if (!isSupported("volt_on")) return
        saveBool("volt_on", enabled)
        val liveCmd = voltActive().joinToString("; ") { name -> voltEcho(name, if (enabled) voltSaved(name) else 0) }
        guru.execSafe("volt_master", "${awkBlock("voltset_on", voltBlock(enabled))}; $liveCmd")
    }
    suspend fun applyVolt(key: String, value: Int) {
        if (!isSupported(key)) return
        val name      = key.removeSuffix("_volt")
        saveInt(key, value)
        val echoValue = if (getBool("volt_on", true)) value else 0
        val scriptCmd = "sed -i \"s|^# ${key}=.*|# ${key}=${value}|\" $scriptPath" + "; ${sedValue("/sys/power/percent_margin/${name}_margin_percent", "$echoValue")}"
        guru.execSafe("volt_$name", "$scriptCmd; ${voltEcho(name, echoValue)}")
    }

    // ======= Apply Functions (About GURU) =======
    suspend fun applyLimitBackground(enabled: Boolean) = applyToggle(OPT_LIMIT_BG,   enabled)
    suspend fun applyForceDoze(enabled: Boolean)       = applyToggle(OPT_FORCE_DOZE, enabled)
    suspend fun applyNSDOpt(enabled: Boolean)          = applyToggle(OPT_NSD,        enabled)

    // ======= Build Script For Apply Preferences =======
    fun buildScript(defaults: Boolean = false): String {
        fun isOn(o: OptionDef) = if (defaults) o.default else getBool(o.key, o.default)
        fun optSections(list: List<OptionDef>) = list.filter { isSupported(it.key) }
            .map { it.title to (if (isOn(it)) it.onSave else it.offSave) }
        val battAppsMode = if (defaults) 0 else getBattAppsMode()
        val battProtect = !defaults && getBool("batteryprotect_opt", false)
        val battLevel   = if (defaults) 90 else getInt("batt_level", 90)
        val frqOn       = defaults || getBool("frq_on", true)
        val frqLit      = if (defaults) FREQ_DEFAULT else getInt("frq_little", FREQ_DEFAULT)
        val frqBig      = if (defaults) FREQ_DEFAULT else getInt("frq_big", FREQ_DEFAULT)
        val voltOn      = defaults || getBool("volt_on", true)
        val sections =
            listOfNotNull(if (isSupported("battappsmode_opt")) "BATTERY OPTIMIZATIONS ON APPS" to battAppsBlock(battAppsMode) else null
            ) + optSections(GENERAL_OPTS) + listOfNotNull(
                if (isSupported("batteryprotect_opt")) "BATTERY PROTECTION" to battProtectBlock(battProtect, battLevel) else null,
                if (isSupported("frq_on"))  "FREQS SETTINGS"   to freqBlock(frqOn, frqLit, frqBig) else null,
                if (isSupported("volt_on")) "VOLTAGE SETTINGS" to voltBlock(voltOn, defaults) else null
            ) + optSections(LABS_OPTS)
        return buildString {
            appendLine("# BATTERY GURU OPTIMIZER (ALL SETTINGS)")
            appendLine("# Developed by @EliezerB03")
            appendLine()
            appendLine("#!/system/bin/sh")
            appendLine()
            appendLine("w() { c=; read -r c 2>/dev/null < \"\$2\"; [ \"\$c\" = \"\$1\" ] || echo \"\$1\" > \"\$2\"; }")
            appendLine()
            appendLine("s() { [ \"\$(settings get global \$1)\" = \"\$2\" ] || settings put global \$1 \$2; }")
            appendLine()
            appendLine("# ============== ALL OPTIMIZATIONS  ============== #")
            appendLine()
            sections.forEach { (title, body) ->
                appendLine("#---------------< $title >---------------#")
                appendLine(lazyWrites(body))
                appendLine()
            }
            appendLine("# ======================================")
        }
    }

    // =======================================
    // ======= Objet Variables =======
    companion object Fmt {
        fun Int.fmt(): String = String.format(java.util.Locale.getDefault(), "%d", this)
        fun Float.fmt(decimals: Int = 1): String = String.format(java.util.Locale.getDefault(), "%.${decimals}f", this)
    }
}
