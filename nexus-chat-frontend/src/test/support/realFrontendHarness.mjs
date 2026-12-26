import { lstat, mkdir, mkdtemp, readdir, realpath, rm, rmdir } from 'node:fs/promises'
import { dirname, isAbsolute, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const frontendRoot = resolve(dirname(fileURLToPath(import.meta.url)), '../../..')
const repoRoot = resolve(frontendRoot, '..')
const sourceRoot = join(frontendRoot, 'src')
const ownedBase = join(repoRoot, '.alma')
const memoryDexie = fileURLToPath(new URL('./memoryDexie.mjs', import.meta.url))
let browserGlobalsInstalled = false
let restoreGlobals = null
let activeHarness = false

function installLocalStorage() {
  const values = new Map()
  return {
    getItem(key) { return values.has(String(key)) ? values.get(String(key)) : null },
    setItem(key, value) { values.set(String(key), String(value)) },
    removeItem(key) { values.delete(String(key)) },
    clear() { values.clear() },
    key(index) { return [...values.keys()][index] ?? null },
    get length() { return values.size }
  }
}

/** Minimal non-rendering browser boundary, not a DOM or IndexedDB emulator. */
export function installBrowserGlobals() {
  if (browserGlobalsInstalled) return
  const saved = new Map()
  const remember = key => {
    if (!saved.has(key)) saved.set(key, Object.getOwnPropertyDescriptor(globalThis, key))
  }
  const define = (key, value) => {
    remember(key)
    Object.defineProperty(globalThis, key, { configurable: true, writable: true, value })
  }
  const governorKey = Symbol.for('nexus.renderGovernor')
  remember(governorKey)
  const frameTimers = new Set()
  const location = new URL('http://127.0.0.1:9/')
  const localStorage = installLocalStorage()
  const navigator = { onLine: true, userAgent: 'Nexus unit fixture', platform: 'unit', language: 'en', languages: ['en'] }
  let document
  class UnitElement extends EventTarget {
    constructor(tag) {
      super()
      this.tagName = String(tag).toUpperCase()
      this.nodeType = 1
      this.ownerDocument = document
      this.childNodes = []
      this.dataset = {}
      this.attributes = new Map()
      this.style = { setProperty() {}, removeProperty() {} }
      const classes = new Set()
      this.classList = {
        add: (...names) => names.forEach(name => classes.add(name)),
        remove: (...names) => names.forEach(name => classes.delete(name)),
        contains: name => classes.has(name),
        toggle(name, force = !classes.has(name)) { if (force) classes.add(name); else classes.delete(name); return force }
      }
      if (this.tagName === 'TEMPLATE') this.content = { childNodes: [], firstChild: null }
      if (this.tagName === 'A') {
        let url = new URL(location.href)
        for (const key of ['href', 'protocol', 'host', 'hostname', 'port', 'pathname', 'search', 'hash', 'origin']) {
          Object.defineProperty(this, key, { configurable: true, get: () => url[key],
            ...(key === 'href' ? { set: value => { url = new URL(value, location.href) } } : {}) })
        }
      }
    }
    setAttribute(key, value) { this.attributes.set(key, String(value)); if (key === 'href') this.href = value }
    getAttribute(key) { return this.attributes.get(key) ?? null }
    removeAttribute(key) { this.attributes.delete(key) }
    appendChild(child) { this.childNodes.push(child); child.parentNode = this; return child }
    removeChild(child) { this.childNodes = this.childNodes.filter(item => item !== child); child.parentNode = null; return child }
    querySelector() { return null }
  }
  document = Object.assign(new EventTarget(), {
    visibilityState: 'visible', hidden: false, cookie: '', location,
    hasFocus: () => true,
    querySelector: () => null,
    querySelectorAll: () => [],
    createElement: tag => new UnitElement(tag),
    createElementNS: (_namespace, tag) => new UnitElement(tag),
    createTextNode: text => ({ nodeType: 3, textContent: String(text) }),
    createComment: text => ({ nodeType: 8, textContent: String(text) })
  })
  document.documentElement = new UnitElement('html')
  document.body = new UnitElement('body')
  const window = Object.assign(new EventTarget(), {
    localStorage, document, navigator, location, electronAPI: null,
    innerWidth: 1024, innerHeight: 768, devicePixelRatio: 1,
    performance: globalThis.performance,
    matchMedia: media => Object.assign(new EventTarget(), { media, matches: false, addListener() {}, removeListener() {} }),
    requestAnimationFrame(callback) {
      const id = setTimeout(() => { frameTimers.delete(id); callback(Date.now()) }, 0)
      frameTimers.add(id)
      return id
    },
    cancelAnimationFrame(id) { frameTimers.delete(id); clearTimeout(id) }
  })
  window.window = window
  window.self = window
  window.parent = window
  window.top = window
  document.defaultView = window
  restoreGlobals = () => {
    const errors = []
    for (const timer of frameTimers) clearTimeout(timer)
    const runtime = globalThis[governorKey]
    if (runtime && runtime !== saved.get(governorKey)?.value) {
      try { runtime.stopTracking?.() } catch (error) { errors.push(error) }
      clearTimeout(runtime.suspendTimer)
    }
    for (const [key, descriptor] of [...saved].reverse()) {
      try {
        if (descriptor) Object.defineProperty(globalThis, key, descriptor)
        else delete globalThis[key]
      } catch (error) { errors.push(error) }
    }
    browserGlobalsInstalled = false
    restoreGlobals = null
    if (errors.length) throw new AggregateError(errors, 'Browser fixture cleanup failed')
  }
  define('localStorage', localStorage)
  define('document', document)
  define('window', window)
  // Node exposes navigator as a getter on some versions; retain this define.
  remember('navigator')
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: navigator })
  define('location', location)
  define('self', window)
  define('Element', UnitElement)
  define('HTMLElement', UnitElement)
  define('SVGElement', UnitElement)
  define('requestAnimationFrame', window.requestAnimationFrame)
  define('cancelAnimationFrame', window.cancelAnimationFrame)
  if (!globalThis.atob) define('atob', value => Buffer.from(value, 'base64').toString('binary'))
  if (!globalThis.btoa) define('btoa', value => Buffer.from(value, 'binary').toString('base64'))
  browserGlobalsInstalled = true
}

