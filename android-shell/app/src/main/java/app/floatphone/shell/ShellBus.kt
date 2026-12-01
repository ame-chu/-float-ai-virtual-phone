package app.floatphone.shell

import android.webkit.WebView
import org.json.JSONObject

/**
 * 原生 → 网页的单向事件通道。
 *
 * 用 evaluateJavascript 派发 CustomEvent，网页侧监听 'shell-call-overlay'。
 *
 * 关键：不要手写字符串拼接。角色名里出现引号、反斜杠、换行时会把 JS 拼坏，
 * 而且这种错误只在特定角色名下复现，极难定位。这里用 JSONObject.quote 生成
 * 合法字面量，再交给页面 JSON.parse。
 */
object ShellBus {

    /** 当前 WebView 的弱引用：Activity 销毁后不阻止回收 */
    @Volatile
    private var webView: WebView? = null

    fun attach(view: WebView?) {
        webView = view
    }

    fun detach(view: WebView?) {
        if (webView === view) webView = null
    }

    /**
     * 派发一次浮窗事件。
     * @param action tick / reply / restore / hangup / needPermission / foregroundApp
     * @param payload 附加字段，会合并进 detail
     */
    fun dispatchOverlayEvent(action: String, payload: JSONObject = JSONObject()) {
        val view = webView ?: return
        dispatch(view, action, payload)
    }

    private fun dispatch(view: WebView, action: String, payload: JSONObject) {
        val detail = JSONObject(payload.toString()).put("action", action)
        // quote：把整个 JSON 串变成合法的 JS 字符串字面量（自动处理引号/反斜杠/换行）
        val literal = JSONObject.quote(detail.toString())
        val script = "window.dispatchEvent(new CustomEvent('shell-call-overlay'," +
            "{detail:JSON.parse($literal)}))"
        view.post {
            runCatching { view.evaluateJavascript(script, null) }
        }
    }
}
