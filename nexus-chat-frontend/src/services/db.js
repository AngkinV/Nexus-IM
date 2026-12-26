/**
 * Dexie.js IndexedDB Schema for Nexus Chat.
 * Provides offline-first data persistence.
 */
import Dexie from 'dexie'

let owner = null
const databases = new Map()
export function setCacheOwner(id) { owner = id == null ? null : String(id) }
export function getCacheOwner() { return owner }
export function getCacheDatabase() {
  if (!owner) throw new Error('No cache owner')
  if (!databases.has(owner)) databases.set(owner, createDatabase(owner))
  return databases.get(owner)
}
function createDatabase(owner) {
const db = new Dexie(`NexusChatDB-account-${encodeURIComponent(owner)}`)

db.version(1).stores({
  // Messages: primary key is localId (auto-increment), indexed by server id, chatId, senderId, createdAt
  // Compound index [chatId+createdAt] for efficient pagination within a chat
  messages: '++localId, id, chatId, senderId, createdAt, clientMsgId, sequenceNumber, [chatId+createdAt]',

  // Chats: primary key is server id
  chats: 'id, lastMessageAt, type',

  // Contacts: primary key is userId
  contacts: 'id, isOnline',

  // Sync metadata: key-value store for tracking last sync timestamps
  syncMeta: 'key',

  // Pending messages (offline outbox): messages queued for sending
  pendingMessages: '++id, chatId, createdAt, status'
})

return db
}
export default new Proxy({}, { get: (_, key) => getCacheDatabase()[key] })
