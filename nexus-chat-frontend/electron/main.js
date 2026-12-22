const path = require('node:path')
const os = require('node:os')
const { app, BrowserWindow, ipcMain, Notification, shell, powerSaveBlocker, session, systemPreferences, Menu, dialog } = require('electron')

const pkg = require('../package.json')
const { createLocalDiscoveryBridge, validLocalDiscoverySender } = require('./local-discovery-bridge.cjs')

app.setName('Nexus')

const DEV_SERVER_URL = 'http://127.0.0.1:5173'
const UPDATE_REPO = process.env.NEXUS_UPDATE_REPO || 'AngkinV/Nexus-Chat'

let mainWindow = null
let sleepBlockerId = null
const localDiscoveryWatches = new Map()

// Never rewrite CORS: it is a server authorization boundary.
function enableCorsForBackend() {}

function isTrustedAppUrl(value) {
  try {
    const url = new URL(value)
    if (url.username || url.password) return false
    if (isDev()) return url.origin === DEV_SERVER_URL
    const { fileURLToPath } = require('node:url')
    return url.protocol === 'file:' && path.resolve(fileURLToPath(url)) === path.resolve(getIndexPath())
  } catch { return false }
}
function openSafeExternal(value) {
  if (typeof value !== 'string' || value.length > 4096 || /[\x00-\x20]/.test(value)) return false
  try {
    const url = new URL(value)
    if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password) return false
    shell.openExternal(url.href).catch(() => {})
    return true
  } catch { return false }
}
function trustedHandle(channel, handler) {
  ipcMain.handle(channel, (event, ...args) => {
    if (!mainWindow || mainWindow.isDestroyed() || event.sender !== mainWindow.webContents ||
        !event.senderFrame || event.senderFrame !== event.sender.mainFrame ||
        !isTrustedAppUrl(event.senderFrame.url)) throw new Error('Untrusted IPC sender')
    return handler(event, ...args)
  })
}

function isDev() {
  return !app.isPackaged
}

function getIconPath() {
  return path.join(__dirname, '..', 'public', 'icons', 'app-icon.png')
}

function getPreloadPath() {
  return path.join(__dirname, 'preload.js')
}

function getIndexPath() {
  return path.join(__dirname, '..', 'dist', 'index.html')
}

function compareVersions(currentVersion, latestVersion) {
  const normalize = (value) =>
    String(value)
      .replace(/^v/i, '')
      .split(/[.-]/)
      .map((part) => Number.parseInt(part, 10))
      .map((part) => (Number.isFinite(part) ? part : 0))

  const current = normalize(currentVersion)
  const latest = normalize(latestVersion)
  const maxLength = Math.max(current.length, latest.length)

  for (let index = 0; index < maxLength; index += 1) {
    const currentPart = current[index] || 0
    const latestPart = latest[index] || 0

    if (latestPart > currentPart) return 1
    if (latestPart < currentPart) return -1
  }

  return 0
}

function createMainWindow() {
  mainWindow = new BrowserWindow({
    title: 'Nexus',
    width: 1440,
    height: 920,
    minWidth: 1100,
    minHeight: 720,
    show: false,
    frame: false,
    titleBarStyle: process.platform === 'darwin' ? 'hiddenInset' : 'hidden',
    backgroundColor: '#f3f5f8',
    icon: getIconPath(),
    webPreferences: {
      preload: getPreloadPath(),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      webSecurity: true,
      allowRunningInsecureContent: false,
      webviewTag: false
    }
  })

  // Keep the taskbar/window identity stable during initial load and navigation.
  mainWindow.on('page-title-updated', event => event.preventDefault())

  mainWindow.once('ready-to-show', () => {
    mainWindow.show()
  })

  mainWindow.on('closed', () => {
    stopLocalDiscoveryWatch(mainWindow?.webContents?.id)
    mainWindow = null
  })
  mainWindow.webContents.on('did-start-navigation', (_event, _url, isInPlace, isMainFrame) => {
    if (isMainFrame && !isInPlace) stopLocalDiscoveryWatch(mainWindow?.webContents?.id)
  })

  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    openSafeExternal(url)
    return { action: 'deny' }
  })

  mainWindow.webContents.on('will-navigate', (event, url) => {
    const currentUrl = mainWindow.webContents.getURL()
    const isLocalAppUrl = isTrustedAppUrl(url)

    if (!isLocalAppUrl) {
      event.preventDefault()
      openSafeExternal(url)
    }
  })

  mainWindow.webContents.on('will-redirect', (event, url) => { if (!isTrustedAppUrl(url)) event.preventDefault() })
  mainWindow.webContents.on('will-attach-webview', event => event.preventDefault())

  if (isDev()) {
    mainWindow.loadURL(DEV_SERVER_URL)
  } else {
    mainWindow.loadFile(getIndexPath())
  }
}

