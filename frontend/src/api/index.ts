// SPDX-License-Identifier: Apache-2.0
import axios from 'axios'
import type { AxiosInstance } from 'axios'

/** 服务端响应结构：{code,message,data}，HTTP 状态码 = code/100 */
export interface ApiResponse<T = any> {
  code: number
  message: string
  data: T
  /** 保存成功但需用户知晓的告警（如端口绑定冲突） */
  warning?: string
}

export const CODE_OK = 20000
export const CODE_INVALID = 40000
export const CODE_UNAUTHORIZED = 40100

export function getToken(): string | null {
  const m = document.cookie.match(/(?:^|;\s*)token=([^;]*)/)
  return m ? decodeURIComponent(m[1]) : null
}

export function setToken(token: string): void {
  document.cookie = `token=${encodeURIComponent(token)}; path=/`
}

export function clearToken(): void {
  document.cookie = 'token=; path=/; max-age=0'
}

const http: AxiosInstance = axios.create({
  baseURL: '',
  timeout: 15000
})

http.interceptors.response.use(
  (resp) => {
    const body = resp.data as ApiResponse
    if (body && body.code === CODE_UNAUTHORIZED) {
      clearToken()
      if (!location.hash.startsWith('#/login')) {
        location.hash = '#/login'
      }
    }
    return resp
  },
  (error) => {
    if (error.response && error.response.status === 401) {
      clearToken()
      if (!location.hash.startsWith('#/login')) {
        location.hash = '#/login'
      }
    }
    return Promise.reject(error)
  }
)

/** 活跃连接（连接查看器） */
export interface ConnectionInfo {
  clientKey: string
  userId: string
  lan: string
  type: string
  remoteIp: string
  port: number
  startTime: number
  readBytes: number
  writeBytes: number
}

/** 流量历史采样（每 10s 一条增量） */
export interface TrafficRow {
  time: number
  port: number
  readBytes: number
  wroteBytes: number
  channels: number
}

/** 配置快照 */
export interface Snapshot {
  id: number
  time: number
  note: string
}

/** HTTPS 证书记录 */
export interface CertItem {
  id: number
  domain: string
  domains: string
  type: string
  enabled: boolean
  time: number
}

export interface CertUploadPayload {
  type: string
  domain?: string
  certContent?: string
  keyContent?: string
  storeContent?: string
  password?: string
  alias?: string
}

/** 单端口 443 统一入口状态 */
export interface EntryStatus {
  httpPort: number
  httpsPort: number
  httpsBound: boolean
  domains: string[]
  certTotal: number
  certEnabled: number
  certLoaded: number
  webSslEnabled?: boolean
  webSslDomain?: string
}

/** ACME 自动证书状态 */
export interface AcmeStatus {
  email: string
  domains: string
  staging: boolean
  enabled: boolean
  issuing: boolean
  state: 'IDLE' | 'RUNNING' | 'OK' | 'ERROR'
  message: string
  lastIssueTime: number
  expiresAt: number
  certId: number
}

export interface AcmeConfigPayload {
  email: string
  domains: string
  staging: boolean
}

/** 控制台登录会话 */
export interface SessionInfo {
  token: string
  ip: string
  loginTime: number
  lastActive: number
}

/** IP 封禁记录 */
export interface IpBlockItem {
  ip: string
  note: string
  auto: boolean
}

/** 连接级审计记录 */
export interface AuditItem {
  time: number
  action: string
  actor: string
  sourceIp: string
  target: string
  detail: string
  result: 'accept' | 'deny'
}

/** 一键诊断结果项 */
export interface DiagnosticItem {
  level: string
  item: string
  message: string
}

/** 日志尾部结果 */
export interface LogTailResult {
  file: string
  lines: string[]
}

/** 全部接口 POST-only（服务端契约） */
export async function post<T = any>(url: string, body?: any): Promise<ApiResponse<T>> {
  const resp = await http.post<ApiResponse<T>>(url, body)
  return resp.data
}

export interface MappingDef {
  /** http 域名映射时为 null */
  inetPort: number | null
  lan: string
  name: string
  /** tcp / udp / http */
  type?: string
  /** 端口段结束端口（含），null 表示单端口 */
  portTo?: number | null
  /** 访问白名单，逗号分隔，支持 10.* 前缀通配；空=不限制 */
  allowIps?: string
  /** 启用状态 */
  enabled?: boolean
  /** http 类型映射的域名 */
  host?: string | null
  /** stcp 类型映射的访问密钥（其他类型不写盘） */
  secretKey?: string
  /** 后端健康状态（服务端动态字段，不写盘）：ok / fail / unknown / off */
  health?: string
  healthError?: string | null
  /** 单连接带宽限制 KB/s（上下行各限该值），0 或缺省不限速 */
  speedLimit?: number | null
  /** 每日流量上限 MB，0 或缺省不限；超限自动断开并拒绝新连接 */
  quotaDailyMb?: number | null
  /** 每月流量上限 MB，0 或缺省不限 */
  quotaMonthlyMb?: number | null
  /** 当前配额窗口用量（服务端动态字段） */
  quotaUsage?: { dayBytes: number; monthBytes: number; quotaDailyMb: number; quotaMonthlyMb: number } | null
}

