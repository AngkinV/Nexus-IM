/**
 * Test-only transaction memory fixture for the external Dexie boundary.
 * Instances are isolated, data is cloned, and explicit transactions serialize
 * and roll back. This is NOT browser IndexedDB, Dexie upgrade, or crash coverage.
 */
function failure(name, message) {
  return Object.assign(new Error(message), { name })
}

function clone(value, seen = new Map()) {
  if (value == null || ['string', 'number', 'boolean', 'bigint', 'undefined'].includes(typeof value)) return value
  if (typeof value !== 'object') throw failure('DataCloneError', 'Unsupported fixture value')
  if (seen.has(value)) return seen.get(value)
  if (value instanceof Date) return new Date(value.getTime())
  // Walk plain data (including reactive wrappers) rather than JSON round-trip:
  // explicit undefined, null, nested arrays and non-shared references survive.
  const copy = Array.isArray(value) ? [] : {}
  seen.set(value, copy)
  for (const key of Object.keys(value)) copy[key] = clone(value[key], seen)
  return copy
}

const validKey = value => (typeof value === 'number' && Number.isFinite(value)) || typeof value === 'string' ||
  (Array.isArray(value) && value.length > 0 && value.every(validKey))
const keyFor = value => JSON.stringify([typeof value, value])

function compare(left, right) {
  if (left === right) return 0
  if (left === MemoryDexie.minKey || right === MemoryDexie.maxKey) return -1
  if (right === MemoryDexie.minKey || left === MemoryDexie.maxKey) return 1
  if (Array.isArray(left) && Array.isArray(right)) {
    for (let index = 0; index < Math.min(left.length, right.length); index += 1) {
      const order = compare(left[index], right[index])
      if (order !== 0) return order
    }
    return Math.sign(left.length - right.length)
  }
  const rank = value => typeof value === 'number' ? 1 : typeof value === 'string' ? 2 : Array.isArray(value) ? 3 : 0
  if (rank(left) !== rank(right)) return rank(left) - rank(right)
  return left < right ? -1 : 1
}

function indexValue(row, index) {
  return index.startsWith('[') ? index.slice(1, -1).split('+').map(field => row[field]) : row[index]
}

class Collection {
  constructor(table, { predicate = () => true, index = table.primaryField } = {}) {
    this.table = table
    this.predicate = predicate
    this.index = index
    this.whereIndex = null
    this.reversed = false
    this.skip = 0
    this.take = Infinity
  }

  _rows() {
    const rows = this.table.rows.filter(row => validKey(indexValue(row, this.index)) && this.predicate(row))
    rows.sort((a, b) => compare(indexValue(a, this.index), indexValue(b, this.index)) ||
      compare(a[this.table.primaryField], b[this.table.primaryField]))
    if (this.reversed) rows.reverse()
    return rows.slice(this.skip, this.skip + this.take)
  }

  equals(value) {
    const index = this.whereIndex
    if (!index) throw failure('SchemaError', 'equals requires where(index)')
    this.predicate = row => compare(indexValue(row, index), value) === 0
    this.whereIndex = null
    return this
  }

  between(lower, upper, includeLower = true, includeUpper = false) {
    const index = this.whereIndex
    if (!index) throw failure('SchemaError', 'between requires where(index)')
    this.predicate = row => {
      const value = indexValue(row, index)
      const left = compare(value, lower), right = compare(value, upper)
      return (includeLower ? left >= 0 : left > 0) && (includeUpper ? right <= 0 : right < 0)
    }
    this.whereIndex = null
    return this
  }

  reverse() { this.reversed = !this.reversed; return this }
  offset(value) { this.skip = value; return this }
  limit(value) { this.take = value; return this }
  async sortBy(field) {
    const rows = this._rows().map(row => clone(row))
    rows.sort((a, b) => (this.reversed ? -1 : 1) * compare(a[field], b[field]))
    return rows
  }
  async toArray() { return this._rows().map(row => clone(row)) }
  async first() { return clone(this._rows()[0]) }
  async delete() {
    const selected = new Set(this._rows().map(row => row.__localKey))
    this.table.rows = this.table.rows.filter(row => !selected.has(row.__localKey))
    return selected.size
  }
  async modify(changes) {
    const selected = this._rows()
    let count = 0
    for (const row of selected) {
      const next = clone(row)
      if (typeof changes === 'function') {
        if (changes.call({ value: next, primKey: row[this.table.primaryField] }, next) === false) continue
      } else Object.assign(next, clone(changes))
      this.table._validatePrimary(next, row)
      Object.keys(row).forEach(key => { delete row[key] })
      Object.assign(row, next)
      count += 1
    }
    return count
  }
}

class Table {
  constructor(db, name, schema) {
    this.db = db
    this.name = name
    this.schema = schema
    this.rows = []
    this.nextKey = 1
    this.indexes = new Set(schema.split(',').map(value => value.trim()))
  }
  get primaryKey() { return this.schema.split(',')[0].trim() }
  get autoKey() { return this.primaryKey.startsWith('++') }
  get primaryField() { return this.autoKey ? this.primaryKey.slice(2) : this.primaryKey }