async function requestMediaPermissions(callType = 'audio') {
  if (process.platform !== 'darwin' || !systemPreferences?.getMediaAccessStatus) {
    return { granted: true }
  }

  const permissions = callType === 'video' ? ['microphone', 'camera'] : ['microphone']

  for (const permission of permissions) {
    const status = systemPreferences.getMediaAccessStatus(permission)

    if (status === 'granted') {
      continue
    }

    if (status === 'denied' || status === 'restricted') {
      return { granted: false, permission, status }
    }

    const granted = await systemPreferences.askForMediaAccess(permission)
    if (!granted) {
      return { granted: false, permission, status: 'denied' }
    }
  }

  return { granted: true }
}

async function checkForUpdates() {
  const currentVersion = app.getVersion()
  const apiUrl = `https://api.github.com/repos/${UPDATE_REPO}/releases/latest`

  try {
    const response = await fetch(apiUrl, {
      headers: {
        'Accept': 'application/vnd.github+json',
        'User-Agent': `${pkg.name}/${currentVersion}`
      }
    })

    if (!response.ok) {
      throw new Error(`GitHub API returned ${response.status}`)
    }

    const release = await response.json()
    const latestVersion = release.tag_name || release.name || currentVersion
    const hasUpdate = compareVersions(currentVersion, latestVersion) === 1

    return {
      hasUpdate,
      currentVersion,
      latestVersion,
      releaseNotes: release.body || '',
      downloadUrl: release.html_url || '',
      publishedAt: release.published_at || ''
    }
  } catch (error) {
    return {
      hasUpdate: false,
      currentVersion,
      latestVersion: currentVersion,
      error: error.message
    }
  }
}

trustedHandle('window:minimize', () => {
  mainWindow?.minimize()
})

trustedHandle('window:maximize', () => {
  if (!mainWindow) return false
  if (mainWindow.isMaximized()) {
    mainWindow.unmaximize()
    return false
  }

  mainWindow.maximize()
  return true
})

trustedHandle('window:close', () => {
  mainWindow?.close()
})

