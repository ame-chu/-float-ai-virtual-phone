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
// 转写超时：正常的 /audio/transcriptions 几秒就回，60 秒的等待只会让用户
// 长时间停在「识别中」却看不到任何反馈。压到 20 秒，失败即刻可见并带诊断信息。
const TRANSCRIBE_TIMEOUT_MS = 20_000;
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

/** 按下开始录音。resolve 时麦克风已经在录；权限被拒等失败会 reject。 */
export async function startCallRecording(): Promise<ActiveCallRecording> {
    if (!isCallRecordingSupported()) throw new Error("当前环境不支持录音");

    const stream = await navigator.mediaDevices.getUserMedia({ audio: true }).catch((error: unknown) => {
        // 保留真实错误名：NotAllowedError=系统/WebView 层未放行，NotReadableError=取不到
        // 音频流（设备被占用），NotFoundError=无可用设备。压成一句话会让这类问题无从定位。
        const name = error instanceof Error && error.name ? error.name : "UnknownError";
        throw new Error(`麦克风权限被拒绝或不可用（${name}）`);
    });

    // mime 顺序：把 audio/mp4（实际产出 m4a/AAC）提到最前。
    // 原先 webm 优先，体积确实更小，但 webm 是容器格式，不少 OpenAI 兼容的
    // ASR 服务（SiliconFlow SenseVoice 等）对它解析不了——请求发出去后迟迟
    // 不返回，前端表现为「一直解析中」，最后撞 60 秒超时。m4a 的兼容性最好。
    // 逐个回退到 webm，再回退到浏览器默认。
    const mime = ["audio/mp4", "audio/webm;codecs=opus", "audio/webm"]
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
    // 扩展名要与真实容器一致：m4a/mp4 的 ACC 音频在多数 ASR 服务上兼容性最好，
    // webm(opus) 是容器格式，部分服务解析不了会一直不返回。
    const ext = type.includes("mp4") ? "m4a"
        : type.includes("ogg") ? "ogg"
        : type.includes("wav") ? "wav"
        : type.includes("aac") ? "aac"
        : type.includes("webm") ? "webm"
        : "webm";
    const form = new FormData();
    form.set("model", config.model);
    form.set("file", blob, `speech.${ext}`);

    // 诊断信息：失败时把"实际发出去的是什么"一并带出来。
    // 音频格式不兼容时服务端常常既不返回 4xx 也迟迟不回 body，前端只能看到
    // 「一直识别中」，把 mime / 体积 / 扩展名打出来才能判断是不是格式问题。
    const diag = `格式=${type || "空"} 扩展名=${ext} 体积=${Math.round(blob.size / 1024)}KB 模型=${config.model}`;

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
            throw new Error(`语音识别 API 错误 ${res.status}: ${text.slice(0, 300)}（${diag}）`);
        }
        const contentType = (res.headers.get("content-type") || "").toLowerCase();
        if (contentType.includes("json")) {
            const data = await res.json() as { text?: unknown; error?: unknown };
            // 有的兼容实现用 200 + {error:...} 表示失败，这里不能当成功
            if (data.error) {
                throw new Error(`语音识别失败：${String(data.error).slice(0, 300)}（${diag}）`);
            }
            const text = typeof data.text === "string" ? data.text.trim() : "";
            if (!text) throw new Error(`未识别到内容，服务端返回：${JSON.stringify(data).slice(0, 300)}（${diag}）`);
            return text;
        }
        // response_format=text 风格的中转直接回纯文本
        const plain = (await res.text()).trim();
        if (!plain) throw new Error(`服务端返回了空内容（${diag}）`);
        return plain;
    } catch (e) {
        if (e instanceof DOMException && e.name === "AbortError") {
            throw new Error(`语音识别超时（超过 ${Math.round(TRANSCRIBE_TIMEOUT_MS / 1000)} 秒无响应）（${diag}）`);
        }
        if (e instanceof Error) throw new Error(`${e.message}`);
        throw new Error(`语音识别失败：${String(e)}（${diag}）`);
    } finally {
        clearTimeout(timer);
    }
}
