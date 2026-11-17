/**
 * 连接器注册表 —— kind → 工厂。
 * 与工具注册表同构：注册即校验，list() 返回冻结副本。
 */
import { ConnectorError, type Connector, type ConnectorFactory } from './base.js'
import { PA_ERROR_CODES } from '@pa/contract'

/** 注册项：kind + 工厂。 */
export interface ConnectorRegistration {
  kind: string
  factory: ConnectorFactory
}

export class ConnectorRegistryError extends ConnectorError {
  constructor(code: string, message: string) {
    super(code, message)
    this.name = 'ConnectorRegistryError'
  }
}

export class ConnectorRegistry {
  readonly #factories = new Map<string, ConnectorFactory>()
  readonly #order: string[] = []

  /** 注册工厂：kind 唯一。 */
  register(reg: ConnectorRegistration): void {
    if (typeof reg.kind !== 'string' || reg.kind.length === 0) {
      throw new ConnectorRegistryError(
        PA_ERROR_CODES.connector.actionFailed,
        '连接器 kind 不能为空',
      )
    }
    if (typeof reg.factory?.create !== 'function') {
      throw new ConnectorRegistryError(
        PA_ERROR_CODES.connector.actionFailed,
        `连接器 "${reg.kind}" 缺少 create 工厂`,
      )
    }
    if (this.#factories.has(reg.kind)) {
      throw new ConnectorRegistryError(
        PA_ERROR_CODES.connector.actionFailed,
        `连接器 kind 重复注册：${reg.kind}`,
      )
    }
    this.#factories.set(reg.kind, reg.factory)
    this.#order.push(reg.kind)
  }

  /** 全部 kind（注册顺序，冻结视图）。 */
  list(): readonly string[] {
    return Object.freeze([...this.#order])
  }

  /** 按 kind 取工厂；不存在返回 undefined。 */
  get(kind: string): ConnectorFactory | undefined {
    return this.#factories.get(kind)
  }

  /** 是否存在。 */
  has(kind: string): boolean {
    return this.#factories.has(kind)
  }

  /** 创建连接器实例。kind 未注册 → 抛错。 */
  create(kind: string): Connector {
    const factory = this.#factories.get(kind)
    if (factory === undefined) {
      throw new ConnectorRegistryError(
        PA_ERROR_CODES.connector.actionFailed,
        `未注册的连接器 kind：${kind}`,
      )
    }
    return factory.create(kind)
  }

  get size(): number {
    return this.#factories.size
  }

  /** 清空（测试用）。 */
  clear(): void {
    this.#factories.clear()
    this.#order.length = 0
  }
}