// Local observation is deliberately separate from generic IPC. Only this window's live main frame,
// exact app origin, fixed files/API, and native user confirmation can enable it.
const localDiscoveryBridge = createLocalDiscoveryBridge({
  confirm: async setup => {
    if (!mainWindow || mainWindow.isDestroyed()) return false
    const labels = { 'claude-code': 'Claude Code', 'pi-cli': 'Pi CLI', codex: 'Codex' }
    const consent = setup.consent || {}
    const selected = (consent.selectedProducts || setup.selectedProducts || ['claude-code', 'pi-cli']).map(kind => labels[kind]).filter(Boolean)
    const installing = (consent.installProducts || setup.installProducts || []).map(kind => labels[kind]).filter(Boolean)
    const unsupported = (consent.unsupportedProducts || []).map(kind => labels[kind]).filter(Boolean)
    const unavailable = (consent.unavailableProducts || []).map(kind => labels[kind]).filter(Boolean)
    const installed = Object.entries(setup.products || {}).filter(([, product]) => product.installed).map(([kind]) => labels[kind]).filter(Boolean)
    const result = await dialog.showMessageBox(mainWindow, {
      type: 'question', buttons: ['取消 / Cancel', '授权本机观察 / Allow local observation'], defaultId: 0, cancelId: 0,
      title: 'Nexus 本机会话观察',
      message: '将本机 ' + (selected.join('、') || '所选 CLI') + ' 会话 metadata 观察绑定到 Nexus 账号 ' + setup.accountId + '？',
      detail: '本次安装或启用：' + (installing.join('、') || '无') + '。已安装：' + (installed.join('、') || '无') + '。暂不可用：' + (unavailable.join('、') || '无') + '。暂不支持：' + (unsupported.join('、') || '无') + '。Codex 当前没有本地安装器，不会安装或读取 Codex 配置。只登记真实 session ID、Pi/Claude 进程 PID 与出生身份、生命周期和白名单任务状态；不读取 cwd、工作区、提示词、正文、工具内容或历史。Pi 使用 Nexus 自有全局扩展文件，不改 Pi settings；已有 Pi 需 /reload 或下次恢复会话后才开始观察。Claude 仅添加 Nexus 自有 hooks 并保留其他 hooks/设置。此授权不授予发送或停止能力。'
    })
    return result.response === 1
  }
})
function stopLocalDiscoveryWatch(senderId, streamId) {
  const current = localDiscoveryWatches.get(senderId)
  if (!current || (streamId !== undefined && current.streamId !== streamId)) return false
  localDiscoveryWatches.delete(senderId)
  try { current.stop?.() } catch {}
  return true
}
function localDiscoveryHandle(channel, action) {
  ipcMain.handle(channel, async (event, token, products) => {
    const frame = event.senderFrame
    const current = () => event.senderFrame === frame && validLocalDiscoverySender(event, mainWindow,
      { dev: isDev(), devUrl: DEV_SERVER_URL, indexPath: getIndexPath() })
    if (!current()) throw new Error('Untrusted local discovery IPC sender')
    let result
    if (action === 'authorize') result = await localDiscoveryBridge.authorize(token, current, products)
    else if (action === 'setup' || action === 'revoke') result = await localDiscoveryBridge[action](token, products)
    else result = await localDiscoveryBridge[action](token)
    if (!current()) throw new Error('Local discovery caller changed')
    return result
  })
}
localDiscoveryHandle('local-discovery:setup', 'setup')
localDiscoveryHandle('local-discovery:authorize', 'authorize')
localDiscoveryHandle('local-discovery:revoke', 'revoke')
localDiscoveryHandle('local-discovery:processes', 'processes')
trustedHandle('local-discovery:unwatch', (event, streamId) =>
  typeof streamId === 'string' && /^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(streamId)
    ? stopLocalDiscoveryWatch(event.sender.id, streamId) : false)
ipcMain.handle('local-discovery:watch', async (event, token) => {
  const frame = event.senderFrame, sender = event.sender
  const current = () => event.senderFrame === frame && sender === mainWindow?.webContents &&
    validLocalDiscoverySender(event, mainWindow, { dev: isDev(), devUrl: DEV_SERVER_URL, indexPath: getIndexPath() })
  if (!current()) throw new Error('Untrusted local discovery IPC sender')
  stopLocalDiscoveryWatch(sender.id)
  const entry = { stop: null, streamId: null }
  localDiscoveryWatches.set(sender.id, entry)
  try {
    const result = await localDiscoveryBridge.watch(token, payload => {
      if (localDiscoveryWatches.get(sender.id) === entry && current()) sender.send('local-discovery:changed', payload)
    }, current)
    if (!current() || localDiscoveryWatches.get(sender.id) !== entry) {
      result.stop(); throw new Error('Local discovery caller changed')
    }
    entry.stop = result.stop; entry.streamId = result.streamId
    return { streamId: result.streamId, sequence: result.sequence, snapshot: result.snapshot, watchAvailable: result.watchAvailable }
  } catch (error) {
    if (localDiscoveryWatches.get(sender.id) === entry) stopLocalDiscoveryWatch(sender.id)
    throw error
  }
})

trustedHandle('app:get-version', () => app.getVersion())

trustedHandle('app:open-external', (_, url) => openSafeExternal(url))

trustedHandle('app:show-notification', (_, title, body) => {
  if (typeof title !== 'string' || typeof body !== 'string' || title.length > 200 || body.length > 2000) return false
  if (!Notification.isSupported()) {
    return false
  }

  const notification = new Notification({
    title: title || pkg.productName || pkg.name,
    body: body || ''
  })

  notification.show()
  return true
})

trustedHandle('app:check-for-updates', () => checkForUpdates())

/**
 * Settings → 清空缓存.
 *
 * What is measured and what is cleared are the same thing, so the number on the
 * card means something: Electron can size the HTTP cache (getCacheSize) and
 * nothing else, so that is the figure shown before and after.
 *
 * Clearing also drops the shader cache, Cache Storage and service workers —
 * all of which are re-created on demand. It never touches cookies,
 * localStorage or IndexedDB: those hold the sign-in, the user's settings and
 * their encryption key.
 */
