/**
 * 连接器抽象与 OAuth 授权状态机。
 *
 * 对齐 Today 的连接器框架：每个连接器 = kind（calendar/notes/mail...）+ 实例。
 * 生命周期：connect(authorize) → connected；disconnect；refreshToken；isConnected。
 *
 * OAuth 状态机（可测，注入时钟）：
 *   idle → authorizing → connected ──→ failed（授权失败）
 *     ↑          │                      └──→ expired（refresh 失败/令牌过期）
 *     └──────────┴───────────────←─────────────┘
 *   所有终态都可回到 idle（断开/重置）。
 *
 * 失败统一映射到 PA_ERROR_CODES.connector.*：
 *   action_failed / oauth_unavailable / not_connected
 */
import { PA_ERROR_CODES, type ErrorInfo } from '@pa/contract'

/** OAuth 状态机状态。 */
export const CONNECTOR_STATES = ['idle', 'authorizing', 'connected', 'failed', 'expired'] as const
export type ConnectorState = (typeof CONNECTOR_STATES)[number]

/** 连接器工厂：按 kind 生产连接器实例。 */
export interface ConnectorFactory {
  create(kind: string): Connector
}

/** 连接器统一接口。 */
export interface Connector {
  readonly kind: string
  /** 当前 OAuth 状态（可测）。 */
  readonly state: ConnectorState
  /** 是否已连接（state === 'connected'）。 */
  isConnected(): boolean
  /** 发起授权；返回 true = 授权成功进入 connected，false = 失败进入 failed。 */
  connect(authorize: AuthorizeFn | null): Promise<boolean>
  /** 断开并回到 idle。 */
  disconnect(): void
  /** 刷新令牌；失败进入 expired。 */
  refreshToken(): Promise<boolean>
  /** 立即中止授权（authorizing → idle）。 */
  cancelAuthorization(): void
  /** 连接器专属动作（未连接 → not_connected 错误）。 */
  execute(action: string, ...args: unknown[]): Promise<unknown>
}

/** 授权函数：由宿主提供，负责真正发起 OAuth 流。 */
export type AuthorizeFn = () => Promise<AuthorizeOutcome>

/** 授权结果。 */
export interface AuthorizeOutcome {
  ok: boolean
  /** ok=false 时的错误码（授权不可用 / 动作失败）。 */
  code?: string
  tokens?: { accessToken: string; refreshToken?: string; expiresAt?: number }
  errorMessage?: string
}

/** 授权/刷新失败抛出的领域错误。 */
export class ConnectorError extends Error {
  readonly code: string
  readonly info?: ErrorInfo

  constructor(code: string, message: string, info?: ErrorInfo) {
    super(message)
    this.name = 'ConnectorError'
    this.code = code
    this.info = info
  }
}

/** 通用：授权通道不可用（宿主没提供 authorize / 通道报错）。 */
export function oauthUnavailable(message: string): ConnectorError {
  return new ConnectorError(PA_ERROR_CODES.connector.oauthUnavailable, message)
}

/** 通用：动作执行失败。 */
export function actionFailed(message: string, info?: ErrorInfo): ConnectorError {
  return new ConnectorError(PA_ERROR_CODES.connector.actionFailed, message, info)
}

/** 通用：未连接。 */
export function notConnected(kind: string): ConnectorError {
  return new ConnectorError(
    PA_ERROR_CODES.connector.notConnected,
    `连接器 ${kind} 未连接`,
  )
}

/** 时间戳来源（测试注入固定时钟）。 */
export type Clock = () => number

/**
 * 基础连接器：OAuth 状态机 + 令牌 + 动作门禁。
 * 具体连接器继承它，覆盖 tokenNeeded() 决定是否要令牌。
 */
export class BaseConnector implements Connector {
  readonly kind: string
  #state: ConnectorState = 'idle'
  #accessToken: string | null = null
  #refreshToken: string | null = null
  #expiresAt: number | null = null
  #clock: Clock = () => Date.now()

