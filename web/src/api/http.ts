/**
 * 统一 HTTP 入口（V3-0 起步版，V3-1 起补引擎基址/超时/取消）。
 * 迁移约定：所有请求最终都走这里，便于引擎热切换时集中换 API 基址。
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

export async function getJson<T>(path: string, timeoutMs = 8000): Promise<T> {
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), timeoutMs)
  try {
    const resp = await fetch(path, { cache: 'no-store', signal: ctrl.signal })
    if (!resp.ok) {
      throw new HttpError(resp.status, `${path} → HTTP ${resp.status}`)
    }
    // 与老页面同口径：先取文本再 parse，避免对非 JSON（例如老引擎兜底返回的 HTML）静默吞错
    const text = await resp.text()
    try {
      return JSON.parse(text) as T
    } catch {
      throw new HttpError(resp.status, `${path} → 非 JSON 响应`)
    }
  } finally {
    clearTimeout(timer)
  }
}

export async function postJson<T>(path: string, body?: unknown, timeoutMs = 15000): Promise<T> {
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), timeoutMs)
  try {
    const init: RequestInit = { method: 'POST', signal: ctrl.signal }
    if (body !== undefined) {
      init.headers = { 'Content-Type': 'application/json' }
      init.body = JSON.stringify(body)
    }
    const resp = await fetch(path, init)
    const text = await resp.text()
    try {
      return JSON.parse(text) as T
    } catch {
      throw new HttpError(resp.status, `${path} → 非 JSON 响应`)
    }
  } finally {
    clearTimeout(timer)
  }
}