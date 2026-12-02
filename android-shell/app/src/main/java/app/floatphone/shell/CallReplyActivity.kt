package app.floatphone.shell

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

/**
 * 通话浮窗长按后弹出的快捷回复条。
 *
 * 为什么是 Activity 而不是「服务里再 addView 一个窗口」：
 * 早先那版是 TYPE_APPLICATION_OVERLAY 窗口 + FLAG_NOT_TOUCH_MODAL + ADJUST_RESIZE。
 * overlay 窗口不受 Activity 的软键盘编排管，键盘一弹系统就按 ADJUST_RESIZE 反复重算
 * 窗口尺寸，尺寸变化触发焦点变化，焦点变化又让键盘收起/重开——用户看到的就是
 * 「一点输入框，屏幕开始闪」。Activity 的窗口由系统原生处理软键盘，没有这个循环。
 *
 * 交互：
 *   - 点卡片外的暗色区域 → 关闭
 *   - 输入后点「发送」或按键盘上的发送键 → 交给网页（走排队补发通道），然后关闭
 *   - 返回键 → 关闭，不发任何东西
 */
class CallReplyActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_NAME = "name"
        const val EXTRA_META = "meta"
    }

    private lateinit var input: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 键盘弹出时压缩窗口高度，卡片随之上移；同时打开就唤起键盘
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE,
        )

        val callId = intent.getStringExtra(EXTRA_CALL_ID).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val meta = intent.getStringExtra(EXTRA_META).orEmpty()

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt().coerceAtLeast(1)
        fun rounded(color: Int, radiusPx: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(color)
        }

        // 外层暗色遮罩：点击即关闭
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x66000000.toInt())
            setOnClickListener { finish() }
        }

        // 底部圆角卡片
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = rounded(0xFF1F2024.toInt(), dp(22))
            // 吃掉卡片上的点击，否则会冒泡到 root 把窗口关掉
            setOnClickListener { /* no-op */ }
        }

        // 顶部一行提示：正在回复谁
        if (name.isNotEmpty()) {
            card.addView(TextView(this).apply {
                text = if (meta.isNotEmpty()) "回复 $name · $meta" else "回复 $name"
                setTextColor(0x8AFFFFFF.toInt())
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(4), 0, dp(4), dp(10))
            })
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }

        input = EditText(this).apply {
            hint = "说点什么…"
            setHintTextColor(0x59FFFFFF.toInt())
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
            background = rounded(0x1FFFFFFF, dp(18))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    send(callId)
                    true
                } else {
                    false
                }
            }
        }

        val sendButton = TextView(this).apply {
            text = "发送"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            background = rounded(0xFF30A46C.toInt(), dp(18))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            isClickable = true
            setOnClickListener { send(callId) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(10) }
        }

        row.addView(input)
        row.addView(sendButton)
        card.addView(row)

        root.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply { setMargins(dp(14), dp(14), dp(14), dp(14)) },
        )

        setContentView(root)

        // 进来就能直接打字：焦点给输入框，并主动唤起键盘
        input.post {
            input.requestFocus()
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    /**
     * 交给网页去发：网页侧把这条走正常的排队补发通道（忙时入队、回 IDLE 自动补发），
     * 原生这边不做任何通话状态判断。
     */
    private fun send(callId: String) {
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            ShellBus.dispatchOverlayEvent(
                "reply",
                JSONObject().put("text", text).put("callId", callId),
            )
        }
        input.setText("")
        finish()
    }
}