/** Only the external Dexie implementation is aliased; all production modules are real. */
export async function installMemoryDexieFixture() {
  installBrowserGlobals()
  return memoryDexie
}

function isInside(parent, candidate) {
  const rel = relative(parent, candidate)
  return rel === '' || (!rel.startsWith(`..${sep}`) && rel !== '..' && !isAbsolute(rel))
}

async function ownedDirectories() {
  const keys = ['NEXUS_TEST_ENV_DIR', 'NEXUS_TEST_CACHE_DIR', 'NEXUS_TEST_OUT_DIR']
  const supplied = keys.map(key => process.env[key])
  const provided = supplied.filter(value => value !== undefined).length
  if (provided !== 0 && provided !== keys.length) throw new Error('Set all three NEXUS_TEST_* directories or none')
  if (provided && supplied.some(value => !value || !isAbsolute(value))) throw new Error('NEXUS_TEST_* directories must be absolute nonempty paths')
  await mkdir(ownedBase, { recursive: true, mode: 0o700 })
  const baseInfo = await lstat(ownedBase)
  if (!baseInfo.isDirectory() || baseInfo.isSymbolicLink() ||
      (typeof process.getuid === 'function' && baseInfo.uid !== process.getuid())) throw new Error('Test base must be an owned real directory')
  const physicalBase = await realpath(ownedBase)
  let root = null
  const created = []
  let leased = false
  let directories
  const snapshots = new Map()
  try {
    root = provided ? null : await mkdtemp(join(ownedBase, 'm3-c1-frontend-test-'))
    directories = provided ? supplied.map(value => resolve(value)) : ['envDir', 'cacheDir', 'outDir'].map(name => join(root, name))
    if (new Set(directories).size !== 3 || directories.some((dir, index) =>
      directories.some((other, otherIndex) => index !== otherIndex && isInside(dir, other)))) throw new Error('Test directories must be distinct and non-overlapping')
    for (const dir of directories) {
      if (dir === ownedBase || !isInside(ownedBase, dir) || isInside(frontendRoot, dir)) throw new Error('Test directories must be inside NEW/.alma and outside frontend')
      let prefix = ownedBase
      for (const part of relative(ownedBase, dir).split(sep)) {
        prefix = join(prefix, part)
        let info
        try { info = await lstat(prefix) } catch (error) {
          if (error.code !== 'ENOENT') throw error
          try {
            await mkdir(prefix, { mode: 0o700 })
            if (prefix === dir) created.push(dir)
          } catch (mkdirError) { if (mkdirError.code !== 'EEXIST') throw mkdirError }
          info = await lstat(prefix)
        }
        if (!info.isDirectory() || info.isSymbolicLink()) throw new Error('Test directory must be an owned real directory')
        if (typeof process.getuid === 'function' && info.uid !== process.getuid()) throw new Error('Test directory owner mismatch')
      }
      const info = await lstat(dir)
      if (await realpath(dir) !== resolve(physicalBase, relative(ownedBase, dir))) throw new Error('Test directory must not traverse a symlink')
      if ((await readdir(dir)).length !== 0) throw new Error('Test directory must be empty before use')
      snapshots.set(dir, info)
    }
    if (root) snapshots.set(root, await lstat(root))
    // An explicit triple cannot be shared by concurrent Node workers. The env
    // directory stays empty; the exclusive lease lives in the owned cache.
    await mkdir(join(directories[1], '.nexus-test-lease'), { mode: 0o700 })
    leased = true
  } catch (error) {
    if (root) await rm(root, { recursive: true, force: true })
    else if (!leased) {
      // Never remove another worker's lease or an existing user's directory.
      for (const dir of created.reverse()) {
        try { await rmdir(dir) } catch (cleanupError) {
          if (!['ENOENT', 'ENOTEMPTY', 'EEXIST'].includes(cleanupError.code)) throw new AggregateError([error, cleanupError], 'Test directory setup cleanup failed')
        }
      }
    }
    throw error
  }
  return {
    envDir: directories[0], cacheDir: directories[1], outDir: directories[2],
    async cleanup() {
      const targets = root ? [root] : [...directories].reverse()
      const errors = []
      for (const dir of targets) {
        try {
          const current = await lstat(dir)
          const expected = snapshots.get(dir)
          if (!current.isDirectory() || current.isSymbolicLink() || current.dev !== expected.dev || current.ino !== expected.ino || current.uid !== expected.uid) {
            throw new Error(`Refusing cleanup of replaced test directory: ${dir}`)
          }
          await rm(dir, { recursive: true, force: true })
        } catch (error) { if (error.code !== 'ENOENT') errors.push(error) }
      }
      if (errors.length) throw new AggregateError(errors, 'Owned test directory cleanup failed')
    }
  }
}

