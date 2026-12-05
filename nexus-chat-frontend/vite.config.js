import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'
import { resolvePublicBackendUrls } from './src/services/publicBackendUrls.mjs'
import { resolveDevBackendUrls } from './src/services/devBackendUrls.mjs'

export default defineConfig(({ command, mode }) => {
  // Audit mode never loads source-tree .env files.
  const env = mode === 'audit' ? process.env : loadEnv(mode, process.cwd(), '')
  const auditEnvDir = mode === 'audit' ? env.NEXUS_AUDIT_RUN + '/frontend-env' : undefined
  if (mode === 'audit' && (env.NEXUS_AUDIT_RUN !== fileURLToPath(new URL('../RUN/local-audit', import.meta.url))
      || process.cwd() !== env.NEXUS_AUDIT_RUN || env.ELECTRON === 'true' || env.VITE_DEV_LOOPBACK_PAIR !== 'true'
      || env.VITE_API_BASE_URL !== 'http://127.0.0.1:18081/api'
      || env.VITE_WS_URL !== 'http://127.0.0.1:18081/ws')) throw new Error('Audit requires preflight-validated loopback pair and RUN')
  const isElectron = mode === 'electron' || env.ELECTRON === 'true'
  if (command === 'build' && !isElectron) {
    resolvePublicBackendUrls(env.VITE_API_BASE_URL, env.VITE_WS_URL)
  }
  const resolveProxyTarget = (value, fallback) => {
    if (!value || value.startsWith('/')) {
      return fallback
    }
    return new URL(value).origin
  }

  const devUrls = command === 'serve' && !isElectron
    ? resolveDevBackendUrls(env.VITE_DEV_LOOPBACK_PAIR, env.VITE_API_BASE_URL, env.VITE_WS_URL) : null
  const apiTarget = devUrls?.serverBaseUrl ?? resolveProxyTarget(env.VITE_API_BASE_URL, 'http://127.0.0.1:8080')
  const wsTarget = devUrls?.serverBaseUrl ?? resolveProxyTarget(env.VITE_WS_URL, 'http://127.0.0.1:8080')

  return {
    envDir: auditEnvDir,
    cacheDir: mode === 'audit' ? env.NEXUS_AUDIT_RUN + '/cache/vite' : 'node_modules/.vite',
    plugins: [vue()],
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url))
      }
    },
    define: {
      global: 'globalThis',
      __IS_ELECTRON__: isElectron
    },
    server: {
      host: '127.0.0.1',
      port: mode === 'audit' ? 15173 : 5173,
      strictPort: true,
      proxy: {
        '/api': {
          target: apiTarget,
          changeOrigin: true,
          secure: false,
          configure: (proxy) => {
            proxy.on('error', (error, _req, _res) => {
              console.error('[vite-proxy:/api]', error.message)
            })
          }
        },
        '/ws': {
          target: wsTarget,
          changeOrigin: true,
          secure: false,
          ws: true,
          configure: (proxy) => {
            proxy.on('error', (error, _req, _res) => {
              console.error('[vite-proxy:/ws]', error.message)
            })
          }
        }
      }
    },
    base: isElectron ? './' : '/'
  }
})
