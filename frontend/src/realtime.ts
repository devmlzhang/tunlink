// SPDX-License-Identifier: Apache-2.0
/**
 * 控制台实时推送（/ws/realtime）：单例 WebSocket，自动重连（指数退避，30s 封顶）。
 *
 * 服务端消息格式：
 * - {type:'snapshot', time, data:{clients, connections}}  每 5 秒快照
 * - {type:'event', data:{time, level, type, clientKey, message}}  实时事件
 *
 * 各页面通过 onRealtime 订阅；WS 未连接时页面自行回退到 REST 轮询。
 */
type RealtimeMessage = { type: string; time?: number; data?: any }
type RealtimeHandler = (msg: RealtimeMessage) => void

const handlers = new Set<RealtimeHandler>()
let ws: WebSocket | null = null
let retryTimer: number | undefined
let retryDelay = 2000

function wsUrl(): string {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:'
  return `${proto}//${location.host}/ws/realtime`
}

function connect() {
  try {
    ws = new WebSocket(wsUrl())
  } catch {
    scheduleReconnect()
    return
  }
  ws.onopen = () => {
    retryDelay = 2000
  }
  ws.onmessage = (e) => {
    try {
      const msg = JSON.parse(e.data) as RealtimeMessage
      handlers.forEach((h) => h(msg))
    } catch {
      // 非 JSON 帧忽略
    }
  }
  ws.onclose = () => {
    ws = null
    scheduleReconnect()
  }
  ws.onerror = () => {
    ws?.close()
  }
}

function scheduleReconnect() {
  if (retryTimer !== undefined) return
  retryTimer = window.setTimeout(() => {
    retryTimer = undefined
    connect()
  }, retryDelay)
  retryDelay = Math.min(retryDelay * 2, 30000)
}

/** 订阅实时消息，返回取消订阅函数；首次调用时建立连接 */
export function onRealtime(handler: RealtimeHandler): () => void {
  handlers.add(handler)
  if (!ws && retryTimer === undefined) {
    connect()
  }
  return () => handlers.delete(handler)
}

/** WebSocket 是否处于连接状态（页面据此决定是否回退 REST 轮询） */
export function realtimeConnected(): boolean {
  return !!ws && ws.readyState === WebSocket.OPEN
}
