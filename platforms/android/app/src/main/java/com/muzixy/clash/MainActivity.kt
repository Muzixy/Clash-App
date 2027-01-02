package com.muzixy.clash

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.os.Bundle
import android.util.StateSet
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * Android 壳主界面：系统 WebView 加载 Core 本机 HTTP 服务提供的共享 SPA。
 * 外链统一交给系统浏览器，深链统一派发 clash-deep-link 事件（与 09 规划 §2 #4/#10 对齐）。
 *
 * A-C4② 期间在 WebView 顶部叠加一个临时的原生「连接 / 断开」控制条，
 * 用于真机验证 VPN + 嵌入式内核链路；A-U1 时由共享 SPA 的移动端 UI 取代。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var vpnButton: Button
    private var coreListenHost = "127.0.0.1"
    private var coreListenPort = 17890
    private var configPickerPending = false
    @Volatile private var pendingConfigImportResult: String? = null
    // 仅用于焦点恢复时的状态去重：状态未变时不重复派发 clash-vpn-state-changed，
    // 避免前端每次回到前台都触发刷新（会重建当前页面并丢失对话框/表单状态）。
    private var lastPublishedVpnState: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    // A-U2：应用内更新管理器；状态 JSON 通过主线程 evaluateJavascript 派发到 WebView。
    private val apkUpdateManager by lazy {
        ApkUpdateManager(this) { state ->
            mainHandler.post {
                if (!::webView.isInitialized) return@post
                val quoted = JSONObject.quote(state)
                webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('clash-apk-update', { detail: $quoted }));",
                    null,
                )
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ClashCoreController.initialize(this)
        webView = WebView(this).apply {
            if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = false
            addJavascriptInterface(ClashAndroidBridge(), "ClashAndroid")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (uri.scheme == "http" || uri.scheme == "https") {
                        if (isCoreLocal(uri.host, uri.port)) return false
                        openSystemBrowser(uri.toString())
                        return true
                    }
                    return true
                }
            }
        }
        val vpnButtonHeight = (72 * resources.displayMetrics.density).toInt()
        vpnButton = Button(this).apply {
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = vpnButtonHeight
            setOnClickListener { onVpnButtonClicked() }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 让内容避开状态栏，避免顶部连接按钮被任务栏遮挡。
            fitsSystemWindows = true
            addView(
                vpnButton.apply { setPadding(paddingLeft, paddingTop + 12, paddingRight, paddingBottom + 12) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(
                webView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        setContentView(root)
        refreshVpnButton()
        loadCorePage()
        handleDeepLink(intent)
        // 调试通道：adb shell am start ... --ez auto-connect true 可触发与按钮一致的连接流程。
        if (intent?.getBooleanExtra("auto-connect", false) == true) {
            vpnButton.postDelayed({ onVpnButtonClicked() }, 600)
        }
    }

    private fun onVpnButtonClicked() {
        val engine = ClashCoreController.current()
        if (engine != null && engine.kernelRunning()) {
            ClashVpnService.stop(this)
            scheduleVpnStateSync(expectedRunning = false)
            return
        }
        val prepare = ClashVpnService.prepare(this)
        if (prepare != null) {
            startActivityForResult(prepare, REQUEST_VPN)
            return
        }
        ClashVpnService.start(this)
        scheduleVpnStateSync(expectedRunning = true)
    }

    private fun scheduleVpnStateSync(expectedRunning: Boolean) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var attempts = 0
        val check = object : Runnable {
            override fun run() {
                val running = ClashCoreController.current()?.kernelRunning() == true
                refreshVpnButton()
                if (running == expectedRunning || attempts >= 20) {
                    val state = if (running) "connected" else "disconnected"
                    lastPublishedVpnState = state
                    webView.evaluateJavascript(
                        "window.dispatchEvent(new CustomEvent('clash-vpn-state-changed', { detail: '$state' }));",
                        null,
                    )
                    return
                }
                attempts++
                handler.postDelayed(this, 250)
            }
        }
        handler.post(check)
    }

    private fun refreshVpnButton() {
        val running = ClashCoreController.current()?.kernelRunning() == true
        vpnButton.text = if (running) "■ 断开 VPN（内核运行中）" else "▶ 连接 VPN"
        vpnButton.gravity = Gravity.CENTER
        // 背景与其他按钮保持一致的主题面板色；状态色改用文字色：绿色发起连接、橙色警示断开。
        val radius = 12f * resources.displayMetrics.density
        val border = (1 * resources.displayMetrics.density).toInt()
        val idleBackground = GradientDrawable().apply {
            setColor(0xFF232425.toInt())
            cornerRadius = radius
            setStroke(border, 0xFF383A3D.toInt())
        }
        val activeBackground = GradientDrawable().apply {
            setColor(0xFF2F3033.toInt())
            cornerRadius = radius
            setStroke(border, 0xFF464A4F.toInt())
        }
        val foreground = if (running) 0xFFFFBF5B.toInt() else 0xFF43D17B.toInt()
        vpnButton.background = StateListDrawable().apply {
            setEnterFadeDuration(120)
            addState(intArrayOf(android.R.attr.state_pressed), activeBackground)
            addState(intArrayOf(android.R.attr.state_hovered), activeBackground)
            addState(StateSet.WILD_CARD, idleBackground)
        }
        vpnButton.setTextColor(foreground)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            refreshVpnButton()
            publishCurrentVpnState()
        }
    }

    private fun publishCurrentVpnState() {
        if (!::webView.isInitialized) return
        val state = if (ClashCoreController.current()?.kernelRunning() == true) "connected" else "disconnected"
        if (state == lastPublishedVpnState) return
        lastPublishedVpnState = state
        webView.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('clash-vpn-state-changed', { detail: '$state' }));",
            null,
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN && resultCode == RESULT_OK) {
            ClashVpnService.start(this)
            scheduleVpnStateSync(expectedRunning = true)
        } else if (requestCode == REQUEST_VPN) {
            refreshVpnButton()
        } else if (requestCode == REQUEST_CONFIG_DOCUMENT && configPickerPending) {
            configPickerPending = false
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) {
                deliverConfigImportResult(JSONObject().put("status", "cancelled").toString())
            } else {
                Thread {
                    deliverConfigImportResult(readConfigDocument(uri))
                }.start()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
        if (intent.getBooleanExtra("auto-connect", false)) {
            vpnButton.postDelayed({ onVpnButtonClicked() }, 600)
        }
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    private fun loadCorePage() {
        val engine = ClashCoreController.current()
        if (engine == null) {
            Log.w(TAG, "Core AAR 未就绪，无法加载本地 SPA；请先按 S-A1 文档生成 clash-core.aar")
            webView.loadData(
                "<html><body style='font-family:sans-serif;padding:24px;color:#ddd;background:#111'>" +
                    "<h3>Clash Core 尚未就绪</h3><p>请先将 gomobile 生成的 clash-core.aar 放入 app/libs/ 并启用依赖。</p></body></html>",
                "text/html; charset=utf-8", "UTF-8",
            )
            return
        }
        val addr = engine.startWeb("127.0.0.1:17890", "${filesDir.absolutePath}/public")
        parseListenAddr(addr)
        webView.loadUrl("http://$coreListenHost:$coreListenPort/")
    }

    private fun parseListenAddr(addr: String) {
        val parts = addr.split(":")
        if (parts.size == 2) {
            coreListenHost = parts[0]
            coreListenPort = parts[1].toIntOrNull() ?: 17890
        }
    }

    private fun isCoreLocal(host: String?, port: Int): Boolean =
        (host == coreListenHost || host == "localhost") && port == coreListenPort

    /** A-U2：平台设置状态 JSON——电池优化白名单与通知权限（API 24+ 直接读取）。 */
    private fun platformStatusJson(): String {
        val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        val batteryExempt = power.isIgnoringBatteryOptimizations(packageName)
        val notificationsGranted = if (android.os.Build.VERSION.SDK_INT >= 24) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).areNotificationsEnabled()
        } else true
        return JSONObject()
            .put("batteryExempt", batteryExempt)
            .put("notificationsGranted", notificationsGranted)
            .toString()
    }

    private fun openConfigDocumentPicker() {
        if (configPickerPending) return
        configPickerPending = true
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/yaml", "application/x-yaml", "text/yaml", "text/plain", "application/octet-stream"))
            }
            startActivityForResult(intent, REQUEST_CONFIG_DOCUMENT)
        } catch (error: Exception) {
            configPickerPending = false
            deliverConfigImportResult(
                JSONObject().put("status", "error").put("error", error.message ?: "无法打开 Android 文件选择器").toString(),
            )
        }
    }

    private fun readConfigDocument(uri: Uri): String {
        return try {
            val content = contentResolver.openInputStream(uri)?.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_CONFIG_IMPORT_BYTES) {
                        throw IllegalArgumentException("配置文件超过 12 MiB 限制")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray().toString(Charsets.UTF_8)
            } ?: throw IllegalArgumentException("无法读取所选文件")
            val name = queryDisplayName(uri) ?: "本地配置.yaml"
            JSONObject()
                .put("status", "selected")
                .put("name", name)
                .put("content", content)
                .toString()
        } catch (error: Exception) {
            JSONObject()
                .put("status", "error")
                .put("error", error.message ?: "读取配置文件失败")
                .toString()
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (error: Exception) {
            Log.w(TAG, "读取配置文件名失败: ${error.message}")
            null
        }
    }

    private fun deliverConfigImportResult(result: String) {
        pendingConfigImportResult = result
        mainHandler.post {
            if (!::webView.isInitialized || isDestroyed || isFinishing) return@post
            val quoted = JSONObject.quote(result)
            webView.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('clash-config-file-selected', { detail: JSON.parse($quoted) }));",
                null,
            )
            // Keep the result until JavaScript explicitly consumes it. WebView may resume from
            // DocumentsUI after this event is dispatched, so event delivery alone is not reliable.
        }
    }

    private fun openSystemBrowser(url: String) {
        try {
            val parsed = Uri.parse(url)
            if (parsed.scheme != "http" && parsed.scheme != "https") return
            startActivity(Intent(Intent.ACTION_VIEW, parsed))
        } catch (error: Exception) {
            Log.w(TAG, "打开系统浏览器失败: ${error.message}")
        }
    }

    private var pendingDeepLink: String? = null

    private fun handleDeepLink(intent: Intent?) {
        val raw = intent?.data?.toString() ?: return
        if (!raw.startsWith("clash:")) return
        pendingDeepLink = raw
        // 直接派发原始 URL 字符串，与前端 services/deep-link.ts 的 parseSubscriptionDeepLink 对齐；
        // JSONObject.quote 负责转义，避免 URL 中的引号破坏脚本。
        val quoted = JSONObject.quote(raw)
        webView.evaluateJavascript(
            "window.dispatchEvent(new CustomEvent('clash-deep-link', { detail: $quoted }));",
            null,
        )
    }

    private inner class ClashAndroidBridge {
        @JavascriptInterface
        fun openExternalUrl(url: String) = openSystemBrowser(url)

        @JavascriptInterface
        fun pickConfigFile() {
            mainHandler.post { openConfigDocumentPicker() }
        }

        @JavascriptInterface
        fun consumeConfigImportResult(): String {
            val value = pendingConfigImportResult ?: return ""
            pendingConfigImportResult = null
            return value
        }

        @JavascriptInterface
        fun getCoreInfo(): String = ClashCoreController.infoJson()

        @JavascriptInterface
        fun getVersion(): String = BuildConfig.CORE_VERSION

        @JavascriptInterface
        fun requestVpn(): Boolean {
            val prepare = ClashVpnService.prepare(this@MainActivity)
            if (prepare != null) {
                startActivityForResult(prepare, REQUEST_VPN)
                return false
            }
            ClashVpnService.start(this@MainActivity)
            return true
        }

        @JavascriptInterface
        fun stopVpn() = ClashVpnService.stop(this@MainActivity)

        /** 配置变更后重启 VPN：TUN fd 一次性，stop（释放 fd）→ 延迟重新 establish 加载新配置。 */
        @JavascriptInterface
        fun restartVpn() {
            ClashVpnService.stop(this@MainActivity)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                ClashVpnService.start(this@MainActivity)
            }, 1500)
        }

        @JavascriptInterface
        fun consumeDeepLink(): String {
            val value = pendingDeepLink ?: return ""
            pendingDeepLink = null
            return value
        }

        /** A-U2：应用内更新。启动 APK 下载（SHA-256 校验后拉起安装器）。 */
        @JavascriptInterface
        fun startApkUpdate(url: String) = apkUpdateManager.start(url)

        /** A-U2：应用内更新。取消正在进行的 APK 下载。 */
        @JavascriptInterface
        fun cancelApkUpdate() = apkUpdateManager.cancel()

        /** A-U2：前端轮询兜底，返回最近一次 APK 更新状态快照。 */
        @JavascriptInterface
        fun consumeApkUpdateState(): String = apkUpdateManager.stateJson()

        /** A-U2：平台设置状态（电池优化白名单、通知权限），供设置页展示。 */
        @JavascriptInterface
        fun getPlatformStatus(): String = platformStatusJson()

        @JavascriptInterface
        fun openBatteryOptimizationSettings() {
            mainHandler.post {
                try {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (error: Exception) {
                    Log.w(TAG, "打开电池优化设置失败: ${error.message}")
                }
            }
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            mainHandler.post {
                try {
                    val intent = if (android.os.Build.VERSION.SDK_INT >= 26) {
                        Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    } else {
                        Intent(android.provider.Settings.ACTION_APPLICATION_SETTINGS)
                    }
                    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (error: Exception) {
                    Log.w(TAG, "打开通知设置失败: ${error.message}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val REQUEST_VPN = 3001
        private const val REQUEST_CONFIG_DOCUMENT = 3002
        private const val MAX_CONFIG_IMPORT_BYTES = 12 * 1024 * 1024
    }
}
