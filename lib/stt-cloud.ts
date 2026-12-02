// lib/stt-cloud.ts — 云端语音识别（按住说话）
//
// 非 iOS 设备的通话不再依赖浏览器 Web Speech API（国内安卓基本不可用，且持续
// 开麦会把整页音频会话钉在通话模式）。改为微信式按住说话：按住用 MediaRecorder
// 录一段音，松手后发给 OpenAI 兼容的 /audio/transcriptions 转文字。麦克风只在
// 按住的几秒内打开，松手立刻释放，不再有音频会话残留问题。
// iOS 保持原有 Web Speech 免提方案（见 tts-service.ts 的会话说明）。

import { loadBindingConfig, loadVoiceConfigs, resolveBinding } from "./settings-storage";
import type { VoiceApiConfig } from "./settings-types";

export type CloudSttConfig = {
    baseUrl: string;
    apiKey: string;
    model: string;
};

const DEFAULT_STT_MODEL = "whisper-1";
const TRANSCRIBE_TIMEOUT_MS = 60_000;
// 录音兜底上限：忘记松手/指针事件丢失时自动停，避免无限占用麦克风
const MAX_RECORDING_MS = 60_000;

function toCloudSttConfig(config: VoiceApiConfig | undefined | null): CloudSttConfig | null {
    if (!config || config.provider !== "OpenAI") return null;
    if (!config.apiKey?.trim()) return null;
    if (config.enableSTT === false) return null;
    return {
        baseUrl: (config.baseUrl || "https://api.openai.com/v1").trim().replace(/\/+$/, ""),
        apiKey: config.apiKey.trim(),
        model: config.sttModel?.trim() || DEFAULT_STT_MODEL,
    };
}

/**
 * 解析可用的云端识别配置：优先角色绑定的语音配置（须为 OpenAI 兼容且启用 STT），
 * 否则取第一个满足条件的语音配置。没有则返回 null（通话回落到旧输入方式）。
 */
export function resolveCloudSttConfig(characterId?: string): CloudSttConfig | null {
    const configs = loadVoiceConfigs();
    if (characterId) {
        const bindings = loadBindingConfig();
        const slot = resolveBinding(bindings, characterId, "chat");
        const bound = configs.find(c => c.id === slot.voiceConfigId);
        const fromBound = toCloudSttConfig(bound);
        if (fromBound) return fromBound;
    }
    for (const config of configs) {
        const cloud = toCloudSttConfig(config);
        if (cloud) return cloud;
    }
    return null;
}

export function isCallRecordingSupported(): boolean {
    return typeof navigator !== "undefined"
        && !!navigator.mediaDevices?.getUserMedia
        && typeof MediaRecorder !== "undefined";
}

export type ActiveCallRecording = {
    /** 松手：停止录音并返回音频（没录到内容返回 null）。 */
    stop: () => Promise<Blob | null>;
    /** 取消：丢弃已录内容，立即释放麦克风。 */
    cancel: () => void;
};

// ── 麦克风请求：壳内必须重试 ──────────────────────────
//
// 安卓壳（FloatShell）里第一次 getUserMedia 一定会被拒，但这不代表系统拒绝了用户：
// android-shell/MainActivity.kt 的 onPermissionRequest 是【先 deny 本次请求，再去弹
// 系统权限窗】——因为 WebView 的 PermissionRequest 只有几秒寿命，等用户在系统弹窗上
// 点完「允许」再 grant 早就失效了。壳的设计是：deny → 弹窗 → 用户允许 →
// 【页面自己再请求一次】→ 这次权限已就绪，走「缺失为空 → 立即 grant」的零延迟分支。
//
// 但页面侧以前只请求一次就判死，于是必现「弹窗弹了、也点了允许、还是提示不行」。
// 这里补上重试：只在壳环境、且错误是 NotAllowedError 时重试，给用户留足点按时间。

/** 壳环境的判定与壳自身的 UA 标记一致（MainActivity 会追加 FloatShell/<版本>）。 */
function isFloatShellEnvironment(): boolean {
    return typeof navigator !== "undefined" && navigator.userAgent.includes("FloatShell/");
}

/** 壳内重试间隔：累计约 15 秒，覆盖「用户在系统弹窗上思考一下」的耗时。 */
const SHELL_MIC_RETRY_DELAYS_MS = [1200, 2000, 3000, 4000, 5000];

function sleep(ms: number): Promise<void> {
    return new Promise(resolve => window.setTimeout(resolve, ms));
}

function microphoneErrorName(err: unknown): string {
    if (err instanceof DOMException) return err.name;
    if (err instanceof Error) return err.name || err.message;
    return String(err);
}

function describeMicrophoneError(name: string): string {
    if (name === "NotAllowedError") return "系统或页面拒绝了录音权限";
    if (name === "NotFoundError" || name === "DevicesNotFoundError") return "没有找到可用的麦克风";
    if (name === "NotReadableError" || name === "TrackStartError") return "麦克风正被其他应用占用";
    if (name === "SecurityError") return "当前页面不是安全上下文（需 https 或 localhost）";
    if (name === "AbortError") return "录音被系统中断";
    if (name === "OverconstrainedError") return "当前麦克风不满足录音参数";
    return "未知原因";
}

