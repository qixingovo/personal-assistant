/**
 * 领域错误码 —— 命名空间化的稳定字符串，供前端 i18n 与测试断言使用。
 * 命名风格对齐 Today：`<domain>.<action>_<reason>`（例：brief.version_conflict）。
 */
export const PA_ERROR_CODES = {
  brief: {
    versionConflict: 'brief.version_conflict',
    preferenceTooLong: 'brief.preference_too_long',
    timeConflict: 'brief.time_conflict',
    scheduleInvalid: 'brief.schedule_invalid',
    malformedResponse: 'brief.malformed_response',
  },
  memory: {
    editNotAllowed: 'memory.edit_not_allowed',
    revisionConflict: 'memory.edit_revision_conflict',
    snapshotExpired: 'memory.edit_snapshot_expired',
    formatUnsupported: 'memory.edit_format_unsupported',
    tooLarge: 'memory.edit_too_large',
    invalidPath: 'memory.edit_invalid_path',
  },
  task: {
    cancelled: 'task.cancelled',
    completed: 'task.completed',
    failed: 'task.failed',
    outputNotReady: 'task.output_not_ready',
  },
  tool: {
    notFound: 'tool.not_found',
    denied: 'tool.denied',
    timeout: 'tool.timeout',
    invalidArgs: 'tool.invalid_args',
    invocationFailed: 'tool.invocation_failed',
  },
  schedule: {
    invalid: 'schedule.invalid',
    timezoneUnsupported: 'schedule.timezone_unsupported',
  },
  connector: {
    actionFailed: 'connector.action_failed',
    oauthUnavailable: 'connector.oauth_unavailable',
    notConnected: 'connector.not_connected',
  },
  chat: {
    messageSendFailed: 'chat.message_send_failed',
    invalidTarget: 'chat.invalid_target',
  },
  server: {
    upstreamFailed: 'service.upstream_failed',
    validationFailed: 'request.validation_failed',
  },
} as const

/** 所有叶子错误码的扁平集合（用于白名单校验与测试）。 */
export function allErrorCodes(): string[] {
  const out: string[] = []
  for (const group of Object.values(PA_ERROR_CODES)) {
    out.push(...Object.values(group))
  }
  return out
}

export type PaErrorCode = ReturnType<typeof allErrorCodes>[number]
