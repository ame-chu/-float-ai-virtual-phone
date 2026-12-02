package app.floatphone.shell

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 系统浮窗的语音回复面板（真桌面可用）。
 *
 * 为什么需要它：网页插件跑在 WebView 里，App 退到后台后 JS 被系统冻结、
 * getUserMedia 也拿不到麦克风，所以「在桌面对手机说话」只能走原生。
 * 这里用 MediaRecorder 录 m4a → OkHttp 直传 OpenAI 兼容的 /audio/transcriptions
 * → 拿到文字后经 ShellBus 派发 reply 事件交给网页（网页侧走正常的排队补发通道）。
 *
 * 交互：
 *   - 按住中间麦克风说话，松手上传并转写
 *   - 点卡片外暗色区域 → 关闭，不发任何东西
 *   - 右上角齿轮 → 改 STT 配置（首次使用会自动展开）
 *
 * 配置存在 VoiceSttConfig（SharedPreferences），与网页那份互不影响。
 */
class VoiceReplyActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_NAME = "name"
        /** 低于这个时长视为误触 */
        private const val MIN_RECORDING_MS = 400L
        private const val UPLOAD_TIMEOUT_SEC = 30L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(UPLOAD_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(UPLOAD_TIMEOUT_SEC, TimeUnit.SECONDS)
        .build()

    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var recordStartAt = 0L
    private var uploading = false

    private lateinit var callId: String
    private lateinit var characterName: String

    private lateinit var statusView: TextView
    private lateinit var micButton: TextView
    private lateinit var configPanel: LinearLayout

    private val density by lazy { resources.displayMetrics.density }
    private fun dp(value: Int): Int = (value * density).toInt().coerceAtLeast(1)
    private fun rounded(color: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx.toFloat()
        setColor(color)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        callId = intent.getStringExtra(EXTRA_CALL_ID).orEmpty()
        characterName = intent.getStringExtra(EXTRA_NAME).orEmpty()

        val root = FrameLayout(this).apply {
            setBackgroundColor(0x66000000.toInt())
            setOnClickListener { finish() }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(18))
            background = rounded(0xFF1F2024.toInt(), dp(22))
            setOnClickListener { /* 吃掉点击，避免冒泡关闭 */ }
        }

        // 顶部一行：谁的电话 + 配置入口
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = if (characterName.isNotEmpty()) "对 $characterName 说话" else "语音回复"
            setTextColor(0x8AFFFFFF.toInt())
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val gear = TextView(this).apply {
            text = "⚙"
            setTextColor(0x8AFFFFFF.toInt())
            textSize = 16f
            setPadding(dp(8), dp(2), dp(2), dp(6))
            isClickable = true
            setOnClickListener { toggleConfigPanel() }
        }
        header.addView(title)
        header.addView(gear)
        card.addView(header)

        // 状态行
        statusView = TextView(this).apply {
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            text = "按住下方麦克风说话"
        }
        card.addView(statusView)

        // 麦克风大按钮
        micButton = TextView(this).apply {
            text = "🎤"
            textSize = 30f
            gravity = Gravity.CENTER
            background = rounded(0xFF30A46C.toInt(), dp(38))
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
            isClickable = true
            setOnTouchListener { view, event -> handleMicTouch(view, event) }
        }
        card.addView(micButton)

        // 配置面板（默认隐藏）
        configPanel = buildConfigPanel()
        configPanel.visibility = View.GONE
        card.addView(configPanel)

        root.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply { setMargins(dp(14), dp(14), dp(14), dp(14)) },
        )
        setContentView(root)

        // 没配好就直接展开配置，省得用户点半天找不到
        if (!VoiceSttConfig.isConfigured(this)) {
            configPanel.visibility = View.VISIBLE
            statusView.text = "首次使用：先填 API Key"
        }
    }

    /** 配置面板：地址 / Key / 模型 / 语言 */
    private fun buildConfigPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }

        fun label(text: String): TextView = TextView(this).apply {
            this.text = text
            setTextColor(0x8AFFFFFF.toInt())
            textSize = 11f
            setPadding(dp(2), dp(8), dp(2), dp(3))
        }

        fun field(hint: String, value: String, inputType2: Int = InputType.TYPE_CLASS_TEXT): EditText =
            EditText(this).apply {
                this.hint = hint
                setText(value)
                setHintTextColor(0x59FFFFFF.toInt())
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 13f
                inputType = inputType2
                background = rounded(0x1FFFFFFF, dp(14))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                maxLines = 1
            }

        val current = VoiceSttConfig.load(this)
        val baseField = field(VoiceSttConfig.DEFAULT_BASE, current.baseUrl)
        val keyField = field("sk-…", current.apiKey)
        val modelField = field(VoiceSttConfig.DEFAULT_MODEL, current.model)
        val langField = field("zh / auto / en", current.language)

        panel.addView(label("Base URL（OpenAI 兼容）"))
        panel.addView(baseField)
        panel.addView(label("API Key"))
        panel.addView(keyField)
        panel.addView(label("识别模型"))
        panel.addView(modelField)
        panel.addView(label("语言（中文 zh / 自动 auto）"))
        panel.addView(langField)

        val saveBtn = TextView(this).apply {
            text = "保存"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            background = rounded(0xFF2563EB.toInt(), dp(16))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) }
            isClickable = true
            setOnClickListener {
                VoiceSttConfig.save(
                    this@VoiceReplyActivity,
                    VoiceSttConfig.Config(
                        baseUrl = baseField.text.toString().ifBlank { VoiceSttConfig.DEFAULT_BASE },
                        apiKey = keyField.text.toString(),
                        model = modelField.text.toString().ifBlank { VoiceSttConfig.DEFAULT_MODEL },
                        language = langField.text.toString().ifBlank { "zh" },
                    ),
                )
                if (VoiceSttConfig.isConfigured(this@VoiceReplyActivity)) {
                    configPanel.visibility = View.GONE
                    statusView.text = "按住下方麦克风说话"
                } else {
                    statusView.text = "API Key 不能为空"
                }
            }
        }
        panel.addView(saveBtn)

        // 面板本身要能滚动，否则小屏 + 键盘会把保存按钮顶出屏幕
        val scroller = ScrollView(this).apply {
            addView(panel)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        wrapper.addView(scroller)
        // 返回 wrapper，但内容仍在 panel 上，便于 toggle
        wrapper.tag = panel
        return wrapper
    }

    private fun toggleConfigPanel() {
        configPanel.visibility = if (configPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    // ── 按住录音 ────────────────────────────────────────

    private fun handleMicTouch(view: View, event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                if (uploading) return true
                if (!VoiceSttConfig.isConfigured(this)) {
                    configPanel.visibility = View.VISIBLE
                    statusView.text = "先填 API Key"
                    return true
                }
                startRecording()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (recorder != null) stopRecordingAndUpload()
                return true
            }
        }
        return false
    }

    private fun startRecording() {
        val file = File(cacheDir, "voice_reply_${System.currentTimeMillis()}.m4a")
        val mr = try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
        } catch (e: Throwable) {
            statusView.text = "录音器初始化失败：${e.javaClass.simpleName}"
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
            statusView.text = "录音启动失败：${err?.javaClass?.simpleName ?: "未知"} ${err?.message ?: ""}".trim()
            return
        }

        recorder = mr
        recordingFile = file
        recordStartAt = System.currentTimeMillis()
        micButton.background = rounded(0xFFDC2626.toInt(), dp(38))
        statusView.text = "正在录音…松手完成"
    }

    private fun stopRecordingAndUpload() {
        val mr = recorder ?: return
        recorder = null
        val heldMs = System.currentTimeMillis() - recordStartAt

        val stopped = runCatching { mr.stop() }
        runCatching { mr.release() }
        micButton.background = rounded(0xFF30A46C.toInt(), dp(38))

        if (stopped.isFailure) {
            statusView.text = "录音失败，请重试"
            recordingFile?.delete()
            recordingFile = null
            return
        }

        if (heldMs < MIN_RECORDING_MS) {
            statusView.text = "说话时间太短"
            recordingFile?.delete()
            recordingFile = null
            return
        }

        val file = recordingFile
        recordingFile = null
        if (file == null || !file.exists() || file.length() <= 0) {
            statusView.text = "没有录到声音"
            return
        }

        uploading = true
        statusView.text = "正在转写…"
        Thread {
            val result = uploadForText(file)
            file.delete()
            handler.post {
                uploading = false
                result.onSuccess { text ->
                    statusView.text = "已发送"
                    ShellBus.dispatchOverlayEvent(
                        "reply",
                        JSONObject().put("text", text).put("callId", callId),
                    )
                    handler.postDelayed({ runCatching { finish() } }, 400)
                }.onFailure { err ->
                    statusView.text = "转写失败：${err.message ?: "未知错误"}"
                }
            }
        }.start()
    }

    /** 上传到 OpenAI 兼容 /audio/transcriptions，返回识别文本 */
    private fun uploadForText(file: File): Result<String> = runCatching {
        val config = VoiceSttConfig.load(this@VoiceReplyActivity)
        val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", config.model)
            .addFormDataPart(
                "file",
                "speech.m4a",
                file.asRequestBody("audio/m4a".toMediaType()),
            )
        if (config.language.isNotEmpty() && !config.language.equals("auto", true)) {
            bodyBuilder.addFormDataPart("language", config.language)
        }

        val request = Request.Builder()
            .url("${config.baseUrl}/audio/transcriptions")
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(bodyBuilder.build())
            .build()

        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${raw.take(160)}")
            }
            val json = runCatching { JSONObject(raw) }.getOrNull()
            val text = (json?.optString("text").orEmpty()).ifEmpty { raw }.trim()
            if (text.isEmpty() || text.startsWith("{")) {
                throw IllegalStateException("未识别到内容")
            }
            text
        }
    }

    override fun onPause() {
        super.onPause()
        // 录音中被打断：立刻停掉并丢弃，避免麦克风一直占着
        recorder?.let { mr ->
            runCatching { mr.stop() }
            runCatching { mr.release() }
            recorder = null
            recordingFile?.delete()
            recordingFile = null
            micButton.background = rounded(0xFF30A46C.toInt(), dp(38))
        }
    }
}
