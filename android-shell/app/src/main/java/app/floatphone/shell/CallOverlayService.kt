package app.floatphone.shell

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.app.Service
import android.provider.Settings
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 通话系统浮窗：前台服务 + WindowManager。
 *
 * 网页里的悬浮元素出不了浏览器窗口，要浮在别的 App 上层只有原生一条路。
 *
 * 设计要点（每条都对应 docs/call-feature-porting-guide.md 的一个坑）：
 *
 * - 坑 1：头像绝不通过 Intent 传 data URL（Binder 事务上限约 1MB，几 MB 的头像必然炸，
 *   且症状是「小头像能过、大头像必炸」，极难定位）。这里先把头像落成 cacheDir 文件，
 *   Intent 只带路径，解码时按浮窗实际宽度降采样。
 * - 坑 2：Android 12+ 禁止 App 在后台启动前台服务。所以「通话一通」就调用 ACTION_START
 *   在前台把服务暖起来，窗口建出来但先藏着；切后台只改可见性，不再启动服务。
 * - 坑 3：浮窗显隐由 Activity 生命周期驱动（onHostBackground / onHostForeground），
 *   不依赖网页 visibilitychange —— App 退后台后 JS 会被系统冻结，那条链路源头就断了。
 * - 坑 4：addView 失败必须复位 rootView 并记录原因，否则之后每次 show 都只是在改一个
 *   根本没挂上的 View，浮窗永久失效且没有任何报错。
 * - 坑 5：整条链路静默吞异常时，「不出现」将没有任何线索。所以做 debugInfo()。
 * - 坑 11：浮窗主体 FLAG_NOT_FOCUSABLE（不抢焦点），后续回复条要单独开窗口。
 *
 * 当前实现范围：浮窗的出现/隐藏/拖动/点击回全屏/挂断。快捷回复条的独立窗口留待下一步。
 */
class CallOverlayService : Service() {

    companion object {
        const val CHANNEL_ID = "call_overlay"
        const val NOTIFICATION_ID = 0x0CA11

        private const val ACTION_START = "app.floatphone.shell.CALL_OVERLAY_START"
        private const val ACTION_SHOW = "app.floatphone.shell.CALL_OVERLAY_SHOW"
        private const val ACTION_HIDE = "app.floatphone.shell.CALL_OVERLAY_HIDE"
        private const val ACTION_STOP = "app.floatphone.shell.CALL_OVERLAY_STOP"
        private const val ACTION_HEARTBEAT_START = "app.floatphone.shell.CALL_HEARTBEAT_START"
        private const val ACTION_HEARTBEAT_STOP = "app.floatphone.shell.CALL_HEARTBEAT_STOP"
        private const val EXTRA_HEARTBEAT_INTERVAL = "heartbeatInterval"
        private const val EXTRA_HEARTBEAT_MAX = "heartbeatMax"

        private const val EXTRA_NAME = "name"
        private const val EXTRA_AVATAR_PATH = "avatarPath"
        private const val EXTRA_META = "meta"
        private const val EXTRA_CALL_ID = "callId"
        private const val EXTRA_ELAPSED = "elapsedSeconds"

        /** 浮窗最大宽度（dp）：头像解码降采样阈值参考 */
        private const val OVERLAY_WIDTH_DP = 76
        private const val OVERLAY_HEIGHT_DP = 104

        @Volatile private var liveInstance: CallOverlayService? = null
        @Volatile private var running = false

        /** 最近一次失败原因，debugInfo 里能看到（坑 5） */
        @Volatile private var lastError: String? = null

        fun canDraw(context: Context): Boolean =
            Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context)