  constructor(kind: string) {
    this.kind = kind
  }

  get state(): ConnectorState {
    return this.#state
  }

  /** 测试/宿主注入时钟。 */
  setClock(clock: Clock): void {
    this.#clock = clock
  }

  isConnected(): boolean {
    return this.#state === 'connected'
  }

  /** 令牌信息（测试断言用）。 */
  get tokens(): { accessToken: string | null; refreshToken: string | null; expiresAt: number | null } {
    return {
      accessToken: this.#accessToken,
      refreshToken: this.#refreshToken,
      expiresAt: this.#expiresAt,
    }
  }

  /** 授权是否需要 accessToken（默认 true）。 */
  protected tokenNeeded(): boolean {
    return true
  }

  /** 未连接时抛 not_connected（子类 execute 入口调用）。 */
  protected ensureConnected(): void {
    if (this.#state !== 'connected') {
      throw notConnected(this.kind)
    }
  }

  /**
   * 发起授权。authorize 为 null → oauth_unavailable。
   * 授权 ok → connected（保存令牌）；失败 → failed。
   */
  async connect(authorize: AuthorizeFn | null): Promise<boolean> {
    if (this.#state === 'authorizing') {
      throw actionFailed('连接器正在授权中')
    }
    this.#state = 'authorizing'

    if (authorize === null) {
      this.#state = 'failed'
      return false
    }

    let outcome: AuthorizeOutcome
    try {
      outcome = await authorize()
    } catch {
      this.#state = 'failed'
      return false
    }

    if (!outcome.ok) {
      this.#state = 'failed'
      return false
    }

    if (this.tokenNeeded()) {
      if (outcome.tokens === undefined || outcome.tokens.accessToken === undefined) {
        this.#state = 'failed'
        return false
      }
      this.#accessToken = outcome.tokens.accessToken
      this.#refreshToken = outcome.tokens.refreshToken ?? null
      this.#expiresAt = outcome.tokens.expiresAt ?? null
    }

    this.#state = 'connected'
    return true
  }

  /** 断开：清令牌，回 idle。 */
  disconnect(): void {
    this.#state = 'idle'
    this.#accessToken = null
    this.#refreshToken = null
    this.#expiresAt = null
  }

  /** 立即中止授权（authorizing → idle）。 */
  cancelAuthorization(): void {
    if (this.#state === 'authorizing') {
      this.#state = 'idle'
    }
  }

  /**
   * 刷新令牌。未连接 → not_connected；无 refreshToken → action_failed；
   * 刷新失败 → expired。
   */
  async refreshToken(): Promise<boolean> {
    if (this.#state !== 'connected') {
      throw notConnected(this.kind)
    }
    if (!this.tokenNeeded()) {
      return true
    }
    if (this.#refreshToken === null) {
      throw actionFailed(`连接器 ${this.kind} 没有 refresh token，无法刷新`)
    }

    let ok: boolean
    try {
      ok = await this.performTokenRefresh(this.#refreshToken)
    } catch {
      ok = false
    }

    if (!ok) {
      this.#state = 'expired'
      return false
    }

    return true
  }

  /** 子类实现真正的刷新（默认失败）。 */
  protected async performTokenRefresh(_refreshToken: string): Promise<boolean> {
    return false
  }

  /** 令牌是否过期（有 expiresAt 且已过）。 */
  protected isTokenExpired(): boolean {
    if (this.#expiresAt === null) return false
    return this.#clock() >= this.#expiresAt
  }

  /** 供子类/测试读取的当前 access token。 */
  protected get accessToken(): string | null {
    return this.#accessToken
  }

  /**
   * 执行连接器动作：未连接 → not_connected。
   * 基类默认未实现；具体连接器 override 做分发。
   */
  async execute(action: string, ..._args: unknown[]): Promise<unknown> {
    this.ensureConnected()
    throw actionFailed(`连接器 ${this.kind} 未实现动作 "${action}"`)
  }
}
