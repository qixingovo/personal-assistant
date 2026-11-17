import { apiGet, apiPost } from '../../lib/api.js'

export type ConnectorStatus = 'connected' | 'disconnected'
export type ConnectorKind = 'calendar' | 'notes' | 'mail'

export interface Connector {
  id: string
  kind: ConnectorKind
  name: string
  status: ConnectorStatus
}

export interface ConnectorsResponse {
  connectors: Connector[]
}

export async function fetchConnectors(): Promise<Connector[]> {
  const data = await apiGet<ConnectorsResponse>('/api/connectors')
  return data.connectors
}

export async function connectConnector(id: string): Promise<Connector> {
  const data = await apiPost<{ connector: Connector }>(
    `/api/connectors/${encodeURIComponent(id)}/connect`,
    {},
  )
  return data.connector
}

export async function disconnectConnector(id: string): Promise<Connector> {
  const data = await apiPost<{ connector: Connector }>(
    `/api/connectors/${encodeURIComponent(id)}/disconnect`,
    {},
  )
  return data.connector
}

export function connectorIcon(kind: ConnectorKind): string {
  switch (kind) {
    case 'calendar':
      return '📅'
    case 'notes':
      return '📝'
    case 'mail':
      return '✉️'
  }
}
