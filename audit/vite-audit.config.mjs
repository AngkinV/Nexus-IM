// Operator copies this managed file to RUN/local-audit/vite.config.mjs.
// Vite 5's bundled-config temporary file is then also confined to RUN.
import { fileURLToPath } from 'node:url'
const here = fileURLToPath(new URL('.', import.meta.url))
if (here !== process.env.NEXUS_AUDIT_RUN + '/') throw new Error('Audit Vite config must be copied into validated RUN')
const { default: config } = await import(new URL('../../nexus-chat-frontend/vite.config.js', import.meta.url).href)
export default config
