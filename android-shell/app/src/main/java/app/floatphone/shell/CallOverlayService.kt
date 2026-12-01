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
import org.json.JSONObject
import java.io.File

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

    private var avatarView: ImageView? = null
    private var nameView: TextView? = null
    private var metaView: TextView? = null

    private var callName: String = ""
    private var callMeta: String = ""
    private var callId: String = ""
    private var avatarPath: String = ""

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
        when (intent?.action) {
            ACTION_START -> {
                readPayload(intent)
                // 预热：此刻 App 在前台，窗口先建出来藏着（坑 2）
                ensureOverlay()
                setOverlayVisible(false)
            }
            ACTION_SHOW -> setOverlayVisible(true)
            ACTION_HIDE -> setOverlayVisible(false)
            ACTION_STOP -> teardown()
            else -> ensureOverlay()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        if (liveInstance === this) liveInstance = null
        removeOverlay()
        super.onDestroy()
    }

    private fun readPayload(intent: Intent) {
        intent.getStringExtra(EXTRA_NAME)?.let { callName = it }
        intent.getStringExtra(EXTRA_META)?.let { callMeta = it }
        intent.getStringExtra(EXTRA_CALL_ID)?.let { callId = it }
        intent.getStringExtra(EXTRA_AVATAR_PATH)?.let { avatarPath = it }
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

        val avatar = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
            // 注意：底图不要挂 setOnClickListener（坑 11）——可点击的 ImageView 会消费触摸事件，
        }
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

        layout.addView(avatar)
        layout.addView(name)
        layout.addView(meta)

        avatarView = avatar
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

            override fun onTouch(v: View, event: android.view.MotionEvent): Boolean {
                when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY
                        startX = params.x; startY = params.y
                        dragging = false
                        return true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (!dragging && (kotlin.math.abs(dx) > dp(4) || kotlin.math.abs(dy) > dp(4))) {
                            dragging = true
                        }
                        if (dragging) {
                            params.x = startX + dx.toInt()
                            params.y = startY + dy.toInt()
                            runCatching { manager.updateViewLayout(layout, params) }
                        }
                        return true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (!dragging) {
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
    }

    /** 按浮窗实际宽度降采样解码，避免大图撑爆内存（坑 1） */
    private fun loadAvatar() {
        val view = avatarView ?: return
        if (avatarPath.isEmpty()) {
            view.setImageDrawable(null)
            return
        }
        runCatching {
            if (avatarPath.startsWith("data:image/")) return
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(avatarPath, bounds)
            var sample = 1
            val target = dp(OVERLAY_WIDTH_DP)
            while (bounds.outWidth / sample > target.coerceAtLeast(1) * 2 && sample < 16) {
                sample *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap: Bitmap? = BitmapFactory.decodeFile(avatarPath, options)
            if (bitmap != null) view.setImageBitmap(bitmap)
        }.onFailure { lastError = "loadAvatar: ${it.message}" }
    }

    private fun setOverlayVisible(visible: Boolean) {
        overlayVisible = visible
        ensureOverlay()
        val view = rootView ?: return
        view.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun removeOverlay() {
        val view = rootView ?: return
        runCatching { windowManager?.removeView(view) }
            .onFailure { lastError = "removeView: ${it.message}" }
        rootView = null
        rootLayout = null
        avatarView = null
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