const CLEARABLE_STORAGES = ['shadercache', 'cachestorage', 'serviceworkers']

trustedHandle('app:cache-info', async () => {
  try {
    const httpBytes = Number(await session.defaultSession.getCacheSize()) || 0
    return { available: true, httpBytes }
  } catch (error) {
    return { available: false, error: error.message }
  }
})

trustedHandle('app:clear-cache', async () => {
  const ses = session.defaultSession
  try {
    const beforeBytes = Number(await ses.getCacheSize()) || 0
    await ses.clearCache()
    let storagesCleared = true
    try {
      await ses.clearStorageData({ storages: CLEARABLE_STORAGES })
    } catch {
      storagesCleared = false // the HTTP cache is gone; say the rest was not
    }
    const remainingBytes = Number(await ses.getCacheSize()) || 0
    return {
      ok: true,
      storagesCleared,
      remainingBytes,
      freedBytes: Math.max(0, beforeBytes - remainingBytes)
    }
  } catch (error) {
    return { ok: false, error: error.message }
  }
})

/**
 * Dock / taskbar badge for unread messages.
 * macOS uses the dock badge string; Windows and Linux use setBadgeCount.
 */
/**
 * Whole-window zoom. Chromium keeps the factor per-origin, so this survives a
 * reload only if the renderer re-applies it — settings.js does that on boot.
 */
trustedHandle('window:set-zoom', (_, percent) => {
  const n = percent
  if (typeof n !== 'number' || !Number.isFinite(n)) return false
  const factor = Math.min(3, Math.max(0.5, n / 100))
  try {
    mainWindow?.webContents.setZoomFactor(factor)
    return true
  } catch {
    return false
  }
})

trustedHandle('window:get-zoom', () => {
  try {
    return Math.round((mainWindow?.webContents.getZoomFactor() ?? 1) * 100)
  } catch {
    return 100
  }
})

/**
 * Focus changes, so the renderer can suspend 3D work in the background.
 * Sent to every window: the main window is the only one today, but the
 * broadcast keeps it correct if a settings window is ever added.
 */
const sendFocus = (win, focused) => {
  if (win && !win.isDestroyed()) win.webContents.send('window:focus-changed', focused)
}
app.on('browser-window-focus', (_, win) => sendFocus(win, true))
app.on('browser-window-blur', (_, win) => sendFocus(win, false))
trustedHandle('window:get-state', (event) => {
  const win = BrowserWindow.fromWebContents(event.sender)
  return { focused: !!win?.isFocused(), visible: !!win?.isVisible() && !win?.isMinimized() }
})

// These are real native menu roles, not labels that merely look translated.
const setMenuLocale = (locale) => {
  const zh = locale !== 'en'
  const menu = [
    ...(process.platform === 'darwin' ? [{ label: app.getName(), submenu: [
      { role: 'about', label: zh ? '关于 Nexus' : 'About Nexus' }, { type: 'separator' },
      { role: 'hide', label: zh ? '隐藏 Nexus' : 'Hide Nexus' },
      { role: 'hideOthers', label: zh ? '隐藏其他应用' : 'Hide Others' },
      { role: 'unhide', label: zh ? '显示全部' : 'Show All' }, { type: 'separator' },
      { role: 'quit', label: zh ? '退出 Nexus' : 'Quit Nexus' }
    ] }] : []),
    { label: zh ? '编辑' : 'Edit', submenu: [
      { role: 'undo', label: zh ? '撤销' : 'Undo' }, { role: 'redo', label: zh ? '重做' : 'Redo' },
      { type: 'separator' }, { role: 'cut', label: zh ? '剪切' : 'Cut' },
      { role: 'copy', label: zh ? '复制' : 'Copy' }, { role: 'paste', label: zh ? '粘贴' : 'Paste' },
      { role: 'selectAll', label: zh ? '全选' : 'Select All' }
    ] },
    { label: zh ? '窗口' : 'Window', submenu: [
      { role: 'minimize', label: zh ? '最小化' : 'Minimize' },
      { role: 'close', label: zh ? '关闭窗口' : 'Close Window' }
    ] }
  ]
  Menu.setApplicationMenu(Menu.buildFromTemplate(menu))
  return true
}
trustedHandle('app:set-menu-locale', (_, locale) => ['en', 'zh'].includes(locale) ? setMenuLocale(locale) : false)

