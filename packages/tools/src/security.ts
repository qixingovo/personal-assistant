import { createHash } from 'node:crypto'

/**
 * 权限级别模式（借鉴 claw-code PermissionMode 分级权限模型）。
 */
export type PermissionMode =
  | 'read-only'
  | 'workspace-write'
  | 'danger-full-access'
  | 'prompt'
  | 'allow'

const PERMISSION_RANKS: Record<PermissionMode, number> = {
  'read-only': 0,
  prompt: 1,
  'workspace-write': 2,
  'danger-full-access': 3,
  allow: 3,
}

/** 返回权限模式对应的数值等级，用于判断当前权限是否满足工具所需的最低权限。 */
export function privilegeRank(mode: PermissionMode): number {
  return PERMISSION_RANKS[mode]
}

/**
 * 词法路径规范化（不访问文件系统，避免符号链接与相对路径拼接绕过）。
 * 统一使用 `/` 分隔符，处理 `.`、`..`、重复斜杠及 Windows 盘符大小写。
 */
export function lexicallyNormalizePath(rawPath: string): string {
  const cleaned = rawPath.replace(/\0/g, '').trim().replace(/\\/g, '/')
  if (!cleaned) {
    return '.'
  }

  let prefix = ''
  let rest = cleaned

  const driveMatch = /^([a-zA-Z]):(\/.*)?$/.exec(rest)
  if (driveMatch) {
    prefix = `${driveMatch[1]!.toLowerCase()}:`
    const afterDrive = driveMatch[2] ?? ''
    if (afterDrive.startsWith('/')) {
      prefix += '/'
      rest = afterDrive.slice(1)
    } else {
      rest = afterDrive
    }
  } else if (rest.startsWith('//')) {
    prefix = '//'
    rest = rest.slice(2)
  } else if (rest.startsWith('/')) {
    prefix = '/'
    rest = rest.slice(1)
  }

  const stack: string[] = []
  const isAbsolute = prefix.endsWith('/') || prefix === '/'

  for (const segment of rest.split('/')) {
    if (!segment || segment === '.') {
      continue
    }
    if (segment === '..') {
      if (stack.length > 0 && stack[stack.length - 1] !== '..') {
        stack.pop()
      } else if (!isAbsolute) {
        stack.push('..')
      }
      continue
    }
    stack.push(segment)
  }

  if (prefix) {
    if (prefix.endsWith('/')) {
      return `${prefix}${stack.join('/')}`
    }
    return stack.length > 0 ? `${prefix}${stack.join('/')}` : `${prefix}.`
  }

  return stack.length > 0 ? stack.join('/') : '.'
}

function isAbsoluteLexicalPath(normalizedPath: string): boolean {
  return (
    normalizedPath.startsWith('/') ||
    /^[a-z]:\//.test(normalizedPath) ||
    normalizedPath.startsWith('//')
  )
}

/**
 * 词法级工作区边界校验：验证目标路径解析并规范化后是否严格位于工作区根目录内。
 * 拒绝包含空字节的路径及通过 `..` 逃逸出工作区的路径。
 */
export function isWithinWorkspace(candidatePath: string, workspaceRoot: string): boolean {
  if (!candidatePath || !workspaceRoot) {
    return false
  }
  if (candidatePath.includes('\0') || workspaceRoot.includes('\0')) {
    return false
  }

  const normRoot = lexicallyNormalizePath(workspaceRoot).replace(/\/+$/, '') || '/'
  const normCandidateRaw = lexicallyNormalizePath(candidatePath)

  const resolvedCandidate = isAbsoluteLexicalPath(normCandidateRaw)
    ? normCandidateRaw
    : lexicallyNormalizePath(`${normRoot}/${normCandidateRaw}`)

  const cleanCandidate =
    resolvedCandidate.length > 1 ? resolvedCandidate.replace(/\/+$/, '') : resolvedCandidate

  if (cleanCandidate === normRoot) {
    return true
  }
  const rootPrefix = normRoot.endsWith('/') ? normRoot : `${normRoot}/`
  return cleanCandidate.startsWith(rootPrefix)
}

export type CommandIntent =
  | 'read_only'
  | 'workspace_write'
  | 'destructive'
  | 'network_external'
  | 'privilege_escalation'

export type CommandAction = 'allow' | 'prompt' | 'block'

