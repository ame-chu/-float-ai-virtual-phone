// lib/shell-call-overlay.ts
//
// 网页 ↔ 原生系统浮窗的桥（docs/call-feature-porting-guide.md §三、§四）
//
// 三层职责：
//   1. 特性检测：在浏览器里 window.AndroidShell 不存在，全部调用静默降级；
//   2. 网页 → 原生：start / update / show / hide / stop / 权限查询；
//   3. 原生 → 网页：监听 'shell-call-overlay' 事件（tick / reply / restore / hangup / needPermission）。
//
// 关键背景（坑 19 的推论）：网页里的悬浮元素永远出不了浏览器窗口，
// 所以「切到微信还能看见浮窗」只有原生一条路。本文件就是那条路的网页端接口。

export type ShellOverlayAction =
    | "tick"
    | "reply"
    | "restore"
    | "hangup"
    | "needPermission"
    | "foregroundApp"
    /** App 回到前台（由 MainActivity.onStart 主动派发，比 visibilitychange 可靠） */
    | "hostForeground";

export type ShellOverlayEvent = {
    action: ShellOverlayAction;
    /** tick：原生按墙钟推算的已通话秒数（坑 14，只前进不后退） */
    seconds?: number;
    callId?: string;
    /** reply：用户在原生回复条里打的字 */
    text?: string;
    /** foregroundApp：无障碍感知到的前台包名 */
    package?: string;
};

type AndroidShellBridge = {
    startCallOverlay?: (name: string, avatar: string, meta: string, callId: string, elapsed: number) => boolean;
    updateCallOverlay?: (name: string, avatar: string, meta: string, callId: string, elapsed: number) => void;
    showCallOverlay?: () => void;
    hideCallOverlay?: () => void;
    stopCallOverlay?: () => void;
    canDrawOverlay?: () => boolean;
    requestOverlayPermission?: () => void;
    getOverlayDebugInfo?: () => string;
};

export type ShellOverlayDebugInfo = {
    canDraw?: boolean;
    running?: boolean;
    hasInstance?: boolean;
    windowAdded?: boolean;
    visible?: boolean;
    lastError?: string;
};

export const SHELL_OVERLAY_EVENT = "shell-call-overlay";

function bridge(): AndroidShellBridge | null {
    if (typeof window === "undefined") return null;
    const shell = (window as unknown as { AndroidShell?: AndroidShellBridge }).AndroidShell;
    return shell ?? null;
}

/** 是否运行在原生壳里（浏览器里 false，所有浮窗能力都不可用） */
export function hasShellOverlay(): boolean {
    const shell = bridge();
    return Boolean(shell && typeof shell.startCallOverlay === "function");
}

/** 浮窗权限是否已授予。没开过或不是壳环境都返回 false */
export function canDrawShellOverlay(): boolean {
    try {
        return bridge()?.canDrawOverlay?.() === true;
    } catch {
        return false;
    }
}

/** 跳系统设置让用户手动开浮窗权限（特殊权限，代码无法代劳，坑 18） */
export function requestShellOverlayPermission(): void {
    try {
        bridge()?.requestOverlayPermission?.();
    } catch {
        /* 壳不认这个调用不是用户的错，静默即可 */
    }
}

/**
 * 通话一通就在前台调用它（坑 2：Android 12+ 禁止后台启动前台服务）。
 * 头像以 data URL 传入即可：原生会先落成 cacheDir 文件、只把路径塞进 Intent（坑 1）。
 * 返回 false 表示权限没开或调用失败，调用方应引导用户授权。
 */
export function startShellOverlay(input: {
    name: string;
    avatar?: string | null;
    meta: string;
    callId: string;
    elapsedSeconds: number;
}): boolean {
    const shell = bridge();
    if (!shell?.startCallOverlay) return false;
    try {
        return shell.startCallOverlay(
            input.name,
            input.avatar ?? "",
            input.meta,
            input.callId,
            Math.max(0, Math.floor(input.elapsedSeconds)),
        ) === true;
    } catch {
        return false;
    }
}

export function updateShellOverlay(input: {
    name: string;
    avatar?: string | null;
    meta: string;
    callId: string;
    elapsedSeconds: number;
}): void {
    try {
        bridge()?.updateCallOverlay?.(
            input.name,
            input.avatar ?? "",
            input.meta,
            input.callId,
            Math.max(0, Math.floor(input.elapsedSeconds)),
        );
    } catch {
        /* 忽略 */
    }
}

export function showShellOverlay(): void {
    try {
        bridge()?.showCallOverlay?.();
    } catch { /* 忽略 */ }
}

export function hideShellOverlay(): void {
    try {
        bridge()?.hideCallOverlay?.();
    } catch { /* 忽略 */ }
}

export function stopShellOverlay(): void {
    try {
        bridge()?.stopCallOverlay?.();
    } catch { /* 忽略 */ }
}

/**
 * 排障面板（坑 5）。五项状态里任何一项为假，就对应浮窗链路断在哪一环：
 *   canDraw=false      → 权限没开（去系统设置）
 *   running=false      → 服务没起来（多半是后台启动被拒，检查是否在通话一开始就 start）
 *   hasInstance=false  → 服务没收到 START 指令
 *   windowAdded=false  → addView 失败（看 lastError）
 *   visible=false      → 窗口建好了但藏着（时机问题）
 */
export function getShellOverlayDebugInfo(): ShellOverlayDebugInfo | null {
    try {
        const raw = bridge()?.getOverlayDebugInfo?.();
        if (!raw) return null;
        return JSON.parse(raw) as ShellOverlayDebugInfo;
    } catch {
        return null;
    }
}

/** 订阅原生派发的浮窗事件；返回取消订阅函数 */
export function subscribeShellOverlayEvents(handler: (event: ShellOverlayEvent) => void): () => void {
    if (typeof window === "undefined") return () => {};
    const listener = (event: Event) => {
        const detail = (event as CustomEvent<ShellOverlayEvent>).detail;
        if (detail && detail.action) handler(detail);
    };
    window.addEventListener(SHELL_OVERLAY_EVENT, listener);
    return () => window.removeEventListener(SHELL_OVERLAY_EVENT, listener);
}