export interface ClientDef {
  name: string
  clientKey: string
  proxyMappings: MappingDef[]
  /** 分组标签（管理台筛选/归类用） */
  tags?: string[]
  status?: number
  /** 客户端连接 IP（在线时动态字段） */
  clientIp?: string
  /** 客户端程序版本号（在线时动态字段，AUTH 上报） */
  clientVersion?: string
  /** 协商的协议版本（在线时动态字段） */
  protocolVersion?: number
  /** 上线时间毫秒时间戳（在线时动态字段） */
  onlineTime?: number
  /** 平滑 RTT（毫秒，未测得为 -1） */
  latency?: number
  /** 最近一次 RTT（毫秒，未测得为 -1） */
  lastRtt?: number
}

/** 内网探测结果 */
export interface LanProbeResult {
  lan: string
  ok: boolean
  costMs: number
  error: string
}

/** 服务端事件记录 */
export interface EventItem {
  time: number
  /** info / warn / error */
  level: string
  /** 客户端 / 穿透 / 安全 / 系统 */
  type: string
  clientKey: string
  message: string
}

/** 系统监控信息 */
export interface SystemInfo {
  version: string
  javaVersion: string
  osName: string
  uptimeMillis: number
  heapUsed: number
  heapMax: number
  threadCount: number
  clientsTotal: number
  clientsOnline: number
  mappingsTotal: number
  portsTotal: number
  portsBound: number
  readBytes: number
  wroteBytes: number
  activeChannels: number
}

export interface Metrics {
  port: number
  readBytes: number
  wroteBytes: number
  readMsgs: number
  wroteMsgs: number
  channels: number
  timestamp: number
}

/** 访问日志（连接关闭时落库，保留 30 天） */
export interface AccessLogItem {
  time: number
  clientKey: string
  port: number
  type: string
  host: string
  lan: string
  sourceIp: string
  readBytes: number
  wroteBytes: number
  /** 连接持续毫秒 */
  duration: number
}

export const api = {
  login: (username: string, password: string) => post<string>('/login', { username, password }),
  logout: () => post('/logout'),
  configDetail: () => post<ClientDef[]>('/config/detail'),
  configUpdate: (clients: ClientDef[]) => post('/config/update', JSON.stringify(clients)),
  metricsGet: () => post<Metrics[]>('/metrics/get'),
  metricsGetAndReset: () => post<Metrics[]>('/metrics/getandreset'),
  eventsList: (limit = 200) => post<EventItem[]>('/events/list', { limit }),
  eventsClear: () => post('/events/clear'),
  systemInfo: () => post<SystemInfo>('/system/info'),
  connectionsList: () => post<ConnectionInfo[]>('/connections/list'),
  connectionsKick: (clientKey: string, userId: string) =>
    post('/connections/kick', { clientKey, userId }),
  accessLogList: (limit = 200, clientKey?: string, port?: number | null) =>
    post<AccessLogItem[]>('/accesslog/list', { limit, clientKey: clientKey || null, port: port ?? null }),
  trafficHistory: (minutes: number, port?: number | null) =>
    post<TrafficRow[]>('/traffic/history', { minutes, port: port ?? null }),
  settingsGet: () => post<Record<string, string>>('/settings/get'),
  settingsUpdate: (key: string, value: string) => post('/settings/update', { key, value }),
  alarmTest: (url?: string) => post('/alarm/test', { url }),
  certsList: () => post<CertItem[]>('/certs/list'),
  certUpload: (payload: CertUploadPayload) => post('/certs/upload', payload),
  certDelete: (id: number) => post('/certs/delete', { id }),
  certToggle: (id: number, enabled: boolean) => post('/certs/toggle', { id, enabled }),
  entryStatus: () => post<EntryStatus>('/entry/status'),
  acmeStatus: () => post<AcmeStatus>('/acme/status'),
  acmeSave: (payload: AcmeConfigPayload) => post('/acme/save', payload),
  acmeIssue: () => post('/acme/issue', {}),
  rotateKey: (clientKey: string) => post<{ clientKey: string }>('/client/rotateKey', { clientKey }),
  probeLan: (clientKey: string) => post<LanProbeResult[]>('/probe/lan', { clientKey }),
  configSnapshots: () => post<Snapshot[]>('/config/snapshots'),
  configRollback: (id: number) => post('/config/rollback', { id }),
  configExport: () => post<string>('/config/export'),
  passwordChange: (oldPassword: string, newPassword: string) =>
    post('/password/change', { oldPassword, newPassword }),
  sessionsList: () => post<SessionInfo[]>('/sessions/list'),
  sessionsKick: (token: string) => post('/sessions/kick', { token }),
  ipblockList: () => post<IpBlockItem[]>('/ipblock/list'),
  ipblockAdd: (ip: string, note?: string) => post('/ipblock/add', { ip, note: note || '' }),
  ipblockRemove: (ip: string) => post('/ipblock/remove', { ip }),
  auditList: (limit = 100, action = '', result = '') =>
    post<AuditItem[]>('/audit/list', { limit, action, result }),
  diagnose: () => post<DiagnosticItem[]>('/diagnose'),
  logTail: (lines = 200, keyword = '', level = '') => post<LogTailResult>('/logs/tail', { lines, keyword, level })
}

export default http