// This module is below frontend/package.json, so Node's real ESM resolver uses
// the frontend's package tree. Do not pass a guessed parent to import.meta.resolve
// or SSR-transform a second copy of Pinia via its absolute file path.
async function loadPackage(specifier) {
  const url = import.meta.resolve(specifier)
  const path = fileURLToPath(url)
  return import(pathToFileURL(path).href)
}

export async function createRealFrontendHarness() {
  if (activeHarness) throw new Error('Use one owned frontend harness per Node worker')
  activeHarness = true
  let directories, server, piniaModule, previousPinia
  const ownedPinia = []
  const previousNodeEnv = process.env.NODE_ENV
  function resetPinia() {
    const pinia = piniaModule.createPinia()
    ownedPinia.push(pinia)
    piniaModule.setActivePinia(pinia)
    return pinia
  }
  let closed = false
  async function close() {
    if (closed) return
    closed = true
    const errors = []
    try { await server?.close() } catch (error) { errors.push(error) }
    try {
      if (piniaModule) {
        for (const pinia of ownedPinia.reverse()) {
          if (typeof piniaModule.disposePinia === 'function') piniaModule.disposePinia(pinia)
          else {
            for (const store of pinia._s.values()) store.$dispose()
            pinia._e.stop()
            pinia._s.clear()
          }
        }
        piniaModule.setActivePinia(previousPinia)
      }
    } catch (error) { errors.push(error) }
    try { await directories?.cleanup() } catch (error) { errors.push(error) }
    try { restoreGlobals?.() } catch (error) { errors.push(error) }
    if (previousNodeEnv === undefined) delete process.env.NODE_ENV
    else process.env.NODE_ENV = previousNodeEnv
    activeHarness = false
    if (errors.length) throw new AggregateError(errors, 'Frontend harness cleanup failed')
  }
  try {
    installBrowserGlobals()
    directories = await ownedDirectories()
    const { createServer } = await loadPackage('vite')
    const env = {
      MODE: 'test', DEV: true, PROD: false, SSR: true, BASE_URL: '/',
      VITE_DEV_LOOPBACK_PAIR: 'true', VITE_API_BASE_URL: 'http://127.0.0.1:9/api', VITE_WS_URL: 'http://127.0.0.1:9/ws'
    }
    server = await createServer({
      root: frontendRoot, configFile: false, mode: 'test', envPrefix: [],
      envDir: directories.envDir, cacheDir: directories.cacheDir,
      plugins: [],
      resolve: { alias: { '@': sourceRoot, dexie: memoryDexie } },
      // Native external imports and loadPackage share the exact real Pinia/Vue
      // package instances. Only Dexie is replaced at the environment boundary.
      ssr: { external: ['pinia', 'vue'], noExternal: ['dexie'], optimizeDeps: { noDiscovery: true, include: [] } },
      optimizeDeps: { noDiscovery: true, include: [] },
      css: { postcss: { plugins: [] } },
      define: { global: 'globalThis', __IS_ELECTRON__: false, 'import.meta.env': JSON.stringify(env),
        ...Object.fromEntries(Object.entries(env).map(([key, value]) => [`import.meta.env.${key}`, JSON.stringify(value)])) },
      server: { middlewareMode: true, hmr: false, ws: false, watch: null, preTransformRequests: false },
      build: { outDir: directories.outDir, emptyOutDir: false }
    })
    piniaModule = await loadPackage('pinia')
    previousPinia = piniaModule.getActivePinia()
    resetPinia() // Before any production store or the WebSocket singleton loads.
    return {
      root: frontendRoot, ...directories,
      async load(specifier) {
        try {
          const entry = specifier.startsWith('@/') ? resolve(sourceRoot, specifier.slice(2)) : specifier
          if (!isAbsolute(entry) || !isInside(sourceRoot, entry)) throw new Error('Production entry must be inside frontend/src; use loadPackage for real packages')
          return await server.ssrLoadModule(entry)
        } catch (error) {
          try { await close() } catch (cleanupError) { throw new AggregateError([error, cleanupError], 'Production module load failed') }
          throw error
        }
      },
      loadPackage, resetPinia, close
    }
  } catch (error) {
    try { await close() } catch (cleanupError) { throw new AggregateError([error, cleanupError], 'Frontend harness setup failed') }
    throw error
  }
}