        /**
         * 通话一通就在前台调用它：此时 App 一定在前台，启动前台服务不会被拒（坑 2）。
         * 头像先落成文件，Intent 只带路径（坑 1）。
         */
        fun start(context: Context, name: String, avatarDataUrl: String?, meta: String, callId: String, elapsedSeconds: Int) {
            val avatarPath = prepareAvatarRef(context, avatarDataUrl)
            val intent = Intent(context, CallOverlayService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_NAME, name)
                putExtra(EXTRA_AVATAR_PATH, avatarPath)
                putExtra(EXTRA_META, meta)
                putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_ELAPSED, elapsedSeconds)
            }
            runCatching { context.startForegroundService(intent) }
                .onFailure { lastError = "startForegroundService: ${it.javaClass.simpleName}: ${it.message}" }
        }

        fun update(context: Context, name: String, avatarDataUrl: String?, meta: String, callId: String, elapsedSeconds: Int) {
            val avatarPath = prepareAvatarRef(context, avatarDataUrl)
            val intent = Intent(context, CallOverlayService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_NAME, name)
                putExtra(EXTRA_AVATAR_PATH, avatarPath)
                putExtra(EXTRA_META, meta)
                putExtra(EXTRA_CALL_ID, callId)
                putExtra(EXTRA_ELAPSED, elapsedSeconds)
            }
            runCatching { context.startForegroundService(intent) }
                .onFailure { lastError = "update: ${it.javaClass.simpleName}: ${it.message}" }
        }

        /** 只改可见性，不重新启动服务（坑 2） */
        fun show(context: Context) {
            val instance = liveInstance
            if (instance != null) {
                instance.handler.post { instance.setOverlayVisible(true) }
                return
            }
            runCatching {
                context.startService(Intent(context, CallOverlayService::class.java).apply { action = ACTION_SHOW })
            }
        }

        fun hide(context: Context) {
            val instance = liveInstance
            if (instance != null) {
                instance.handler.post { instance.setOverlayVisible(false) }
                return
            }
            runCatching {
                context.startService(Intent(context, CallOverlayService::class.java).apply { action = ACTION_HIDE })
            }
        }

        /** 启动自动搭话心跳（坑 15）：间隔与次数由网页算好后传进来 */
        fun startHeartbeat(context: Context, intervalSeconds: Int, maxTicks: Int) {
            runCatching {
                context.startService(Intent(context, CallOverlayService::class.java).apply {
                    action = ACTION_HEARTBEAT_START
                    putExtra(EXTRA_HEARTBEAT_INTERVAL, intervalSeconds)
                    putExtra(EXTRA_HEARTBEAT_MAX, maxTicks)
                })
            }
        }

        fun stopHeartbeat(context: Context) {
            runCatching {
                context.startService(Intent(context, CallOverlayService::class.java).apply {
                    action = ACTION_HEARTBEAT_STOP
                })
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(Intent(context, CallOverlayService::class.java).apply { action = ACTION_STOP })
            }
            liveInstance?.let { instance ->
                instance.handler.post { instance.teardown() }
            }
        }

        /**
         * 显隐由 Activity 生命周期驱动（坑 3）。
         * 系统回调不受网页 JS 是否被冻结影响，这是唯一可靠的驱动源。
         */
        fun onHostBackground() {
            val instance = liveInstance ?: return
            instance.handler.post { instance.setOverlayVisible(true) }
        }

        fun onHostForeground() {
            val instance = liveInstance ?: return
            instance.handler.post { instance.setOverlayVisible(false) }
        }

        /**
         * 排障用（坑 5）：五项状态 + 最近一次失败原因。
         * 「不出现」时先看这里，别猜权限或时序。
         */
        fun debugInfo(context: Context): String = JSONObject()
            .put("canDraw", canDraw(context))
            .put("running", running)
            .put("hasInstance", liveInstance != null)
            .put("windowAdded", liveInstance?.rootView != null)
            .put("visible", liveInstance?.overlayVisible == true)
            // 时长不跳动时看这两项：tickerTicks 长期为 0/1 = 计时器没跑起来；
            // 它一直在涨但界面不动 = 更新没落到 metaView 上（窗口重建过）。
            .put("tickerTicks", liveInstance?.tickerTicks ?: 0)
            .put("elapsed", liveInstance?.currentElapsedSeconds() ?: 0)
            .put("lastError", lastError ?: "")
            .toString()

        /**
         * 头像落成 cacheDir 文件，返回绝对路径（坑 1）。
         * 已经是 http 直链或路径时不处理，直接返回原值。
         */
        fun prepareAvatarRef(context: Context, avatar: String?): String {
            val value = avatar?.trim().orEmpty()
            if (value.isEmpty()) return ""
            if (!value.startsWith("data:image/")) return value
            return runCatching {
                val comma = value.indexOf(',')
                if (comma < 0) return@runCatching ""
                val bytes = Base64.decode(value.substring(comma + 1), Base64.DEFAULT)
                val file = File(context.cacheDir, "call_overlay_avatar.img")
                file.writeBytes(bytes)
                file.absolutePath
            }.getOrDefault("")
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var rootView: View? = null
    private var rootLayout: LinearLayout? = null
    private var overlayVisible = false

    // ── 长按录音（真桌面语音）─────────────────────────
    // 录音放在前台服务里做：App 在后台时 WebView 的 JS 被冻结、getUserMedia
    // 拿不到麦克风，所以只能走原生。录音期间浮窗顶部出现一个透明底麦克风标
    // （红色=正在录），再点一下浮窗即停止并转写发送；拖动浮窗=取消本次录音。
    private var voiceRecorder: MediaRecorder? = null
    private var voiceFile: File? = null
    private var voiceRecordStartAt = 0L
    private var voiceUploading = false
    private var voiceBadge: TextView? = null

    private val voiceClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 头像位容器（图片与首字母兜底叠放） */
    private var avatarView: android.widget.FrameLayout? = null
    private var avatarImage: ImageView? = null
    private var avatarFallback: TextView? = null
    private var nameView: TextView? = null
    private var metaView: TextView? = null

    // 快捷回复条已改为独立 Activity（CallReplyActivity），这里不再持有窗口引用

    private var callName: String = ""
    private var callMeta: String = ""
    private var callId: String = ""
    private var avatarPath: String = ""

    /**
     * 时长按「墙钟」推算（坑 14）：网页把已通话秒数传过来时记一个基准点，
     * 之后每秒用 now - 基准 算出当前秒数。App 退后台、线程被节流都不影响正确性。
     */
    private var baseElapsedSeconds: Int = 0
    private var baseAtMillis: Long = 0
    private var ticker: Runnable? = null
    /** 已刷新帧数：ticker 是否真的在跑，看 debugInfo 的 tickerTicks 就知道 */
    private var tickerTicks: Int = 0

    private fun currentElapsedSeconds(): Int {
        if (baseAtMillis == 0L) return baseElapsedSeconds
        return baseElapsedSeconds + ((System.currentTimeMillis() - baseAtMillis) / 1000).toInt()
    }

    private fun applyElapsed(elapsedSeconds: Int) {
        // 只前进不后退：页面被冻结时上报的可能是旧值，无条件覆盖会把时长往回拽
        if (elapsedSeconds >= currentElapsedSeconds()) {
            baseElapsedSeconds = elapsedSeconds
            baseAtMillis = System.currentTimeMillis()
        }
    }

    private fun formatElapsed(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return "%02d:%02d".format(m, s)
    }

    /**
     * 每秒刷新时长。
     *
     * 调度顺序是这里唯一重要的事：**先 postDelayed，再刷新**。
     * 早先写的是「先刷新再 postDelayed」，一旦 refreshElapsedText 抛一次异常
     * （通知权限被撤、国产 ROM 拒绝 notify、metaView 已被回收等），
     * 调度链就断在那一帧——之后的 postDelayed 永远不会执行。
     * 用户看到的现象正是「浮窗上只有『语音通话中』，时长停在某个数字再也不动，
     * 只有窗口重新显示时才跳到新值」（因为 applyContent 里还会刷一次）。
     * 顺序反过来后，任何单帧异常都不会影响下一帧调度。
     */
    private fun startTicker() {
        if (ticker != null) return
        val runnable = object : Runnable {
            override fun run() {
                // 先续上下一帧，再干活：这一帧无论怎么炸，每秒一跳都不会断
                handler.postDelayed(this, 1000)
                tickerTicks += 1
                runCatching { refreshElapsedText() }
                    .onFailure { lastError = "ticker: ${it.javaClass.simpleName}: ${it.message}" }
            }
        }
        ticker = runnable
        handler.post(runnable)
    }

    private fun stopTicker() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
    }

    private fun refreshElapsedText() {
        val elapsed = currentElapsedSeconds()
        val prefix = if (callMeta.isNotEmpty()) "$callMeta · " else ""
        metaView?.text = prefix + formatElapsed(elapsed)
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    // ── 自动搭话心跳（坑 15）─────────────────────────────
    // 网页的 setInterval 在 App 退到后台后会被节流甚至冻结，
    // 「挂着也一直聊」就失效了。心跳放在前台服务的线程里，由它派发 tick 驱动页面。
    private var heartbeat: Runnable? = null
    private var heartbeatTicks = 0
    private var heartbeatMax = 0

    private fun startHeartbeat(intervalSeconds: Int, maxTicks: Int) {
        stopHeartbeat()
        heartbeatTicks = 0
        heartbeatMax = maxTicks
        val intervalMs = intervalSeconds.coerceAtLeast(1) * 1000L
        val runnable = object : Runnable {
            override fun run() {
                if (heartbeatMax > 0 && heartbeatTicks >= heartbeatMax) {
                    heartbeat = null
                    return
                }
                heartbeatTicks += 1
                ShellBus.dispatchOverlayEvent(
                    "tick",
                    JSONObject().put("callId", callId).put("index", heartbeatTicks),
                )
                handler.postDelayed(this, intervalMs)
            }
        }
        heartbeat = runnable
        handler.postDelayed(runnable, intervalMs)
    }

    private fun stopHeartbeat() {
        heartbeat?.let { handler.removeCallbacks(it) }
        heartbeat = null
        heartbeatTicks = 0
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        liveInstance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForeground(NOTIFICATION_ID, buildNotification())
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 注意：`when (intent?.action)` 不会把 intent 智能转换成非空，
        // 分支里直接用 intent 会编译失败（Only safe calls allowed on a nullable receiver）。
        // 所以先取一个非空局部变量。
        val cmd = intent ?: return START_STICKY
        when (cmd.action) {
            ACTION_START -> {
                readPayload(cmd)
                // 预热：此刻 App 在前台，窗口先建出来藏着（坑 2）
                ensureOverlay()
                setOverlayVisible(false)
                startTicker()
            }
            ACTION_SHOW -> setOverlayVisible(true)
            ACTION_HIDE -> setOverlayVisible(false)
            ACTION_STOP -> teardown()
            ACTION_HEARTBEAT_START -> {
                startHeartbeat(
                    cmd.getIntExtra(EXTRA_HEARTBEAT_INTERVAL, 0),
                    cmd.getIntExtra(EXTRA_HEARTBEAT_MAX, 0),
                )
            }
            ACTION_HEARTBEAT_STOP -> stopHeartbeat()
            else -> ensureOverlay()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        if (liveInstance === this) liveInstance = null
        // 服务销毁时必须放掉麦克风，否则录音器会一直占用设备
        runCatching { voiceRecorder?.let { runCatching { it.stop() }; runCatching { it.release() } } }
        voiceRecorder = null
        runCatching { voiceFile?.delete() }
        voiceFile = null
        stopTicker()
        stopHeartbeat()
        removeOverlay()
        super.onDestroy()
    }

    private fun readPayload(intent: Intent) {
        intent.getStringExtra(EXTRA_NAME)?.let { callName = it }
        intent.getStringExtra(EXTRA_META)?.let { callMeta = it }
        intent.getStringExtra(EXTRA_CALL_ID)?.let { callId = it }
        intent.getStringExtra(EXTRA_AVATAR_PATH)?.let { avatarPath = it }
        if (intent.hasExtra(EXTRA_ELAPSED)) {
            applyElapsed(intent.getIntExtra(EXTRA_ELAPSED, 0))
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "通话浮窗", NotificationManager.IMPORTANCE_LOW).apply {
                description = "通话进行中显示系统浮窗"
                setShowBadge(false)
            }
        )
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(callName.ifEmpty { "通话中" })
            .setContentText("通话进行中，返回小手机继续")
            .setSmallIcon(R.drawable.ic_stat)
            .setOngoing(true)
            .setContentIntent(pending)
            .build()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    /** 建窗口。失败要复位并记原因，否则浮窗永久失效且无报错（坑 4） */
    private fun ensureOverlay() {
        if (rootView != null) {
            applyContent()
            return
        }
        if (!canDraw(this)) {
            lastError = "缺少悬浮窗权限（设置 → 应用 → 显示在其他应用上层）"
            ShellBus.dispatchOverlayEvent("needPermission")
            return
        }
        val manager = windowManager ?: return

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(6))
            setBackgroundColor(0xCC1C1C1E.toInt())
        }

        // 头像位：图片 + 首字母兜底两层叠放。
        // 只用 ImageView 的话，加载失败时就是一块空白，用户无法区分「没图」和「浮窗坏了」。
        val avatarBox = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
            setBackgroundColor(0x33FFFFFF)
        }
        val avatarImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            )
            // 注意：底图不要挂 setOnClickListener（坑 11）——可点击的 ImageView 会消费触摸事件，
            // 父容器的拖动监听就永远收不到 DOWN/MOVE，表现为「拖不动，一按还跳回 App」。
        }
        val avatarFallback = TextView(this).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            )
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 22f
            text = "?"
        }
        avatarBox.addView(avatarImage)
        avatarBox.addView(avatarFallback)
        val name = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 10f
            maxWidth = dp(OVERLAY_WIDTH_DP)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        val meta = TextView(this).apply {
            setTextColor(0xB3FFFFFF.toInt())
            textSize = 9f
            maxLines = 1
            gravity = Gravity.CENTER
        }

        // 录音麦克风标：透明底，只在录音期间可见。
        // 放在头像上方，与设计一致；默认 GONE，不占位、不影响日常外观。
        val badge = TextView(this).apply {
            text = "🎤"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            // 透明底 + 轻微红色光晕表示"正在录"，不用实色块，避免遮挡桌面
            setBackgroundColor(0x00000000)
            setShadowLayer(6f, 0f, 0f, 0xFFFF3B30.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(2) }
            visibility = View.GONE
        }
        voiceBadge = badge

        layout.addView(badge)
        layout.addView(avatarBox)
        layout.addView(name)
        layout.addView(meta)

        avatarView = avatarBox
        this.avatarImage = avatarImage
        this.avatarFallback = avatarFallback
        nameView = name
        metaView = meta

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(160)
        }

        // 拖动：监听放在最外层布局上；单击（未拖动）回全屏
        layout.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var startX = 0
            private var startY = 0
            private var dragging = false

            private var longPressPosted = false
            // 长按刚触发录音的那一次抬手，不能被当成「说完了」
            private var suppressUpAfterStart = false
            // 录音中按下的这一下，抬手时视为「说完了」
            private var voiceTapArmed = false

            private val longPressRunnable = Runnable {
                // 长按：直接开始录音（浮窗顶部出现红色麦克风标）。
                // 抬手不停止录音——用户说完再点一下浮窗才发送。
                longPressPosted = false
                suppressUpAfterStart = true
                dragging = false
                startVoiceRecording()
            }

            // 双击判定：单击必须延后 300ms 才执行，否则双击的第一下会先把
            // 用户拽回 App 全屏，第二下就落在一个不同的界面上。
            private var lastTapAt = 0L
            private var singleTapPosted = false
            private val singleTapRunnable = Runnable {
                singleTapPosted = false
                // 轻点：回到小手机并恢复通话全屏
                ShellBus.dispatchOverlayEvent("restore", JSONObject().put("callId", callId))
                runCatching {
                    startActivity(
                        Intent(this@CallOverlayService, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        }
                    )
                }.onFailure { lastError = "startActivity: ${it.message}" }
            }

            private val doubleTapRunnable = Runnable { showReplyBar() }

            override fun onTouch(v: View, event: android.view.MotionEvent): Boolean {
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY
                        startX = params.x; startY = params.y
                        dragging = false
                        if (voiceRecorder != null) {
                            // 录音中：这一下按下就是「我说完了」，抬手时发送
                            voiceTapArmed = true
                            return true
                        }
                        voiceTapArmed = false
                        longPressPosted = true
                        handler.postDelayed(longPressRunnable, 550)
                        return true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        val moved = kotlin.math.abs(dx) > dp(4) || kotlin.math.abs(dy) > dp(4)
                        if (voiceRecorder != null) {
                            // 录音中拖动 = 取消本次录音（避免误发）
                            if (moved && !dragging) {
                                dragging = true
                                cancelVoiceRecording()
                            }
                            return true
                        }
                        if (!dragging && moved) {
                            dragging = true
                            // 手指一移动就取消长按，避免「想拖动却开始录音」
                            if (longPressPosted) {
                                handler.removeCallbacks(longPressRunnable)
                                longPressPosted = false
                            }
                        }
                        if (dragging) {
                            params.x = startX + dx.toInt()
                            params.y = startY + dy.toInt()
                            runCatching { manager.updateViewLayout(layout, params) }
                        }
                        return true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        // 长按刚触发录音的那次抬手：录音继续，不当作发送
                        if (suppressUpAfterStart) {
                            suppressUpAfterStart = false
                            return true
                        }
                        if (voiceRecorder != null) {
                            val shouldSend = voiceTapArmed && !dragging
                            voiceTapArmed = false
                            if (shouldSend) stopVoiceAndSend()
                            return true
                        }
                        if (longPressPosted) {
                            handler.removeCallbacks(longPressRunnable)
                            longPressPosted = false
                        }
                        if (!dragging) {
                            val now = System.currentTimeMillis()
                            if (now - lastTapAt < 300) {
                                // 双击：唤出打字回复框，全程留在桌面
                                lastTapAt = 0L
                                if (singleTapPosted) {
                                    handler.removeCallbacks(singleTapRunnable)
                                    singleTapPosted = false
                                }
                                handler.postDelayed(doubleTapRunnable, 60)
                            } else {
                                // 第一下：先别急着回 App，等 300ms 看有没有第二下
                                lastTapAt = now
                                if (!singleTapPosted) {
                                    singleTapPosted = true
                                    handler.postDelayed(singleTapRunnable, 300)
                                }
                            }
                        }
                        return true
                    }
                }
                return false
            }
        })

        val added = runCatching { manager.addView(layout, params) }
        if (added.isFailure) {
            // 坑 4：失败必须复位，别留一个非空的 rootView 骗自己
            rootLayout = null
            rootView = null
            avatarView = null
            // 必须带 this.：本函数里有同名局部 val（avatarImage / avatarFallback），
            // 不加限定符会变成给局部 val 赋值，编译器同时报「Val cannot be reassigned」
            // 和「Null can not be a value of a non-null type」两条错。
            this.avatarImage = null
            this.avatarFallback = null
            nameView = null
            metaView = null
            added.exceptionOrNull()?.let {
                lastError = "addView: ${it.javaClass.simpleName}: ${it.message}"
            }
            ShellBus.dispatchOverlayEvent("needPermission")
            return
        }
        rootLayout = layout
        rootView = layout
        layout.visibility = if (overlayVisible) View.VISIBLE else View.GONE
        applyContent()
    }

    private fun applyContent() {
        nameView?.text = callName
        metaView?.text = callMeta
        loadAvatar()
        // 窗口一建好就显示当前时长，别等下一个整秒才跳出来
        refreshElapsedText()
    }

    /**
     * 加载头像。
     *
     * 三种来源都要支持，否则就是静默失败——BitmapFactory.decodeFile 在路径不是文件时
     * 返回 null 而不抛异常，只写 if (bitmap != null) 会变成「没图、也没错误」：
     *   1. cacheDir 里的文件路径（data URL 经 prepareAvatarRef 落盘，正常路径）
     *   2. http(s) 外链（角色头像允许外链），必须异步下载
     *   3. 其他（如 IndexedDB 的资产 ID）—— 无法解析，记录原因并显示首字母占位
     */
    private fun loadAvatar() {
        val view = avatarView ?: return
        if (avatarPath.isEmpty()) {
            setAvatarFallback("空")
            lastError = "头像为空：网页未传来 avatar"
            return
        }
        when {
            avatarPath.startsWith("http://") || avatarPath.startsWith("https://") -> {
                Thread {
                    runCatching {
                        val request = okhttp3.Request.Builder().url(avatarPath).build()
                        val client = okhttp3.OkHttpClient()
                        client.newCall(request).execute().use { response ->
                            val bytes = response.body?.bytes()
                            if (bytes != null && bytes.isNotEmpty()) {
                                val bitmap = decodeSampledBytes(bytes)
                                handler.post {
                                    if (bitmap != null) setAvatarBitmap(bitmap)
                                    else setAvatarFallback(callName)
                                }
                            } else {
                                handler.post { setAvatarFallback(callName) }
                                lastError = "头像下载为空: ${response.code}"
                            }
                        }
                    }.onFailure {
                        lastError = "头像下载失败: ${it.javaClass.simpleName}: ${it.message}"
                        handler.post { setAvatarFallback(callName) }
                    }
                }.start()
            }
            avatarPath.startsWith("data:image/") -> {
                // 理论上不会走到：prepareAvatarRef 已把 data URL 落成文件。留着记录线索。
                setAvatarFallback(callName)
                lastError = "头像仍是 data URL，未落成文件"
            }
            else -> {
                val bitmap = decodeSampledFile(avatarPath)
                if (bitmap != null) {
                    setAvatarBitmap(bitmap)
                } else {
                    // 到这里说明 avatarPath 既不是 http 也不像可读文件（例如资产 ID）
                    setAvatarFallback(callName)
                    lastError = "头像解码失败，path=$avatarPath"
                }
            }
        }
    }

    private fun setAvatarBitmap(bitmap: Bitmap) {
        avatarImage?.setImageBitmap(bitmap)
        avatarImage?.visibility = View.VISIBLE
        avatarFallback?.visibility = View.GONE
    }

    /** 没有可用头像时显示首字母，别留一块空白让对方以为浮窗坏了 */
    private fun setAvatarFallback(name: String) {
        avatarImage?.setImageDrawable(null)
        avatarImage?.visibility = View.GONE
        avatarFallback?.text = name.trim().take(1).ifEmpty { "?" }
        avatarFallback?.visibility = View.VISIBLE
    }

    private fun decodeSampledFile(path: String): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeFile(path, options)
    }.getOrNull()

    private fun decodeSampledBytes(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }.getOrNull()

    /** 按浮窗实际宽度降采样，避免大图撑爆内存（坑 1） */
    private fun sampleSizeFor(width: Int): Int {
        val target = dp(OVERLAY_WIDTH_DP).coerceAtLeast(1) * 2
        var sample = 1
        while (width / sample > target && sample < 16) sample *= 2
        return sample
    }

    private fun setOverlayVisible(visible: Boolean) {
        overlayVisible = visible
        ensureOverlay()
        val view = rootView ?: return
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /**
     * 快捷回复条。
     *
     * 早先是「在服务里另开一个 TYPE_APPLICATION_OVERLAY 窗口 + FLAG_NOT_TOUCH_MODAL
     * + SOFT_INPUT_ADJUST_RESIZE」。这个组合在真机上会「一点输入框屏幕就开始闪」：
     * overlay 窗口不受 Activity 那套软键盘编排管，键盘一弹系统就按 ADJUST_RESIZE
     * 反复重算窗口尺寸，尺寸变化触发焦点变化，焦点变化又让键盘收起/重开 ——
     * 一个肉眼可见的闪烁死循环。
     *
     * 现在改为拉起一个透明主题的 Activity（CallReplyActivity）：Activity 窗口的
     * 软键盘行为由系统原生处理，不会有这个循环；顺带也能把输入条做成像样的底部卡片，
     * 而不是一条贴在屏幕下方、没有圆角也没有边距的灰条。
     *
     * 后台启动 Activity 之所以可行：本服务本身就依赖 SYSTEM_ALERT_WINDOW，
     * 持有该权限的应用属于 Android 10+「后台启动 Activity」限制的豁免情形。
     */
    private fun showReplyBar() {
        runCatching {
            startActivity(
                Intent(this, CallReplyActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(CallReplyActivity.EXTRA_CALL_ID, callId)
                    putExtra(CallReplyActivity.EXTRA_NAME, callName)
                    putExtra(CallReplyActivity.EXTRA_META, callMeta)
                },
            )
        }.onFailure { lastError = "showReplyBar: ${it.javaClass.simpleName}: ${it.message}" }
    }

    // ── 长按录音：开始 / 发送 / 取消 ───────────────────

    /**
     * 长按浮窗触发：立刻开始录音（用户不必再按麦克风标）。
     * 浮窗顶部显示红色麦克风标；抬手不停止，说完再点一下浮窗才发送。
     */
    private fun startVoiceRecording() {
        if (voiceRecorder != null || voiceUploading) return

        val config = VoiceSttConfig.load(this)
        if (config.apiKey.isEmpty()) {
            // 没配 Key 时引导到配置面板，而不是静默失败
            lastError = "语音未配置：缺少 API Key"
            voiceBadge?.let {
                it.text = "⚙"
                it.visibility = View.VISIBLE
                it.setTextColor(0xFFFFD60A.toInt())
            }
            runCatching {
                startActivity(
                    Intent(this, VoiceReplyActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        putExtra(VoiceReplyActivity.EXTRA_CALL_ID, callId)
                        putExtra(VoiceReplyActivity.EXTRA_NAME, callName)
                    },
                )
            }.onFailure { lastError = "startVoiceRecording: ${it.message}" }
            return
        }

        val file = File(cacheDir, "voice_overlay_${System.currentTimeMillis()}.m4a")
        val mr = try {
            if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        } catch (e: Throwable) {
            showVoiceHint("录音器不可用")
            lastError = "MediaRecorder 构造: ${e.javaClass.simpleName}"
            return
        }

        val started = runCatching {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            // m4a/AAC：多数 OpenAI 兼容 ASR 对 webm 支持差，m4a 最稳
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(16000)
            mr.setAudioEncodingBitRate(32000)
            mr.setOutputFile(file.absolutePath)
            mr.prepare()
            mr.start()
        }

        if (started.isFailure) {
            val err = started.exceptionOrNull()
            runCatching { mr.release() }
            lastError = "录音启动失败: ${err?.javaClass?.simpleName}: ${err?.message}"
            showVoiceHint("录音启动失败")
            return
        }

        voiceRecorder = mr
        voiceFile = file
        voiceRecordStartAt = System.currentTimeMillis()
        updateVoiceBadge(recording = true)
    }

    /** 说完点一下浮窗：停止录音 → 上传转写 → 派发 reply 交给网页 */
    private fun stopVoiceAndSend() {
        val mr = voiceRecorder ?: return
        voiceRecorder = null
        val heldMs = System.currentTimeMillis() - voiceRecordStartAt

        val stopped = runCatching { mr.stop() }
        runCatching { mr.release() }

        if (stopped.isFailure) {
            voiceFile?.delete()
            voiceFile = null
            updateVoiceBadge(recording = false)
            showVoiceHint("录音失败，请重试")
            return
        }

        if (heldMs < 500) {
            voiceFile?.delete()
            voiceFile = null
            updateVoiceBadge(recording = false)
            showVoiceHint("说话时间太短")
            return
        }

        val file = voiceFile
        voiceFile = null
        if (file == null || !file.exists() || file.length() <= 0) {
            updateVoiceBadge(recording = false)
            showVoiceHint("没有录到声音")
            return
        }

        voiceUploading = true
        voiceBadge?.let {
            it.text = "…"
            it.visibility = View.VISIBLE
            it.setTextColor(0xFF60A5FA.toInt())
        }

        Thread {
            val result = uploadVoiceForText(file)
            file.delete()
            handler.post {
                voiceUploading = false
                updateVoiceBadge(recording = false)
                result.onSuccess { text ->
                    showVoiceHint("已发送")
                    ShellBus.dispatchOverlayEvent(
                        "reply",
                        JSONObject().put("text", text).put("callId", callId),
                    )
                }.onFailure { err ->
                    lastError = "语音转写失败: ${err.message}"
                    showVoiceHint("转写失败")
                }
            }
        }.start()
    }

    /** 录音中拖动浮窗 = 取消，不发送、不留文件 */
    private fun cancelVoiceRecording() {
        val mr = voiceRecorder ?: return
        voiceRecorder = null
        runCatching { mr.stop() }
        runCatching { mr.release() }
        voiceFile?.delete()
        voiceFile = null
        updateVoiceBadge(recording = false)
        showVoiceHint("已取消")
    }

    private fun updateVoiceBadge(recording: Boolean) {
        val badge = voiceBadge ?: return
        if (recording) {
            badge.text = "🎤"
            badge.setTextColor(0xFFFF3B30.toInt())
            badge.visibility = View.VISIBLE
        } else {
            badge.visibility = View.GONE
        }
    }

    /** 浮窗底部状态行临时显示一句提示（不弹 Toast，避免遮挡桌面） */
    private fun showVoiceHint(text: String) {
        val view = metaView ?: return
        view.text = text
        handler.postDelayed({ runCatching { refreshElapsedText() } }, 1600)
    }

    /** 上传到 OpenAI 兼容 /audio/transcriptions，返回识别文本 */
    private fun uploadVoiceForText(file: File): Result<String> = runCatching {
        val config = VoiceSttConfig.load(this)
        val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", config.model)
            .addFormDataPart("file", "speech.m4a", file.asRequestBody("audio/m4a".toMediaType()))
        if (config.language.isNotEmpty() && !config.language.equals("auto", true)) {
            bodyBuilder.addFormDataPart("language", config.language)
        }

        val request = Request.Builder()
            .url("${config.baseUrl}/audio/transcriptions")
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(bodyBuilder.build())
            .build()

        voiceClient.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${raw.take(160)}")
            }
            val json = runCatching { JSONObject(raw) }.getOrNull()
            val text = (json?.optString("text").orEmpty()).ifEmpty { raw }.trim()
            if (text.isEmpty() || text.startsWith("{")) throw IllegalStateException("未识别到内容")
            text
        }
    }

    /**
     * 语音配置面板（仅在未配置时由长按引导打开）。
     * 配置填好后主要走浮窗长按录音，这个页面平时不会出现。
     */
    private fun showVoiceBar() {
        runCatching {
            startActivity(
                Intent(this, VoiceReplyActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(VoiceReplyActivity.EXTRA_CALL_ID, callId)
                    putExtra(VoiceReplyActivity.EXTRA_NAME, callName)
                },
            )
        }.onFailure { lastError = "showVoiceBar: ${it.javaClass.simpleName}: ${it.message}" }
    }

    /**
     * 回复条现在是独立 Activity，生命周期归 Activity 自己（发送或点空白即 finish），
     * 服务这边没有窗口要拆。保留这个空实现是给 removeOverlay / teardown 留一个
     * 统一收口，将来若再挂别的附属窗口也在这里拆。
     */
    private fun hideReplyBar() {
        // 无窗口需要拆除（旧版 overlay 回复条已移除）
    }

    private fun removeOverlay() {
        hideReplyBar()
        val view = rootView ?: return
        runCatching { windowManager?.removeView(view) }
            .onFailure { lastError = "removeView: ${it.message}" }
        rootView = null
        rootLayout = null
        avatarView = null
        avatarImage = null
        avatarFallback = null
        nameView = null
        metaView = null
    }

    private fun teardown() {
        removeOverlay()
        overlayVisible = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        running = false
        if (liveInstance === this) liveInstance = null
    }

    /** Android 8+ 必须用 TYPE_APPLICATION_OVERLAY；更早用 TYPE_PHONE */
    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
}
