import { setupServer } from 'msw/node'
import { createHandlers } from './handlers.js'
import { createMockDb, type MockDb } from './mock-db.js'

export const mockDb: MockDb = createMockDb()

export const server = setupServer(...createHandlers(mockDb))
