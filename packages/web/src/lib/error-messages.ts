/**
 * 错误码 → 用户可读文案（v1 本地表；i18n 完整化留给后续）。
 * 只映射业务错误码；未知错误码回退到信封自带 message。
 */
const ERROR_MESSAGES: Record<string, string> = {
  'memory.edit_revision_conflict': '内容已更新，请查看最新内容后再保存。',
  'memory.edit_not_allowed': '当前记忆不允许编辑。',
  'memory.edit_snapshot_expired': '快照已过期，请重新加载。',
  'memory.edit_too_large': '内容超过大小限制，请缩短后重试。',
  'memory.edit_format_unsupported': '不支持的文件类型',
  'memory.edit_invalid_path': '记忆路径不合法。',
  'chat.message_send_failed': '发送失败',
  'chat.invalid_target': '消息目标无效。',
  'connector.action_failed': '操作失败，请稍后重试',
  'connector.oauth_unavailable': '连接暂不可用',
  'connector.not_connected': '需先连接',
  'brief.version_conflict': '配置已被其他端修改，请刷新后重试。',
  'brief.preference_too_long': '内容偏好超出长度限制。',
  'request.validation_failed': '请求参数校验失败。',
  'service.upstream_failed': '上游服务暂时不可用。',
  'response.invalid_json': '响应不是合法 JSON。',
  'response.malformed_envelope': '响应格式异常。',
}

/** 错误码 → 文案；未知时回退 message 或通用文案。 */
export function errorMessage(code: string, fallbackMessage: string): string {
  const hit = ERROR_MESSAGES[code]
  if (hit !== undefined) return hit
  return fallbackMessage.length > 0 ? fallbackMessage : '操作失败，请稍后重试'
}
