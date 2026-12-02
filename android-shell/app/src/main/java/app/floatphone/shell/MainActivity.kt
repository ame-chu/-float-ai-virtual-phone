package app.floatphone.shell

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat

/**
 * Float 小手机安卓壳：全屏 WebView 直接加载线上站点。
 * 网页每次部署即时生效，本壳只负责原生能力（推送长连接、文件上下行、外链）。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        val SITE_URL: String = BuildConfig.SITE_URL
        // 与 build.gradle 的 versionName 保持一致，方便在网页里确认装的是哪个壳版本
        const val VERSION = "1.3.0"
        /** 来电接听等场景的站内深链（必须以 SITE_URL 开头，否则忽略） */
        const val EXTRA_OPEN_URL = "open_url"
    }

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    /** 排障用：最后一次 onPermissionRequest 的实况（网页侧可通过 AndroidShell.getMediaDebugInfo 读取） */
    private var lastPermissionEvent: String = "（本次启动还没收到过网页的权限请求）"

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val data = result.data?.data
        callback.onReceiveValue(if (data != null) arrayOf(data) else emptyArray())
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) PushService.start(this)
    }

    // 网页侧 getUserMedia（通话按住说话、语音条录音、视频通话摄像头）触发的
    // WebView 权限请求在 WebChromeClient.onPermissionRequest 里处理。
    // 不实现它时 WebView 会静默拒绝，页面永远拿不到麦克风。

    /**
     * 系统运行时权限的申请器（麦克风 / 摄像头）。
     *
     * 关键背景：WebView 的 android.webkit.PermissionRequest 生命周期极短，
     * 弹系统权限窗让用户点「允许」往往要 2~5 秒，等回调回来这个 request 已经失效，
     * 再 grant() 等于作用在一个废对象上——页面依旧拿不到麦克风。
     * 表现就是：用户明明在系统设置里授权了，页面仍提示「不支持麦克风 / 权限被拒」。
     *
     * 所以不能等 WebView 请求时才去申请系统权限（那是旧实现，PWA 正常、
     * 壳内必失败的根因：浏览器自己管权限，没有这层中间人）。
     * 改为【启动时预先拿到系统权限】，onPermissionRequest 触发时直接走
     * 「缺失为空 → 立即 grant」那条零延迟的分支。
     */
    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // 结果不在这里消费：onPermissionRequest 每次都会重新查系统权限，
        // 有就直授、没有就拒绝并再次引导授权。
    }

    /** 启动时预申请媒体权限，避免 WebView 的 PermissionRequest 在等系统弹窗时失效 */
    private fun ensureMediaPermissions() {
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
            .filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
        if (missing.isNotEmpty()) {
            runCatching { mediaPermissionLauncher.launch(missing.toTypedArray()) }
        }
    }

    private fun webResourcePermissions(resource: String): List<String> = when (resource) {
        android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE -> listOf(Manifest.permission.RECORD_AUDIO)
        android.webkit.PermissionRequest.RESOURCE_VIDEO_CAPTURE -> listOf(Manifest.permission.CAMERA)
        else -> emptyList()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        // 音量键默认调媒体流：WebView 里的语音条/TTS 都走媒体流播放，
        // 不设的话短音频没在播时按键调的是铃声，用户感觉"音量键无效、声音巨大"
        volumeControlStream = AudioManager.STREAM_MUSIC

        // 仅 debug 构建开启 WebView 远程调试：电脑 Chrome 的 chrome://inspect 可直连
        // 壳内页面，看 console 与 getUserMedia 的真实报错（正式包不开，避免暴露调试接口）。
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            userAgentString = "$userAgentString FloatShell/$VERSION"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)

        webView.addJavascriptInterface(ShellBridge(), "AndroidShell")
        // 原生 → 网页事件通道：浮窗点击、挂断权限提示等都经它派发 CustomEvent
        ShellBus.attach(webView)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val scheme = url.scheme ?: return false
                // 站内导航留在壳里；http(s) 外链和自定义协议（shortcuts:// 等）交给系统
                if (scheme == "http" || scheme == "https") {
                    if (url.host == Uri.parse(SITE_URL).host) return false
                    return runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, url)); true
                    }.getOrDefault(true)
                }
                return runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, url)); true
                }.getOrDefault(true)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) {
                val supported = request.resources.filter { webResourcePermissions(it).isNotEmpty() }
                val origin = runCatching { request.origin.toString() }.getOrDefault("?")
                if (supported.isEmpty()) {
                    lastPermissionEvent = "收到请求但无匹配资源 resources=${request.resources.joinToString()} origin=$origin → deny"
                    runCatching { request.deny() }
                    return
                }
                val missing = supported.flatMap { webResourcePermissions(it) }
                    .distinct()
                    .filter { ContextCompat.checkSelfPermission(this@MainActivity, it) != PackageManager.PERMISSION_GRANTED }
                if (missing.isEmpty()) {
                    // 正常路径：启动时 ensureMediaPermissions() 已拿到系统权限，这里零延迟直授
                    val grantError = runCatching { request.grant(supported.toTypedArray()) }.exceptionOrNull()
                    lastPermissionEvent = if (grantError == null) {
                        "系统权限已授予 → grant(${supported.joinToString()}) origin=$origin"
                    } else {
                        "系统权限已授予但 grant 抛错：${grantError.javaClass.simpleName}: ${grantError.message} origin=$origin"
                    }
                    if (grantError != null) {
                        Toast.makeText(this@MainActivity, "麦克风授权失败，请重开 App 再试", Toast.LENGTH_LONG).show()
                    }
                    return
                }
                lastPermissionEvent = "系统权限未授予 missing=${missing.joinToString()} origin=$origin → deny 并申请系统权限"
                // 系统权限还没给（用户首次安装、或在设置里撤销过）。
                // 这里【绝不能】把 request 存起来等系统弹窗：它几秒后就失效，
                // 用户点完「允许」再 grant 是无效的，页面拿到的仍是拒绝。
                // 正确做法是立刻 deny 本次，然后申请系统权限；用户授权后
                // 页面重新调用 getUserMedia，就会走上面那条直授分支。
                runCatching { request.deny() }
                runCatching { mediaPermissionLauncher.launch(missing.toTypedArray()) }
                // 告诉页面「去要权限了，稍后重试」，避免它把这次失败当成设备不支持
                runCatching {
                    ShellBus.dispatchOverlayEvent(
                        "mediaPermission",
                        org.json.JSONObject().put("resources", org.json.JSONArray(missing)),
                    )
                }
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                filePathCallback?.onReceiveValue(emptyArray())
                filePathCallback = callback
                // 不用 params.createIntent()：它把网页的 accept 原样翻译成 Intent 的类型过滤，
                // 而安卓 DocumentsUI 对 .js/.mjs/.txt 这些后缀推断不出 MIME（多数落到
                // application/octet-stream 或空），文件在列表里直接灰掉甚至不显示。
                // 聊天插件只能靠「选 .js 文件」安装，这条路一断就完全装不了插件。
                // 改为不过滤类型：壳不做内容审查，真正的校验由网页侧的插件安装逻辑负责。
                return runCatching {
                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        // 部分国产 ROM 的文档选择器需要显式给出 EXTRA，否则同样只列图片/视频
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("*/*"))
                    }
                    fileChooserLauncher.launch(intent); true
                }.getOrElse {
                    filePathCallback = null; false
                }
            }
        }

        // 备份导出等下载：交给系统下载管理器，落到公共下载目录
        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            runCatching {
                if (url.startsWith("blob:") || url.startsWith("data:")) {
                    // blob/data 由页面内 JS 触发的 a[download] 处理；提示用户等待
                    Toast.makeText(this, "正在导出…", Toast.LENGTH_SHORT).show()
                    return@DownloadListener
                }
                val request = DownloadManager.Request(Uri.parse(url)).apply {
                    addRequestHeader("User-Agent", userAgent)
                    addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    setDestinationInExternalPublicDir(
                        Environment.DIRECTORY_DOWNLOADS,
                        android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType),
                    )
                }
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                Toast.makeText(this, "已开始下载到「下载」目录", Toast.LENGTH_SHORT).show()
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else moveTaskToBack(true)
            }
        })

        // 冷启动带深链（如来电接听）直接加载目标；否则加载首页
        webView.loadUrl(consumeOpenUrl(intent) ?: SITE_URL)
        ensurePushService()
        // 必须在页面调用 getUserMedia 之前拿到系统麦克风/摄像头权限，
        // 否则 WebView 的 PermissionRequest 会等到过期（详见 mediaPermissionLauncher 注释）
        ensureMediaPermissions()
    }

    /** singleTask：App 已在运行时（如全屏来电页接听）通过 onNewIntent 送达深链 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val target = consumeOpenUrl(intent) ?: return
        // SPA 已加载：loadUrl 到同页 hash 只触发 hashchange，不会整页重载
        webView.loadUrl(target)
    }

    private fun consumeOpenUrl(intent: Intent?): String? {
        val target = intent?.getStringExtra(EXTRA_OPEN_URL) ?: return null
        intent.removeExtra(EXTRA_OPEN_URL)
        return target.takeIf { it.startsWith(SITE_URL) }
    }

    private fun ensurePushService() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            PushService.start(this)
        }
    }

    override fun onDestroy() {
        ShellBus.detach(webView)
        CookieManager.getInstance().flush()
        webView.destroy()
        super.onDestroy()
    }

    /**
     * 浮窗显隐的驱动源（坑 3）。
     *
     * 不能靠网页的 visibilitychange：App 一退到后台，WebView 的 JS 会被系统冻结或节流，
     * 「网页通知原生显示浮窗」这条链路在源头就断了。而 onStop / onStart 是系统回调，
     * 不受 JS 是否在跑影响。网页那条链路保留为辅助，但不能当主路径。
     */
    override fun onStop() {
        super.onStop()
        CallOverlayService.onHostBackground()
    }

    override fun onStart() {
        super.onStart()
        CallOverlayService.onHostForeground()
        // 主动通知网页「App 回到前台」。
        // 不能指望页面的 visibilitychange：WebView 在后台时 JS 被冻结，
        // 恢复瞬间那个事件经常不触发，于是网页不知道该把通话界面接回来。
        // 延迟一点派发，确保 WebView 的 JS 已经恢复执行。
        webView.postDelayed({
            ShellBus.dispatchOverlayEvent("hostForeground")
        }, 300)
    }

    /** 暴露给网页的原生桥（网页侧可用 window.AndroidShell 特性检测壳环境）。 */
    inner class ShellBridge {
        @JavascriptInterface
        fun getVersion(): String = VERSION

        /**
         * 麦克风排障：页面拿不到麦克风时，先看这里断在哪一环。
         * recordAudio / camera：系统运行时权限是否真的已授予；
         * lastPermissionEvent：最后一次 onPermissionRequest 走了哪条分支（grant / deny / 未收到）。
         */
        @JavascriptInterface
        fun getMediaDebugInfo(): String = runCatching {
            fun granted(permission: String): Boolean =
                ContextCompat.checkSelfPermission(this@MainActivity, permission) == PackageManager.PERMISSION_GRANTED
            org.json.JSONObject()
                .put("version", VERSION)
                .put("recordAudio", granted(Manifest.permission.RECORD_AUDIO))
                .put("camera", granted(Manifest.permission.CAMERA))
                .put("lastPermissionEvent", lastPermissionEvent)
                .toString()
        }.getOrDefault("{}")

        /** 打开本应用的系统设置页（引导用户关电池限制、开自启动）。 */
        @JavascriptInterface
        fun openAppSettings() {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        /** 请求忽略电池优化（保活关键一步）。 */
        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun requestIgnoreBatteryOptimization() {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        // ── 通话系统浮窗（支柱 B）────────────────────────────
        // 网页侧用法：if (window.AndroidShell?.startCallOverlay) { ... }
        // 全部 runCatching：浮窗出问题不能拖垮通话本身。

        /**
         * 通话一通就调用：此刻 App 在前台，启动前台服务不会被系统拒绝（坑 2）。
         * 窗口会建出来但先藏着，等 onStop 才显示。
         */
        @JavascriptInterface
        fun startCallOverlay(
            name: String,
            avatar: String,
            meta: String,
            callId: String,
            elapsedSeconds: Int,
        ): Boolean {
            if (!CallOverlayService.canDraw(this@MainActivity)) {
                ShellBus.dispatchOverlayEvent("needPermission")
                return false
            }
            CallOverlayService.start(this@MainActivity, name, avatar, meta, callId, elapsedSeconds)
            return true
        }

        @JavascriptInterface
        fun updateCallOverlay(
            name: String,
            avatar: String,
            meta: String,
            callId: String,
            elapsedSeconds: Int,
        ) {
            CallOverlayService.update(this@MainActivity, name, avatar, meta, callId, elapsedSeconds)
        }

        /** 只改可见性，不重新启动服务 */
        @JavascriptInterface
        fun showCallOverlay() {
            CallOverlayService.show(this@MainActivity)
        }

        @JavascriptInterface
        fun hideCallOverlay() {
            CallOverlayService.hide(this@MainActivity)
        }

        @JavascriptInterface
        fun stopCallOverlay() {
            CallOverlayService.stop(this@MainActivity)
        }

        /** 浮窗权限是否已授予（SYSTEM_ALERT_WINDOW 属特殊权限，只能查，不能弹窗申请） */
        @JavascriptInterface
        fun canDrawOverlay(): Boolean = CallOverlayService.canDraw(this@MainActivity)

        /**
         * 跳系统设置让用户手动开浮窗权限（坑 18）。
         * 特殊权限 requestPermissions() 弹不出窗，只能这样。
         */
        @JavascriptInterface
        fun requestOverlayPermission() {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        /**
         * 排障面板数据（坑 5）：canDraw / running / hasInstance / windowAdded / visible / lastError。
         * 「浮窗不出现」时先看这里，哪一项为否就是哪一环断了。
         */
        @JavascriptInterface
        fun getOverlayDebugInfo(): String =
            runCatching { CallOverlayService.debugInfo(this@MainActivity) }.getOrDefault("{}")

        /**
         * 自动搭话心跳（坑 15）：网页的 setInterval 在后台会被冻结，
         * 所以由前台服务的线程按间隔派发 tick 驱动页面。
         */
        @JavascriptInterface
        fun startAutoChatHeartbeat(intervalSeconds: Int, maxTicks: Int) {
            CallOverlayService.startHeartbeat(this@MainActivity, intervalSeconds, maxTicks)
        }

        @JavascriptInterface
        fun stopAutoChatHeartbeat() {
            CallOverlayService.stopHeartbeat(this@MainActivity)
        }

        /** 用户授权后已经运行的进程不会自动感知，页面重新可见时重查一次（坑 18） */
        @JavascriptInterface
        fun getOverlayVersion(): String = "2"
    }
}
