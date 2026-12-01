"use client";

import { useEffect } from "react";

/**
 * 常驻通话层的辅助接线（挂在桌面壳里，随桌面壳常驻）。
 *
 * 当前职责很小但必要：接住「点通话小窗要回全屏」的请求。
 * 通话小窗本身由通话屏 portal 到 document.body 渲染（坑 10），
 * 它被点击时只能通知到一个页面级事件；真正把聊天 App 重新打开、
 * 定位到那条会话，必须由常驻在桌面壳这一层的人来做。
 *
 * 注意：本组件【刻意不 import 三个通话屏】。通话屏仍然由聊天室按原有 5 个 state
 * 渲染（行为与之前完全一致），把通话屏拉进来会在桌面壳的模块图里多引一层，
 * 无谓增大 TDZ（坑 6）与首屏负担。
 */
export function CallLayer({ onOpenChat }: { onOpenChat?: (sessionId: string) => void }) {
    useEffect(() => {
        if (!onOpenChat) return;
        const handler = (event: Event) => {
            const sessionId = (event as CustomEvent<{ sessionId?: string }>).detail?.sessionId;
            if (sessionId) onOpenChat(sessionId);
        };
        window.addEventListener("phone-open-chat", handler);
        return () => window.removeEventListener("phone-open-chat", handler);
    }, [onOpenChat]);

    return null;
}