export interface CommandValidationResult {
  allowed: boolean
  action: CommandAction
  intent: CommandIntent
  reason?: string
  matchedRule?: string
  segments: string[]
}

const INTENT_SEVERITY: Record<CommandIntent, number> = {
  read_only: 0,
  workspace_write: 1,
  network_external: 2,
  destructive: 3,
  privilege_escalation: 4,
}

const PRIVILEGE_ESCALATION_PATTERNS: Array<{ rule: string; re: RegExp }> = [
  { rule: 'sudo_su_elevation', re: /(?:^|\s)(?:sudo|su|doas|pkexec|runas)(?:\s|$)/i },
  { rule: 'setuid_chmod', re: /\bchmod\s+[u+]*s\b/i },
]

const BLOCKED_DESTRUCTIVE_PATTERNS: Array<{ rule: string; re: RegExp }> = [
  {
    rule: 'rm_root_or_wildcard',
    re: /\brm\s+(?:-[a-zA-Z]*[rf][a-zA-Z]*\s+)+(?:\/\*?|~\/?\*?|\$HOME\/?\*?|\.\s*$|\.\.\s*$)/i,
  },
  { rule: 'rm_rf_dash_rf', re: /\brm\s+-[a-zA-Z]*r[a-zA-Z]*f[a-zA-Z]*\s+\/[^\s]*/i },
  { rule: 'rm_fr_dash_fr', re: /\brm\s+-[a-zA-Z]*f[a-zA-Z]*r[a-zA-Z]*\s+\/[^\s]*/i },
  { rule: 'disk_format_or_dd', re: /\b(?:mkfs(?:\.[a-z0-9]+)?|fdisk|parted|format\s+[a-z]:)\b/i },
  { rule: 'dd_device_write', re: /\bdd\b[^|;\n]*\bof=\/dev\//i },
  { rule: 'system_shutdown', re: /\b(?:shutdown|reboot|halt|poweroff|init\s+[06])\b/i },
  { rule: 'fork_bomb', re: /:\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:/ },
  { rule: 'pipe_to_shell', re: /\b(?:curl|wget|iwr|irm)\b[^|\n]*\|\s*(?:sh|bash|zsh|pwsh|powershell|iex)\b/i },
  {
    rule: 'windows_drive_wipe',
    re: /\b(?:del\s+\/[sqf]+|rd\s+\/[sq]+|rmdir\s+\/[sq]+|Remove-Item\b[^\n]*-Recurse)\s+[a-z]:\\/i,
  },
  { rule: 'chmod_root_777', re: /\bchmod\s+-R\s+777\s+\/(?:\s|$)/i },
]

const PROMPT_DESTRUCTIVE_PATTERNS: Array<{ rule: string; re: RegExp }> = [
  { rule: 'git_force_push', re: /\bgit\s+push\b[^\n]*(?:--force|-f\b|--force-with-lease)/i },
  { rule: 'git_reset_hard', re: /\bgit\s+reset\s+--hard\b/i },
  { rule: 'git_clean_force', re: /\bgit\s+clean\s+-[a-zA-Z]*f/i },
]

const NETWORK_EXTERNAL_PATTERNS: Array<{ rule: string; re: RegExp }> = [
  {
    rule: 'network_cli',
    re: /\b(?:curl|wget|nc|ncat|netcat|ssh|scp|sftp|rsync|ftp|telnet|Invoke-WebRequest|Invoke-RestMethod|iwr|irm)\b/i,
  },
]

const READ_ONLY_COMMAND_PREFIXES = new Set([
  'ls',
  'dir',
  'cat',
  'head',
  'tail',
  'less',
  'more',
  'pwd',
  'echo',
  'printf',
  'grep',
  'egrep',
  'fgrep',
  'rg',
  'ag',
  'find',
  'fd',
  'which',
  'where',
  'whereis',
  'type',
  'stat',
  'wc',
  'sort',
  'uniq',
  'cut',
  'diff',
  'env',
  'printenv',
  'whoami',
  'id',
  'uname',
  'date',
  'true',
  'false',
  'test',
  'get-childitem',
  'get-content',
  'get-location',
  'select-string',
])

const READ_ONLY_GIT_SUBCOMMANDS = new Set([
  'status',
  'diff',
  'log',
  'show',
  'rev-parse',
  'describe',
  'ls-files',
  'blame',
  'grep',
  'reflog',
])

/**
 * 在尊重单双引号与转义符的前提下拆分组合 Shell 命令（`&&`、`||`、`;`、`|`、换行及 `$()` 子命令）。
 */
export function splitShellSegments(command: string): string[] {
  const segments: string[] = []
  let current = ''
  let quote: '"' | "'" | null = null
  let escaped = false

  const pushCurrent = () => {
    const trimmed = current.trim()
    if (trimmed) {
      segments.push(trimmed)
    }
    current = ''
  }

  for (let i = 0; i < command.length; i += 1) {
    const ch = command[i]!
    const next = command[i + 1]

    if (escaped) {
      current += ch
      escaped = false
      continue
    }

    if (ch === '\\' && quote !== "'") {
      current += ch
      escaped = true
      continue
    }

    if (quote !== null) {
      if (ch === quote) {
        quote = null
      }
      current += ch
      continue
    }

    if (ch === '"' || ch === "'") {
      quote = ch
      current += ch
      continue
    }

    if ((ch === '&' && next === '&') || (ch === '|' && next === '|')) {
      pushCurrent()
      i += 1
      continue
    }

    if (ch === ';' || ch === '|' || ch === '\n' || ch === '\r') {
      pushCurrent()
      continue
    }

    current += ch
  }
  pushCurrent()

  // 提取 $() 与反引号中的内嵌子命令一并纳入审计，避免拼接绕过
  const subshellMatches: string[] = []
  const subCmdRe = /\$\(([^()]+)\)|`([^`]+)`/g
  for (const seg of segments) {
    let m: RegExpExecArray | null
    while ((m = subCmdRe.exec(seg)) !== null) {
      const inner = (m[1] ?? m[2] ?? '').trim()
      if (inner && inner !== seg) {
        subshellMatches.push(inner)
      }
    }
  }

  return [...segments, ...subshellMatches]
}

function stripLeadingEnvAssignments(segment: string): string {
  let rest = segment.trim()
  while (/^[A-Za-z_][A-Za-z0-9_]*=(?:"[^"]*"|'[^']*'|[^\s]*)\s+/.test(rest)) {
    rest = rest.replace(/^[A-Za-z_][A-Za-z0-9_]*=(?:"[^"]*"|'[^']*'|[^\s]*)\s+/, '')
  }
  return rest.trim()
}

function classifySingleSegment(segment: string): { intent: CommandIntent; matchedRule?: string } {
  for (const { rule, re } of PRIVILEGE_ESCALATION_PATTERNS) {
    if (re.test(segment)) {
      return { intent: 'privilege_escalation', matchedRule: rule }
    }
  }

  for (const { rule, re } of BLOCKED_DESTRUCTIVE_PATTERNS) {
    if (re.test(segment)) {
      return { intent: 'destructive', matchedRule: rule }
    }
  }

  for (const { rule, re } of PROMPT_DESTRUCTIVE_PATTERNS) {
    if (re.test(segment)) {
      return { intent: 'destructive', matchedRule: rule }
    }
  }

  for (const { rule, re } of NETWORK_EXTERNAL_PATTERNS) {
    if (re.test(segment)) {
      return { intent: 'network_external', matchedRule: rule }
    }
  }

  // 输出重定向（不包含 2>&1 / >/dev/null 的只读丢弃写法判断保持保守：普通 > / >> 视作写工作区）
  if (/(?:^|[^>])>{1,2}\s*[^\s&]/.test(segment)) {
    return { intent: 'workspace_write', matchedRule: 'shell_redirection' }
  }

  const normalized = stripLeadingEnvAssignments(segment)
  const tokens = normalized.split(/\s+/).filter(Boolean)
  const head = (tokens[0] ?? '').toLowerCase()

  if (head === 'git') {
    const sub = (tokens[1] ?? '').toLowerCase()
    if (READ_ONLY_GIT_SUBCOMMANDS.has(sub)) {
      return { intent: 'read_only' }
    }
    if (sub === 'branch' && !tokens.some((t) => /^-(?:d|D|-delete|-move|-m|-M)/.test(t))) {
      return { intent: 'read_only' }
    }
    return { intent: 'workspace_write', matchedRule: `git_${sub || 'mutating'}` }
  }

  if ((head === 'node' || head === 'python' || head === 'python3') && tokens.length === 2) {
    if (tokens[1] === '--version' || tokens[1] === '-v' || tokens[1] === '-V') {
      return { intent: 'read_only' }
    }
  }

  if (READ_ONLY_COMMAND_PREFIXES.has(head)) {
    return { intent: 'read_only' }
  }

  return { intent: 'workspace_write' }
}

/**
 * 对完整 Shell 命令做语义意图分类，取所有分段中的最高风险意图。
 */
export function classifyCommand(command: string): {
  intent: CommandIntent
  matchedRule?: string
  segments: string[]
} {
  const segments = splitShellSegments(command)
  let worstIntent: CommandIntent = 'read_only'
  let worstRule: string | undefined

  // 跨管道/整串复合规则（如 curl ... | sh、fork bomb），先记录为候选意图，再与分段最高风险取 max
  for (const { rule, re } of BLOCKED_DESTRUCTIVE_PATTERNS) {
    if ((rule === 'pipe_to_shell' || rule === 'fork_bomb') && re.test(command)) {
      worstIntent = 'destructive'
      worstRule = rule
      break
    }
  }

  for (const seg of segments) {
    const res = classifySingleSegment(seg)
    if (INTENT_SEVERITY[res.intent] > INTENT_SEVERITY[worstIntent]) {
      worstIntent = res.intent
      worstRule = res.matchedRule
    } else if (!worstRule && res.matchedRule) {
      worstRule = res.matchedRule
    }
  }

  return {
    intent: worstIntent,
    matchedRule: worstRule,
    segments,
  }
}

/**
 * 验证 Shell 命令在给定权限模式下是否允许执行、需要审批或直接拦截。
 */
export function validateCommand(
  command: string,
  options?: { permissionMode?: PermissionMode },
): CommandValidationResult {
  const cmd = command.trim()
  if (!cmd) {
    return {
      allowed: false,
      action: 'block',
      intent: 'destructive',
      reason: '命令不能为空',
      matchedRule: 'empty_command',
      segments: [],
    }
  }

  if (cmd.length > 2000) {
    return {
      allowed: false,
      action: 'block',
      intent: 'destructive',
      reason: '单条命令过长',
      matchedRule: 'command_too_long',
      segments: [],
    }
  }

  const mode = options?.permissionMode ?? 'workspace-write'
  const classification = classifyCommand(cmd)
  const { intent, matchedRule, segments } = classification

  if (intent === 'privilege_escalation') {
    return {
      allowed: false,
      action: 'block',
      intent,
      reason: `安全策略已拦截提权命令 (${matchedRule ?? 'privilege_escalation'})`,
      matchedRule,
      segments,
    }
  }

  if (intent === 'destructive') {
    const isHardBlocked = BLOCKED_DESTRUCTIVE_PATTERNS.some((p) => p.rule === matchedRule)
    if (isHardBlocked) {
      return {
        allowed: false,
        action: 'block',
        intent,
        reason: `安全策略已拦截高风险破坏性命令 (${matchedRule})`,
        matchedRule,
        segments,
      }
    }
    if (mode === 'allow' || mode === 'danger-full-access') {
      return { allowed: true, action: 'allow', intent, matchedRule, segments }
    }
    return {
      allowed: false,
      action: 'prompt',
      intent,
      reason: `命令包含潜在破坏性 Git/工作区操作 (${matchedRule ?? 'destructive'})，需要确认`,
      matchedRule,
      segments,
    }
  }

  if (intent === 'network_external') {
    if (mode === 'allow' || mode === 'danger-full-access') {
      return { allowed: true, action: 'allow', intent, matchedRule, segments }
    }
    return {
      allowed: false,
      action: mode === 'read-only' ? 'block' : 'prompt',
      intent,
      reason: '外部网络访问命令需要确认或更高权限',
      matchedRule,
      segments,
    }
  }

  if (intent === 'workspace_write') {
    if (mode === 'read-only') {
      return {
        allowed: false,
        action: 'block',
        intent,
        reason: '只读权限模式下禁止执行写入/变更类命令',
        matchedRule,
        segments,
      }
    }
    if (mode === 'prompt') {
      return {
        allowed: false,
        action: 'prompt',
        intent,
        reason: '当前处于交互确认模式，写入命令需要审批',
        matchedRule,
        segments,
      }
    }
    return { allowed: true, action: 'allow', intent, matchedRule, segments }
  }

  return { allowed: true, action: 'allow', intent, matchedRule, segments }
}

export type ApprovalTokenStatus = 'pending' | 'granted' | 'revoked' | 'consumed'

export interface ApprovalTokenRecord {
  tokenId: string
  capabilityId: string
  argsHash: string
  status: ApprovalTokenStatus
  createdAt: number
  expiresAt: number
  grantedAt?: number
  consumedAt?: number
  note?: string
}

function stableStringify(value: unknown): string {
  if (value === null || typeof value !== 'object') {
    return JSON.stringify(value) ?? 'undefined'
  }
  if (Array.isArray(value)) {
    return `[${value.map((item) => stableStringify(item)).join(',')}]`
  }
  const obj = value as Record<string, unknown>
  const keys = Object.keys(obj).sort()
  const entries = keys.map((k) => `${JSON.stringify(k)}:${stableStringify(obj[k])}`)
  return `{${entries.join(',')}}`
}

export function hashInvocationArgs(capabilityId: string, args: unknown): string {
  return createHash('sha256')
    .update(`${capabilityId}:${stableStringify(args ?? {})}`)
    .digest('hex')
}

/**
 * 一次性审批令牌存储（对齐 claw-code scoped one-time approval token）。
 * 绑定 capabilityId 与参数摘要，防止越权、跨参数重用或重放攻击。
 */
export class ApprovalTokenStore {
  readonly #records = new Map<string, ApprovalTokenRecord>()
  readonly #now: () => number
  readonly #defaultTtlMs: number
  #seq = 0

  constructor(now: () => number = () => Date.now(), defaultTtlMs = 5 * 60_000) {
    this.#now = now
    this.#defaultTtlMs = defaultTtlMs
  }

  issuePending(capabilityId: string, args: unknown, ttlMs?: number): ApprovalTokenRecord {
    const createdAt = this.#now()
    const effectiveTtl = ttlMs ?? this.#defaultTtlMs
    this.#seq += 1
    const tokenId = `apr_${createdAt}_${this.#seq}`
    const record: ApprovalTokenRecord = {
      tokenId,
      capabilityId,
      argsHash: hashInvocationArgs(capabilityId, args),
      status: 'pending',
      createdAt,
      expiresAt: createdAt + effectiveTtl,
    }
    this.#records.set(tokenId, record)
    return { ...record }
  }

  grant(tokenId: string, note?: string): ApprovalTokenRecord | undefined {
    const record = this.#records.get(tokenId)
    if (!record || record.status !== 'pending') {
      return undefined
    }
    if (this.#now() > record.expiresAt) {
      return undefined
    }
    record.status = 'granted'
    record.grantedAt = this.#now()
    if (note !== undefined) {
      record.note = note
    }
    return { ...record }
  }

  revoke(tokenId: string): ApprovalTokenRecord | undefined {
    const record = this.#records.get(tokenId)
    if (!record || record.status === 'consumed') {
      return undefined
    }
    record.status = 'revoked'
    return { ...record }
  }

  get(tokenId: string): ApprovalTokenRecord | undefined {
    const record = this.#records.get(tokenId)
    return record ? { ...record } : undefined
  }

  consume(
    tokenId: string,
    capabilityId: string,
    args: unknown,
  ): { ok: boolean; reason?: string; record?: ApprovalTokenRecord } {
    const record = this.#records.get(tokenId)
    if (!record) {
      return { ok: false, reason: '审批令牌不存在' }
    }
    if (record.status === 'consumed') {
      return { ok: false, reason: '审批令牌已被消费，禁止重放' }
    }
    if (record.status === 'revoked') {
      return { ok: false, reason: '审批令牌已被撤销' }
    }
    if (record.status !== 'granted') {
      return { ok: false, reason: '审批令牌尚未获批' }
    }
    const now = this.#now()
    if (now > record.expiresAt) {
      return { ok: false, reason: '审批令牌已过期' }
    }
    if (record.capabilityId !== capabilityId) {
      return { ok: false, reason: '审批令牌与目标工具不匹配' }
    }
    const incomingHash = hashInvocationArgs(capabilityId, args)
    if (record.argsHash !== incomingHash) {
      return { ok: false, reason: '审批令牌与调用参数不匹配' }
    }
    record.status = 'consumed'
    record.consumedAt = now
    return { ok: true, record: { ...record } }
  }
}
