package app.floatphone.shell

import android.content.Context

/**
 * 原生浮窗语音的 STT 配置（存 SharedPreferences）。
 *
 * 为什么原生要自己存一份：网页那份配置在 IndexedDB 里，原生读不到；
 * 而「在真桌面说话」必须在原生侧完成录音与上传（App 退后台后 WebView 的
 * JS 会被冻结、麦克风也拿不到），所以只能让原生自己有一份。
 *
 * 首次双击浮窗时引导填写，之后一直复用。与网页里那份互不影响。
 */
object VoiceSttConfig {

    private const val PREFS = "float_shell_voice_stt"
    private const val KEY_BASE = "apiBase"
    private const val KEY_KEY = "apiKey"
    private const val KEY_MODEL = "modelName"
    private const val KEY_LANG = "language"

    const val DEFAULT_BASE = "https://api.siliconflow.cn/v1"
    const val DEFAULT_MODEL = "FunAudioLLM/SenseVoiceSmall"

    data class Config(val baseUrl: String, val apiKey: String, val model: String, val language: String)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun defaults(): MutableMap<String, String> = mutableMapOf(
        KEY_BASE to DEFAULT_BASE,
        KEY_KEY to "",
        KEY_MODEL to DEFAULT_MODEL,
        KEY_LANG to "zh",
    )

    fun load(context: Context): Config {
        val p = prefs(context)
        return Config(
            baseUrl = (p.getString(KEY_BASE, DEFAULT_BASE) ?: DEFAULT_BASE).trim().trimEnd('/'),
            apiKey = (p.getString(KEY_KEY, "") ?: "").trim(),
            model = (p.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL).trim(),
            language = (p.getString(KEY_LANG, "zh") ?: "zh").trim(),
        )
    }

    /** 填了 Key 才算配好；地址和模型有默认值 */
    fun isConfigured(context: Context): Boolean = load(context).apiKey.isNotEmpty()

    fun save(context: Context, config: Config) {
        prefs(context).edit()
            .putString(KEY_BASE, config.baseUrl.trim().trimEnd('/'))
            .putString(KEY_KEY, config.apiKey.trim())
            .putString(KEY_MODEL, config.model.trim())
            .putString(KEY_LANG, config.language.trim())
            .apply()
    }
}
