/**
 * 双端配对：token 的保存与读取。
 *
 * 设计要点：
 *  - 配对码由 PC 端的 `pa serve` 打印（它是可信设备），手机只在网页里输入码 → 换 token。
 *  - token 存 localStorage：PWA 关掉再打开不用重配。
 *  - 401 时由 api 层调用 clearToken()，界面回落到配对屏；不做静默重试（会无限循环）。
 */

const TOKEN_KEY = 'pa.token'
const EXPIRES_KEY = 'pa.token.expiresAt'

export interface StoredToken {
  token: string
  /** 毫秒时间戳；缺省视为不过期（老版本写入的数据）。 */
  expiresAt?: number
}

function safeLocalStorage(): Storage | null {
  try {
    if (typeof localStorage === 'undefined') return null
    return localStorage
  } catch {
    // 隐私模式 / 被禁用
    return null
  }
}

/** 读 token；已过期则顺手清掉并返回 null。 */
export function getToken(): string | null {
  const store = safeLocalStorage()
  if (store === null) return null
  const token = store.getItem(TOKEN_KEY)
  if (token === null || token === '') return null
  const rawExpires = store.getItem(EXPIRES_KEY)
  if (rawExpires !== null) {
    const expiresAt = Number(rawExpires)
    if (Number.isFinite(expiresAt) && expiresAt <= Date.now()) {
      clearToken()
      return null
    }
  }
  return token
}

export function saveToken(value: StoredToken): void {
  const store = safeLocalStorage()
  if (store === null) return
  store.setItem(TOKEN_KEY, value.token)
  if (value.expiresAt !== undefined) store.setItem(EXPIRES_KEY, String(value.expiresAt))
  else store.removeItem(EXPIRES_KEY)
}

export function clearToken(): void {
  const store = safeLocalStorage()
  if (store === null) return
  store.removeItem(TOKEN_KEY)
  store.removeItem(EXPIRES_KEY)
}

export function hasToken(): boolean {
  return getToken() !== null
}

/** 配对码只允许 6 位数字（与 server 的 codeLength 默认值一致）。 */
export function normalizePairCode(input: string): string {
  return input.replace(/\D/g, '').slice(0, 6)
}

export function isValidPairCode(input: string): boolean {
  return /^\d{6}$/.test(input)
}