  _index(index) {
    if (index !== this.primaryField && !this.indexes.has(index)) throw failure('SchemaError', `Unknown fixture index ${index}`)
    return index
  }
  _validatePrimary(row, replacing = null) {
    const key = row[this.primaryField]
    if (!validKey(key)) throw failure('DataError', `Missing or invalid primary key ${this.primaryField}`)
    if (this.rows.some(existing => existing !== replacing && keyFor(existing[this.primaryField]) === keyFor(key))) {
      throw failure('ConstraintError', 'Duplicate fixture primary key')
    }
  }
  _prepare(value) {
    const row = clone(value)
    if (!row || typeof row !== 'object' || Array.isArray(row)) throw failure('DataError', 'Fixture table expects an object')
    if (this.autoKey && row[this.primaryField] == null) row[this.primaryField] = this.nextKey
    return row
  }
  _advanceKey(row) {
    const key = row[this.primaryField]
    if (this.autoKey && typeof key === 'number' && key >= this.nextKey) this.nextKey = Math.floor(key) + 1
  }
  where(index) {
    const collection = new Collection(this, { index: this._index(index) })
    collection.whereIndex = index
    return collection
  }
  orderBy(index) { return new Collection(this, { index: this._index(index) }) }
  filter(predicate) { return new Collection(this, { predicate: row => predicate(clone(row)) }) }

  async add(value) {
    const row = this._prepare(value)
    this._validatePrimary(row)
    this._advanceKey(row)
    Object.defineProperty(row, '__localKey', { value: Symbol(this.name), enumerable: false })
    this.rows.push(row)
    return row[this.primaryField]
  }
  async put(value) {
    const row = this._prepare(value)
    const index = this.rows.findIndex(existing => keyFor(existing[this.primaryField]) === keyFor(row[this.primaryField]))
    this._validatePrimary(row, this.rows[index])
    this._advanceKey(row)
    Object.defineProperty(row, '__localKey', { value: index < 0 ? Symbol(this.name) : this.rows[index].__localKey, enumerable: false })
    if (index < 0) this.rows.push(row)
    else this.rows[index] = row
    return row[this.primaryField]
  }
  async bulkPut(values) { for (const value of values) await this.put(value) }
  async update(key, changes) {
    const row = this.rows.find(item => keyFor(item[this.primaryField]) === keyFor(key))
    if (!row) return 0
    const next = { ...clone(row), ...clone(changes) }
    this._validatePrimary(next, row)
    Object.assign(row, next)
    return 1
  }
  async delete(key) {
    const index = this.rows.findIndex(item => keyFor(item[this.primaryField]) === keyFor(key))
    if (index < 0) return 0
    this.rows.splice(index, 1)
    return 1
  }
  async clear() { this.rows = [] }
  async toArray() { return new Collection(this).toArray() }
  async get(key) { return clone(this.rows.find(row => keyFor(row[this.primaryField]) === keyFor(key))) }
}

export default class MemoryDexie {
  static minKey = Symbol('minKey')
  static maxKey = Symbol('maxKey')
  constructor(name) {
    this.name = name
    this.tables = new Map()
    this.transactionTail = Promise.resolve()
  }
  version() {
    return { stores: schema => {
      for (const [name, definition] of Object.entries(schema)) {
        if (!this.tables.has(name)) this.tables.set(name, new Table(this, name, definition))
      }
      return this
    } }
  }
  table(name) {
    const table = this.tables.get(name)
    if (!table) throw failure('SchemaError', `Unknown fixture table ${name}`)
    return table
  }
  get messages() { return this.table('messages') }
  get chats() { return this.table('chats') }
  get contacts() { return this.table('contacts') }
  get syncMeta() { return this.table('syncMeta') }
  get pendingMessages() { return this.table('pendingMessages') }

  transaction(_mode, ...args) {
    const callback = args.pop()
    if (typeof callback !== 'function' || args.some(table => table.db !== this)) throw failure('InvalidStateError', 'Fixture transaction requires its own tables and callback')
    const run = this.transactionTail.then(async () => {
      const snapshot = new Map(args.map(table => [table, {
        rows: table.rows.map(row => {
          const copy = clone(row)
          Object.defineProperty(copy, '__localKey', { value: row.__localKey, enumerable: false })
          return copy
        }), nextKey: table.nextKey
      }]))
      try { return await callback() } catch (error) {
        for (const [table, state] of snapshot) { table.rows = state.rows; table.nextKey = state.nextKey }
        throw error
      }
    })
    this.transactionTail = run.then(() => undefined, () => undefined)
    return run
  }
  async delete() {
    await this.transactionTail
    for (const table of this.tables.values()) { await table.clear(); table.nextKey = 1 }
  }
}

export const minKey = MemoryDexie.minKey
export const maxKey = MemoryDexie.maxKey