/**
 * 请求麦克风；壳内遇到 NotAllowedError 会按间隔重试。
 * 失败时抛出带原始错误名的中文错误（按住说话那行小字会直接显示）。
 */
async function requestAudioStream(): Promise<MediaStream> {
    const maxAttempts = isFloatShellEnvironment() ? SHELL_MIC_RETRY_DELAYS_MS.length + 1 : 1;
    let lastError: unknown = null;

    for (let attempt = 0; attempt < maxAttempts; attempt += 1) {
        if (attempt > 0) await sleep(SHELL_MIC_RETRY_DELAYS_MS[attempt - 1]);
        try {
            return await navigator.mediaDevices.getUserMedia({ audio: true });
        } catch (err) {
            lastError = err;
            // 只有「被拒绝」才有意义重试：壳的首次 deny 就是这一种。
            // 找不到设备、被占用、非安全上下文等重试也不会好，立刻失败更快。
            if (microphoneErrorName(err) !== "NotAllowedError") break;
        }
    }

    const name = microphoneErrorName(lastError);
    throw new Error(`麦克风不可用：${name}（${describeMicrophoneError(name)}）`);
}

/** 按下开始录音。resolve 时麦克风已经在录；权限被拒等失败会 reject。 */
export async function startCallRecording(): Promise<ActiveCallRecording> {
    if (!isCallRecordingSupported()) throw new Error("当前环境不支持录音");

    const stream = await requestAudioStream();

    // 优先 opus：体积小、转写接口普遍支持
    const mime = ["audio/webm;codecs=opus", "audio/webm", "audio/mp4"]
        .find(m => { try { return MediaRecorder.isTypeSupported(m); } catch { return false; } });
    const recorder = mime
        ? new MediaRecorder(stream, { mimeType: mime, audioBitsPerSecond: 32_000 })
        : new MediaRecorder(stream);

    const chunks: Blob[] = [];
    let finished = false;
    let cancelled = false;
    let resolveStop: ((blob: Blob | null) => void) | null = null;

    const releaseMic = () => {
        try { stream.getTracks().forEach(track => track.stop()); } catch { /* ignore */ }
    };

    recorder.ondataavailable = event => {
        if (event.data && event.data.size) chunks.push(event.data);
    };
    recorder.onstop = () => {
        if (finished) return;
        finished = true;
        window.clearTimeout(maxTimer);
        releaseMic();
        if (cancelled) { resolveStop?.(null); return; }
        const blob = new Blob(chunks, { type: recorder.mimeType || "audio/webm" });
        resolveStop?.(blob.size > 0 ? blob : null);
    };
    recorder.onerror = () => {
        if (finished) return;
        finished = true;
        window.clearTimeout(maxTimer);
        releaseMic();
        resolveStop?.(null);
    };

    const maxTimer = window.setTimeout(() => {
        try { recorder.stop(); } catch { /* ignore */ }
    }, MAX_RECORDING_MS);

    recorder.start();

    return {
        stop: () => new Promise<Blob | null>(resolve => {
            resolveStop = resolve;
            if (finished) { resolve(null); return; }
            try { recorder.stop(); } catch { recorder.onstop?.(new Event("stop") as never); }
        }),
        cancel: () => {
            cancelled = true;
            if (finished) return;
            try { recorder.stop(); } catch {
                finished = true;
                window.clearTimeout(maxTimer);
                releaseMic();
            }
        },
    };
}

/** 调 OpenAI 兼容 /audio/transcriptions 把录音转文字。 */
export async function transcribeAudioBlob(blob: Blob, config: CloudSttConfig): Promise<string> {
    const type = (blob.type || "").toLowerCase();
    const ext = type.includes("mp4") ? "mp4"
        : type.includes("ogg") ? "ogg"
        : type.includes("wav") ? "wav"
        : "webm";
    const form = new FormData();
    form.set("model", config.model);
    form.set("file", blob, `speech.${ext}`);

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), TRANSCRIBE_TIMEOUT_MS);
    try {
        const res = await fetch(`${config.baseUrl}/audio/transcriptions`, {
            method: "POST",
            headers: { Authorization: `Bearer ${config.apiKey}` },
            body: form,
            signal: controller.signal,
        });
        if (!res.ok) {
            const text = await res.text().catch(() => "");
            throw new Error(`语音识别 API 错误 ${res.status}: ${text.slice(0, 200)}`);
        }
        const contentType = (res.headers.get("content-type") || "").toLowerCase();
        if (contentType.includes("json")) {
            const data = await res.json() as { text?: unknown };
            return typeof data.text === "string" ? data.text.trim() : "";
        }
        // response_format=text 风格的中转直接回纯文本
        return (await res.text()).trim();
    } catch (e) {
        if (e instanceof DOMException && e.name === "AbortError") {
            throw new Error(`语音识别超时（超过 ${Math.round(TRANSCRIBE_TIMEOUT_MS / 1000)} 秒无响应）`);
        }
        throw e;
    } finally {
        clearTimeout(timer);
    }
}
