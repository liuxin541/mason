/**
 * 统一 HTTP 入口（V3-1：补引擎基址 API_BASE、超时、文本优先解析）。
 *
 * 迁移约定：所有业务请求都走 apiUrl()，切引擎时只改一处 API_BASE，
 * 与旧页「fetch 劫持统一改写 URL」的语义等价。
 * 例外：引擎在线探测（engProbe）必须用 rawFetch 直接访问绝对地址，否则永远探到当前引擎。
 */

export class HttpError extends Error {
  constructor(
    public readonly status: number,
    message: string
  ) {
    super(message)
    this.name = 'HttpError'
  }
}

let apiBase = ''

export function getApiBase(): string {
  return apiBase
}

/** base === '' 表示同源（即提供本页面的服务） */
export function setApiBase(base: string): void {
  apiBase = (base || '').replace(/\/+$/, '')
}

export function apiUrl(path: string): string {
  if (/^https?:\/\//i.test(path)) return path
  return apiBase + path
}

export interface FetchTextOptions {
  method?: string
  headers?: Record<string, string>
  body?: string
  timeoutMs?: number
  cache?: RequestCache
}

export interface FetchTextResult {
  ok: boolean
  status: number
  text: string
}

/** 取文本（不 parse）：用于需要区分「非 JSON = 引擎不支持」的 /llm/* 探测 */
export async function fetchText(path: string, opts: FetchTextOptions = {}): Promise<FetchTextResult> {
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), opts.timeoutMs ?? 8000)
  try {
    const init: RequestInit = { method: opts.method || 'GET', signal: ctrl.signal }
    if (opts.cache) init.cache = opts.cache
    if (opts.headers) init.headers = opts.headers
    if (opts.body !== undefined) init.body = opts.body
    const resp = await fetch(apiUrl(path), init)
    const text = await resp.text()
    return { ok: resp.ok, status: resp.status, text }
  } finally {
    clearTimeout(timer)
  }
}

export async function getJson<T>(path: string, timeoutMs = 8000): Promise<T> {
  const r = await fetchText(path, { timeoutMs, cache: 'no-store' })
  if (!r.ok) {
    throw new HttpError(r.status, `${path} → HTTP ${r.status}`)
  }
  // 与老页面同口径：先取文本再 parse，避免对非 JSON（例如老引擎兜底返回的 HTML）静默吞错
  try {
    return JSON.parse(r.text) as T
  } catch {
    throw new HttpError(r.status, `${path} → 非 JSON 响应`)
  }
}

export async function postJson<T>(path: string, body?: unknown, timeoutMs = 15000): Promise<T> {
  const init: FetchTextOptions = { method: 'POST', timeoutMs }
  if (body !== undefined) {
    init.headers = { 'Content-Type': 'application/json' }
    init.body = JSON.stringify(body)
  }
  const r = await fetchText(path, init)
  try {
    return JSON.parse(r.text) as T
  } catch {
    throw new HttpError(r.status, `${path} → 非 JSON 响应`)
  }
}

/** POST application/x-www-form-urlencoded（旧页 /command 契约：cmd=xxx） */
export async function postForm<T>(path: string, form: Record<string, string>, timeoutMs = 8000): Promise<T> {
  const body = Object.keys(form)
    .map((k) => encodeURIComponent(k) + '=' + encodeURIComponent(form[k]))
    .join('&')
  const r = await fetchText(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body,
    timeoutMs
  })
  try {
    return JSON.parse(r.text) as T
  } catch {
    throw new HttpError(r.status, `${path} → 非 JSON 响应`)
  }
}

export interface RawProbeResult {
  ok: boolean
  /** 连接失败（超时/网络）时无 status */
  status?: number
  timedOut: boolean
  text: string
}

/** 绕过 API_BASE 的原始探测：只用于引擎列表在线探测 */
export async function rawFetch(url: string, timeoutMs = 3000): Promise<RawProbeResult> {
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), timeoutMs)
  try {
    const resp = await fetch(url, { cache: 'no-store', signal: ctrl.signal })
    const text = await resp.text()
    return { ok: resp.ok, status: resp.status, timedOut: false, text }
  } catch (e) {
    const timedOut = !!(e && (e as { name?: string }).name === 'AbortError')
    return { ok: false, timedOut, text: timedOut ? 'timeout' : 'network' }
  } finally {
    clearTimeout(timer)
  }
}