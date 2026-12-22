const { contextBridge, ipcRenderer } = require('electron')

contextBridge.exposeInMainWorld('electronAPI', {
  platform: process.platform,
  minimizeWindow: () => ipcRenderer.invoke('window:minimize'),
  maximizeWindow: () => ipcRenderer.invoke('window:maximize'),
  closeWindow: () => ipcRenderer.invoke('window:close'),
  getAppVersion: () => ipcRenderer.invoke('app:get-version'),
  getLocalAgentDiscoverySetup: (token, products) => products === undefined
    ? ipcRenderer.invoke('local-discovery:setup', token) : ipcRenderer.invoke('local-discovery:setup', token, products),
  authorizeLocalAgentDiscovery: (token, products, workspaceBinding = false, terminalFocus = false) =>
    ipcRenderer.invoke('local-discovery:authorize', token, products, workspaceBinding, terminalFocus),
  revokeLocalAgentDiscovery: (token, products) => products === undefined
    ? ipcRenderer.invoke('local-discovery:revoke', token) : ipcRenderer.invoke('local-discovery:revoke', token, products),
  getLocalAgentProcesses: token => ipcRenderer.invoke('local-discovery:processes', token),
  openLocalAgentSession: (token, session) => ipcRenderer.invoke('local-discovery:open-session', token, session),
  cancelLocalAgentSessionOpen: () => ipcRenderer.invoke('local-discovery:cancel-open-session'),
  watchLocalAgentDiscovery: token => ipcRenderer.invoke('local-discovery:watch', token),
  stopLocalAgentDiscoveryWatch: streamId => ipcRenderer.invoke('local-discovery:unwatch', streamId),
  onLocalAgentDiscoveryChanged: handler => {
    if (typeof handler !== 'function') return () => {}
    const listener = (_event, payload) => handler(payload)
    ipcRenderer.on('local-discovery:changed', listener)
    return () => ipcRenderer.removeListener('local-discovery:changed', listener)
  },
  showNotification: (title, body) => ipcRenderer.invoke('app:show-notification', title, body),
  checkForUpdates: () => ipcRenderer.invoke('app:check-for-updates'),
  getGpuStatus: () => ipcRenderer.invoke('system:gpu-status'),
  getCacheInfo: () => ipcRenderer.invoke('app:cache-info'),
  clearCache: () => ipcRenderer.invoke('app:clear-cache'),
  setBadge: (count) => ipcRenderer.invoke('app:set-badge', count),
  setZoom: (percent) => ipcRenderer.invoke('window:set-zoom', percent),
  getZoom: () => ipcRenderer.invoke('window:get-zoom'),
  getWindowState: () => ipcRenderer.invoke('window:get-state'),
  setMenuLocale: (locale) => ipcRenderer.invoke('app:set-menu-locale', locale),
  onWindowFocus: (handler) => {
    if (typeof handler !== 'function') return () => {}
    const listener = (_event, focused) => handler(focused)
    ipcRenderer.on('window:focus-changed', listener)
    return () => ipcRenderer.removeListener('window:focus-changed', listener)
  },
  openExternal: (url) => ipcRenderer.invoke('app:open-external', url),
  requestMediaPermissions: (callType) => ipcRenderer.invoke('system:request-media-permissions', callType),
  preventDisplaySleep: (shouldPrevent) => ipcRenderer.invoke('system:prevent-display-sleep', shouldPrevent)
})