trustedHandle('app:set-badge', (_, count) => {
  if (!Number.isSafeInteger(count) || count < 0 || count > 999999) return false
  const n = count
  try {
    if (process.platform === 'darwin' && app.dock) {
      app.dock.setBadge(n > 0 ? String(n) : '')
    } else if (typeof app.setBadgeCount === 'function') {
      app.setBadgeCount(n > 0 ? n : 0)
    }
    return true
  } catch {
    return false
  }
})

/**
 * Live process-memory and GPU-feature reading for the settings screen.
 *
 * What these numbers are, precisely:
 * - memory: resident memory (RAM) summed over every process this app owns —
 *   what Activity Monitor shows for the bundle. It is NOT video memory;
 *   Electron does not expose VRAM, so none is reported.
 * - peak: the highest such total seen since launch, sampled every 10 s. (Adding
 *   up each process's own peak would overstate it: they do not peak together.)
 * - totalSystemMB: installed RAM, so the UI can draw a ratio against something real.
 * - webgl / compositing: the Chromium feature flags for exactly those paths.
 */
const readAppMemoryKb = () => {
  let total = 0
  for (const metric of app.getAppMetrics()) total += metric.memory?.workingSetSize || 0
  return total
}

let peakAppMemoryKb = 0
const sampleAppMemory = () => {
  try {
    const now = readAppMemoryKb()
    if (now > peakAppMemoryKb) peakAppMemoryKb = now
    return now
  } catch {
    return 0
  }
}
app.whenReady().then(() => {
  sampleAppMemory()
  const timer = setInterval(sampleAppMemory, 10_000)
  timer.unref?.()
})

const isHardwareAccelerated = (value) => String(value || '').startsWith('enabled')

trustedHandle('system:gpu-status', () => {
  try {
    const workingSetKb = sampleAppMemory()
    const features = app.getGPUFeatureStatus ? app.getGPUFeatureStatus() : {}
    return {
      available: true,
      memoryMB: Math.round(workingSetKb / 1024),
      peakMemoryMB: Math.round(peakAppMemoryKb / 1024),
      totalSystemMB: Math.round(os.totalmem() / 1024 / 1024),
      webglAccelerated: isHardwareAccelerated(features.webgl) || isHardwareAccelerated(features.webgl2),
      compositingAccelerated: isHardwareAccelerated(features.gpu_compositing)
    }
  } catch (error) {
    return { available: false, error: error.message }
  }
})
trustedHandle('system:request-media-permissions', (_, callType) => ['audio', 'video'].includes(callType) ? requestMediaPermissions(callType) : { granted: false })

trustedHandle('system:prevent-display-sleep', (_, shouldPrevent) => {
  if (typeof shouldPrevent !== 'boolean') return false
  if (shouldPrevent) {
    if (!sleepBlockerId || !powerSaveBlocker.isStarted(sleepBlockerId)) {
      sleepBlockerId = powerSaveBlocker.start('prevent-display-sleep')
    }
    return true
  }

  if (sleepBlockerId && powerSaveBlocker.isStarted(sleepBlockerId)) {
    powerSaveBlocker.stop(sleepBlockerId)
  }
  sleepBlockerId = null
  return false
})

app.whenReady()
  .then(() => {
    if (process.platform === 'darwin' && app.dock) {
      app.dock.setIcon(getIconPath())
    }

    const ses = session.defaultSession
    const permitted = (contents, permission, details = {}) => contents === mainWindow?.webContents && isTrustedAppUrl(contents.getURL()) && ['media', 'notifications'].includes(permission) && details.isMainFrame !== false && (!details.requestingUrl || isTrustedAppUrl(details.requestingUrl)) && (!details.securityOrigin || isTrustedAppUrl(details.securityOrigin))
    ses.setPermissionCheckHandler((contents, permission, origin, details) => permitted(contents, permission, details) && isTrustedAppUrl(origin))
    ses.setPermissionRequestHandler((contents, permission, callback, details) => callback(permitted(contents, permission, details)))
    createMainWindow()

    app.on('activate', () => {
      if (BrowserWindow.getAllWindows().length === 0) {
        createMainWindow()
      }
    })
  })
  .catch((error) => {
    console.error('Failed to initialize Electron app:', error)
    app.quit()
  })

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') {
    app.quit()
  }
})
