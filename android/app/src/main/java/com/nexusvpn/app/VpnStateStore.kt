package com.nexusvpn.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object VpnStateStore {
    const val DEFAULT_PANEL_URL = ""
    const val PREFS_NAME = "nexusvpn_prefs_v2"

    private const val KEY_PROFILES = "profiles_json"
    private const val KEY_ACTIVE_PROFILE_ID = "active_profile_id"
    private const val KEY_NETSHIELD = "netshield_level"
    private const val KEY_BYPASS_IRAN = "bypass_iran"
    private const val KEY_FRAGMENT = "sni_fragment"
    private const val KEY_CLEAN_IP = "pinned_clean_ip"
    private const val KEY_EXCLUDED_APPS = "excluded_apps"
    private const val KEY_WG_ENGINE_MODE = "wg_engine_mode" // native | xray_noise
    private const val KEY_PANEL_URL = "remote_panel_url"
    private const val KEY_CLEAN_SCANS = "clean_ip_scans"

    val isConnected = AtomicBoolean(false)
    val isConnecting = AtomicBoolean(false)
    @Volatile var activeEngine: String = "none" // wireguard | xray
    @Volatile var activeProfileName: String = ""
    @Volatile var activeEndpoint: String = ""
    @Volatile var connectedAtMs: Long = 0L
    @Volatile var lastError: String = ""
    @Volatile var publicIpInfoJson: String = "{}"

    val totalRxBytes = AtomicLong(0L)
    val totalTxBytes = AtomicLong(0L)
    val rxSpeedBps = AtomicLong(0L)
    val txSpeedBps = AtomicLong(0L)

    private val logs = CopyOnWriteArrayList<JSONObject>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun notifyChanged() {
        for (l in listeners) {
            try { l() } catch (_: Throwable) {}
        }
    }

    fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun log(level: String, engine: String, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val obj = JSONObject().apply {
            put("time", ts)
            put("level", level)
            put("engine", engine)
            put("message", msg)
        }
        logs.add(0, obj)
        while (logs.size > 150) {
            logs.removeAt(logs.lastIndex)
        }
        notifyChanged()
    }

    fun clearLogs() {
        logs.clear()
        log("info", "system", "Logs cleared")
    }

    fun getProfiles(ctx: Context): JSONArray {
        val raw = prefs(ctx).getString(KEY_PROFILES, "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
    }

    fun saveProfiles(ctx: Context, arr: JSONArray) {
        prefs(ctx).edit().putString(KEY_PROFILES, arr.toString()).apply()
        notifyChanged()
    }

    fun getActiveProfileId(ctx: Context): String =
        prefs(ctx).getString(KEY_ACTIVE_PROFILE_ID, "") ?: ""

    fun setActiveProfileId(ctx: Context, id: String) {
        prefs(ctx).edit().putString(KEY_ACTIVE_PROFILE_ID, id).apply()
        notifyChanged()
    }

    fun findActiveProfile(ctx: Context): JSONObject? {
        val arr = getProfiles(ctx)
        val id = getActiveProfileId(ctx)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id") == id) return o
        }
        return if (arr.length() > 0) arr.optJSONObject(0) else null
    }

    fun getNetShield(ctx: Context): String =
        prefs(ctx).getString(KEY_NETSHIELD, "full") ?: "full"

    fun setNetShield(ctx: Context, level: String) {
        prefs(ctx).edit().putString(KEY_NETSHIELD, level).apply()
        notifyChanged()
    }

    fun getBypassIran(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_BYPASS_IRAN, true)

    fun setBypassIran(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_BYPASS_IRAN, enabled).apply()
        notifyChanged()
    }

    fun getFragmentEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_FRAGMENT, true)

    fun setFragmentEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_FRAGMENT, enabled).apply()
        notifyChanged()
    }

    fun getPinnedCleanIp(ctx: Context): String =
        prefs(ctx).getString(KEY_CLEAN_IP, "") ?: ""

    fun setPinnedCleanIp(ctx: Context, ip: String) {
        prefs(ctx).edit().putString(KEY_CLEAN_IP, ip.trim()).apply()
        notifyChanged()
    }

    fun getWgEngineMode(ctx: Context): String =
        prefs(ctx).getString(KEY_WG_ENGINE_MODE, "native") ?: "native"

    fun setWgEngineMode(ctx: Context, mode: String) {
        prefs(ctx).edit().putString(KEY_WG_ENGINE_MODE, mode).apply()
        notifyChanged()
    }

    fun getExcludedApps(ctx: Context): Set<String> {
        val raw = prefs(ctx).getString(KEY_EXCLUDED_APPS, "[]") ?: "[]"
        val out = linkedSetOf<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val pkg = arr.optString(i).trim()
                if (pkg.isNotEmpty()) out.add(pkg)
            }
        } catch (_: Throwable) {}
        return out
    }

    fun setExcludedApps(ctx: Context, packages: Collection<String>) {
        val arr = JSONArray()
        packages.distinct().forEach { if (it.isNotBlank()) arr.put(it.trim()) }
        prefs(ctx).edit().putString(KEY_EXCLUDED_APPS, arr.toString()).apply()
        notifyChanged()
    }

    fun getRemotePanelUrl(ctx: Context): String =
        prefs(ctx).getString(KEY_PANEL_URL, DEFAULT_PANEL_URL) ?: DEFAULT_PANEL_URL

    fun setRemotePanelUrl(ctx: Context, url: String) {
        val normalized = url.trim()
        // Remote dashboards are display-only; require HTTPS and reject embedded credentials.
        val valid = try {
            val uri = android.net.Uri.parse(normalized)
            uri.scheme.equals("https", ignoreCase = true) &&
                !uri.host.isNullOrBlank() && uri.userInfo.isNullOrBlank()
        } catch (_: Throwable) { false }
        prefs(ctx).edit().putString(KEY_PANEL_URL, if (valid) normalized else "").apply()
    }

    fun getCleanScans(ctx: Context): JSONArray {
        val raw = prefs(ctx).getString(KEY_CLEAN_SCANS, "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
    }

    fun saveCleanScans(ctx: Context, arr: JSONArray) {
        prefs(ctx).edit().putString(KEY_CLEAN_SCANS, arr.toString()).apply()
        notifyChanged()
    }

    fun buildSnapshotJson(ctx: Context): String {
        val logsArr = JSONArray()
        logs.take(80).forEach { logsArr.put(it) }

        val excludedArr = JSONArray()
        getExcludedApps(ctx).forEach { excludedArr.put(it) }

        return JSONObject().apply {
            put("connected", isConnected.get())
            put("connecting", isConnecting.get())
            put("activeEngine", activeEngine)
            put("activeProfileId", getActiveProfileId(ctx))
            put("activeProfileName", activeProfileName)
            put("activeEndpoint", activeEndpoint)
            put("connectedAtMs", connectedAtMs)
            put("rxBytes", totalRxBytes.get())
            put("txBytes", totalTxBytes.get())
            put("rxSpeedBps", rxSpeedBps.get())
            put("txSpeedBps", txSpeedBps.get())
            put("lastError", lastError)
            put("netShield", getNetShield(ctx))
            put("bypassIran", getBypassIran(ctx))
            put("fragmentEnabled", getFragmentEnabled(ctx))
            put("pinnedCleanIp", getPinnedCleanIp(ctx))
            put("wgEngineMode", getWgEngineMode(ctx))
            put("remotePanelUrl", getRemotePanelUrl(ctx))
            put("excludedApps", excludedArr)
            put("profiles", getProfiles(ctx))
            put("cleanScans", getCleanScans(ctx))
            put("logs", logsArr)
            put("publicIp", try { JSONObject(publicIpInfoJson) } catch (_: Throwable) { JSONObject() })
        }.toString()
    }

    fun resolveDnsList(ctx: Context): List<String> = when (getNetShield(ctx)) {
        "full" -> listOf("94.140.14.14", "94.140.15.15") // AdGuard DNS (Blocks Ads + Trackers + Malware)
        "malware" -> listOf("1.1.1.2", "1.0.0.2")        // Cloudflare Security (Blocks Malware)
        else -> listOf("1.1.1.1", "8.8.8.8")
    }
}
