package com.nexusvpn.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var pendingProfileToConnect: JSONObject? = null
    @Volatile private var lastPushMs: Long = 0L

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val profile = pendingProfileToConnect
        pendingProfileToConnect = null
        if (result.resultCode == RESULT_OK && profile != null) {
            launchProfileEngine(profile)
        } else {
            VpnStateStore.log("warn", "system", "VPN permission denied by user")
            VpnStateStore.isConnecting.set(false)
            pushStateToWeb(force = true)
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional on Android 13+ */ }

    private val stateListener: () -> Unit = { pushStateToWeb(force = false) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // The privileged bridge is available only to the bundled, trusted app UI.
        // Remote dashboards are opened in the system browser, never inside this WebView.
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#080B10"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true // Required for the bundled android_asset UI.
                allowContentAccess = false
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
            }
            addJavascriptInterface(NexusJsBridge(), "NexusNative")
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val target = request?.url ?: return true
                    val value = target.toString()
                    if (value.startsWith("file:///android_asset/")) return false

                    // Never navigate the bridge-enabled WebView to a remote or arbitrary page.
                    if (request.isForMainFrame &&
                        target.scheme.equals("https", ignoreCase = true) &&
                        !target.host.isNullOrBlank() &&
                        target.userInfo.isNullOrBlank()
                    ) {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, target))
                        } catch (_: Throwable) {
                            pushToast("امکان باز کردن پیوند خارجی وجود ندارد")
                        }
                    }
                    return true
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): android.webkit.WebResourceResponse? {
                    val target = request?.url ?: return null
                    val scheme = target.scheme?.lowercase()
                    // Block remote scripts, frames, styles and other subresources too:
                    // JavaScript interfaces are exposed to every frame in a WebView.
                    if (scheme == "http" || scheme == "https") {
                        return android.webkit.WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            403,
                            "Blocked by NexusVPN",
                            emptyMap(),
                            java.io.ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    return null
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url?.startsWith("file:///android_asset/") == true) {
                        pushStateToWeb(force = true)
                    }
                }
            }
        }

        setContentView(webView)
        VpnStateStore.addListener(stateListener)

        webView.loadUrl("file:///android_asset/ui/index.html")

        // Initial public IP check on launch
        scope.launch {
            val useSocks = VpnStateStore.isConnected.get() && VpnStateStore.activeEngine == "xray"
            val info = NetworkProbe.fetchPublicIp(useSocks)
            VpnStateStore.publicIpInfoJson = info.toString()
            pushStateToWeb(force = true)
        }
    }

    override fun onDestroy() {
        VpnStateStore.removeListener(stateListener)
        scope.cancel()
        webView.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun pushStateToWeb(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPushMs < 350L) return
        lastPushMs = now
        val payload = VpnStateStore.buildSnapshotJson(this)
        val escaped = JSONObject.quote(payload)
        runOnUiThread {
            if (this::webView.isInitialized) {
                webView.evaluateJavascript(
                    "if(window.__onNexusState){window.__onNexusState(JSON.parse($escaped));}",
                    null
                )
            }
        }
    }

    private fun pushToast(msg: String) {
        val escaped = JSONObject.quote(msg)
        runOnUiThread {
            if (this::webView.isInitialized) {
                webView.evaluateJavascript(
                    "if(window.__onNexusToast){window.__onNexusToast($escaped);}",
                    null
                )
            }
        }
    }

    private fun requestConnectProfile(profile: JSONObject) {
        val prepIntent = VpnService.prepare(this)
        if (prepIntent != null) {
            pendingProfileToConnect = profile
            runOnUiThread { vpnPermissionLauncher.launch(prepIntent) }
        } else {
            launchProfileEngine(profile)
        }
    }

    private fun launchProfileEngine(profile: JSONObject) {
        val proto = profile.optString("protocol")
        val useNativeWg = (proto == "wireguard" || proto == "warp") &&
            VpnStateStore.getWgEngineMode(this) == "native"

        if (useNativeWg) {
            NexusProxyVpnService.stop(this)
            WireGuardEngine.start(this, profile)
        } else {
            WireGuardEngine.stop(this)
            NexusProxyVpnService.start(this, profile)
        }
    }

    inner class NexusJsBridge {

        @JavascriptInterface
        fun getVersion(): String = "2.0.0"

        @JavascriptInterface
        fun getStateJson(): String = VpnStateStore.buildSnapshotJson(this@MainActivity)

        @JavascriptInterface
        fun connectActive() {
            val profile = VpnStateStore.findActiveProfile(this@MainActivity)
            if (profile == null) {
                pushToast("ابتدا WARP رایگان بسازید یا یک کانفیگ وارد کنید")
                return
            }
            requestConnectProfile(profile)
        }

        @JavascriptInterface
        fun connectProfile(profileId: String) {
            val arr = VpnStateStore.getProfiles(this@MainActivity)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == profileId) {
                    VpnStateStore.setActiveProfileId(this@MainActivity, profileId)
                    requestConnectProfile(o)
                    return
                }
            }
            pushToast("Profile not found")
        }

        @JavascriptInterface
        fun connectWithConfig(engineType: String, rawConfig: String, optionsJson: String) {
            val parsed = ConfigParser.parseAny(rawConfig).firstOrNull()
            if (parsed == null) {
                pushToast("Invalid VPN configuration format")
                return
            }
            if (engineType.isNotBlank()) parsed.put("engine", engineType)
            val arr = VpnStateStore.getProfiles(this@MainActivity)
            arr.put(parsed)
            VpnStateStore.saveProfiles(this@MainActivity, arr)
            VpnStateStore.setActiveProfileId(this@MainActivity, parsed.optString("id"))
            requestConnectProfile(parsed)
        }

        @JavascriptInterface
        fun disconnect() {
            WireGuardEngine.stop(this@MainActivity)
            NexusProxyVpnService.stop(this@MainActivity)
            VpnStateStore.log("warn", "system", "Disconnected by user")
            pushStateToWeb(force = true)
            scope.launch {
                val info = NetworkProbe.fetchPublicIp(useLocalSocks = false)
                VpnStateStore.publicIpInfoJson = info.toString()
                pushStateToWeb(force = true)
            }
        }

        @JavascriptInterface
        fun registerWarpFree(customEndpoint: String) {
            scope.launch {
                VpnStateStore.log("info", "mlmvpn", "Registering REAL free Cloudflare WARP account…")
                pushToast("در حال ثبت اکانت واقعی Cloudflare WARP...")
                val ep = customEndpoint.ifBlank { VpnStateStore.getPinnedCleanIp(this@MainActivity) }
                val res = WarpRegistrar.registerFreeWarp(ep)
                res.onSuccess { profile ->
                    val arr = VpnStateStore.getProfiles(this@MainActivity)
                    arr.put(profile)
                    VpnStateStore.saveProfiles(this@MainActivity, arr)
                    VpnStateStore.setActiveProfileId(this@MainActivity, profile.optString("id"))
                    VpnStateStore.log("success", "mlmvpn", "WARP Registered: ${profile.optString("name")} → ${profile.optString("host")}:${profile.optInt("port")}")
                    pushToast("اکانت واقعی WARP ساخته شد! در حال اتصال...")
                    pushStateToWeb(force = true)
                    requestConnectProfile(profile)
                }.onFailure { err ->
                    VpnStateStore.log("error", "mlmvpn", "WARP register failed: ${err.message}")
                    pushToast("خطا در ثبت WARP: ${err.message}")
                    pushStateToWeb(force = true)
                }
            }
        }

        @JavascriptInterface
        fun importConfigs(rawText: String) {
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) {
                pushToast("متن کانفیگ یا لینک سابسکریپشن را وارد کنید")
                return
            }
            scope.launch {
                try {
                    val body = if (
                        (trimmed.startsWith("http://") || trimmed.startsWith("https://")) &&
                        !trimmed.contains("\n") && !trimmed.contains("[Interface]")
                    ) {
                        VpnStateStore.log("info", "mlmvpn", "Fetching subscription: $trimmed")
                        NetworkProbe.fetchUrlText(trimmed)
                    } else {
                        trimmed
                    }

                    val parsed = ConfigParser.parseAny(body)
                    if (parsed.isEmpty()) {
                        pushToast("هیچ کانفیگ معتبری شناسایی نشد (VLESS/VMess/Trojan/SS/WG)")
                        return@launch
                    }
                    val arr = VpnStateStore.getProfiles(this@MainActivity)
                    parsed.forEach { arr.put(it) }
                    VpnStateStore.saveProfiles(this@MainActivity, arr)
                    if (VpnStateStore.getActiveProfileId(this@MainActivity).isBlank()) {
                        VpnStateStore.setActiveProfileId(this@MainActivity, parsed.first().optString("id"))
                    }
                    VpnStateStore.log("success", "mlmvpn", "Imported ${parsed.size} real config profile(s)")
                    pushToast("${parsed.size} کانفیگ واقعی با موفقیت اضافه شد")
                    pushStateToWeb(force = true)
                } catch (t: Throwable) {
                    VpnStateStore.log("error", "mlmvpn", "Import error: ${t.message}")
                    pushToast("خطا در ایمپورت: ${t.message}")
                }
            }
        }

        @JavascriptInterface
        fun deleteProfile(profileId: String) {
            val arr = VpnStateStore.getProfiles(this@MainActivity)
            val next = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") != profileId) next.put(o)
            }
            VpnStateStore.saveProfiles(this@MainActivity, next)
            if (VpnStateStore.getActiveProfileId(this@MainActivity) == profileId) {
                val firstId = if (next.length() > 0) next.optJSONObject(0)?.optString("id") ?: "" else ""
                VpnStateStore.setActiveProfileId(this@MainActivity, firstId)
            }
            pushStateToWeb(force = true)
        }

        @JavascriptInterface
        fun selectProfile(profileId: String) {
            VpnStateStore.setActiveProfileId(this@MainActivity, profileId)
            pushStateToWeb(force = true)
        }

        @JavascriptInterface
        fun pingAllAndOptimize(autoConnect: Boolean) {
            scope.launch {
                val arr = VpnStateStore.getProfiles(this@MainActivity)
                if (arr.length() == 0) {
                    pushToast("ابتدا کانفیگ اضافه کنید")
                    return@launch
                }
                pushToast("در حال تست واقعی پینگ ${arr.length()} کانفیگ...")
                var best: JSONObject? = null
                var bestPing = Int.MAX_VALUE
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val host = o.optString("host")
                    val port = if (o.optString("protocol") == "warp") 443 else o.optInt("port", 443)
                    val ms = NetworkProbe.tcpPing(host, port, 2000)
                    o.put("pingMs", ms)
                    if (ms in 1 until bestPing) {
                        bestPing = ms
                        best = o
                    }
                }
                VpnStateStore.saveProfiles(this@MainActivity, arr)
                if (best != null) {
                    VpnStateStore.log("success", "mlmvpn", "MAE fastest route: ${best.optString("name")} (${bestPing}ms)")
                    if (autoConnect) {
                        VpnStateStore.setActiveProfileId(this@MainActivity, best.optString("id"))
                        pushToast("MAE بهترین مسیر را انتخاب کرد: ${best.optString("name")} (${bestPing}ms)")
                        requestConnectProfile(best)
                    } else {
                        pushToast("سریع‌ترین سرور: ${best.optString("name")} (${bestPing}ms)")
                    }
                } else {
                    pushToast("هیچ سروری به پینگ TCP پاسخ نداد")
                }
                pushStateToWeb(force = true)
            }
        }

        @JavascriptInterface
        fun checkPublicIp() {
            scope.launch {
                val useSocks = VpnStateStore.isConnected.get() && VpnStateStore.activeEngine == "xray"
                val info = NetworkProbe.fetchPublicIp(useSocks)
                VpnStateStore.publicIpInfoJson = info.toString()
                if (info.optBoolean("ok")) {
                    pushToast("IP: ${info.optString("ip")} (${info.optString("countryCode")})")
                } else {
                    pushToast("بررسی IP ناموفق بود")
                }
                pushStateToWeb(force = true)
            }
        }

        @JavascriptInterface
        fun scanCleanIps(provider: String, count: Int) {
            scope.launch {
                pushToast("در حال اسکن واقعی IP تمیز ($provider) روی اینترنت شما...")
                VpnStateStore.log("info", "mlmvpn", "Running 2-stage Clean-IP TCP+TLS scan ($provider)…")
                val arr = NetworkProbe.scanCleanIps(provider.ifBlank { "All" }, count.coerceIn(1, 12))
                VpnStateStore.saveCleanScans(this@MainActivity, arr)
                if (arr.length() > 0) {
                    val top = arr.optJSONObject(0)
                    VpnStateStore.log("success", "mlmvpn", "Found ${arr.length()} clean IPs. Best: ${top?.optString("ip")} (${top?.optInt("pingMs")}ms)")
                    pushToast("${arr.length()} آی‌پی تمیز واقعی پیدا شد!")
                } else {
                    pushToast("هیچ IP تمیزی پاسخ نداد — دوباره امتحان کنید")
                }
                pushStateToWeb(force = true)
            }
        }

        @JavascriptInterface
        fun pinCleanIp(ip: String) {
            VpnStateStore.setPinnedCleanIp(this@MainActivity, ip)
            VpnStateStore.log("success", "mlmvpn", "Pinned Clean-IP: $ip")
            pushToast("آی‌پی $ip پین شد (برای اعمال، دوباره متصل شوید)")
            pushStateToWeb(force = true)
        }

        @JavascriptInterface
        fun setSettings(netShield: String, bypassIran: Boolean, fragment: Boolean, wgMode: String) {
            VpnStateStore.setNetShield(this@MainActivity, netShield)
            VpnStateStore.setBypassIran(this@MainActivity, bypassIran)
            VpnStateStore.setFragmentEnabled(this@MainActivity, fragment)
            VpnStateStore.setWgEngineMode(this@MainActivity, wgMode)
            pushToast("تنظیمات ذخیره شد")
            pushStateToWeb(force = true)
        }

        @JavascriptInterface
        fun openKillSwitchSettings() {
            runOnUiThread {
                try {
                    startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
                } catch (_: Throwable) {
                    pushToast("تنظیمات VPN سیستم باز نشد")
                }
            }
        }

        @JavascriptInterface
        fun getInstalledAppsJson(): String {
            val pm = packageManager
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            val list = apps
                .filter { it.packageName != packageName && (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
                .map { it.loadLabel(pm).toString() to it.packageName }
                .sortedBy { it.first.lowercase() }
            val arr = JSONArray()
            for ((label, pkg) in list) {
                arr.put(JSONObject().put("name", label).put("pkg", pkg))
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun setExcludedApps(packagesJson: String) {
            try {
                val arr = JSONArray(packagesJson)
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) list.add(arr.optString(i))
                VpnStateStore.setExcludedApps(this@MainActivity, list)
                pushToast("${list.size} اپلیکیشن از VPN مستثنی شد")
                pushStateToWeb(force = true)
            } catch (_: Throwable) {}
        }

        @JavascriptInterface
        fun setRemotePanelUrl(url: String) {
            val target = try { android.net.Uri.parse(url.trim()) } catch (_: Throwable) { null }
            val validHttps = target != null &&
                target.scheme.equals("https", ignoreCase = true) &&
                !target.host.isNullOrBlank() &&
                target.userInfo.isNullOrBlank()
            if (!validHttps) {
                VpnStateStore.setRemotePanelUrl(this@MainActivity, "")
                pushToast("فقط نشانی HTTPS معتبر پذیرفته می‌شود")
                return
            }
            VpnStateStore.setRemotePanelUrl(this@MainActivity, target.toString())
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, target))
                } catch (_: Throwable) {
                    pushToast("امکان باز کردن داشبورد خارجی وجود ندارد")
                }
            }
        }

        @JavascriptInterface
        fun copyText(text: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("NexusVPN", text))
            pushToast("کپی شد")
        }

        @JavascriptInterface
        fun pasteClipboard(): String {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            return cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
        }

        @JavascriptInterface
        fun clearLogs() {
            VpnStateStore.clearLogs()
            pushStateToWeb(force = true)
        }
    }
}
