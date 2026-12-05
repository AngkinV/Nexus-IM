import { existsSync, lstatSync, realpathSync } from 'node:fs'
import { dirname, isAbsolute, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

export const TREE = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const fail = name => { throw new Error(`Audit preflight rejected: ${name}`) }
const required = (env, name) => {
  if (typeof env[name] !== 'string' || !env[name].trim()) fail(name)
  return env[name]
}
// Audit Vite uses ESM syntax detection for the source .js configuration.
// Runtime metadata only; importing this module for pure tests remains portable.
export function requireAuditNodeRuntime(version = process.versions.node) {
  const match = /^(\d+)\.\d+\.\d+(?:[-+].*)?$/.exec(String(version))
  if (!match || Number(match[1]) < 24) fail('Node 24+ required for audit startup')
  return true
}

// Pure validation: errors identify keys only, never their values.
export function validateAuditEnvironment(env, tree = TREE, cwd = process.cwd()) {
  const run = resolve(tree, 'RUN/local-audit')
  const exact = (name, value) => { if (env[name] !== value) fail(name) }
  exact('NEXUS_AUDIT_RUN', run)
  if (cwd !== run) fail('CWD must be RUN/local-audit')
  exact('NEXUS_AUDIT_ISOLATED_ENDPOINTS_CONFIRMED', 'true')
  if (!/^nexus_audit_[A-Za-z0-9_]+$/.test(required(env, 'NEXUS_AUDIT_DB_NAME'))) fail('NEXUS_AUDIT_DB_NAME')
  if (!/^nexus_audit_[A-Za-z0-9_]+$/.test(required(env, 'NEXUS_AUDIT_DB_USER'))) fail('NEXUS_AUDIT_DB_USER')
  for (const name of ['NEXUS_AUDIT_DB_PORT', 'NEXUS_AUDIT_REDIS_PORT']) {
    const value = required(env, name)
    if (!/^\d+$/.test(value) || Number(value) < 1024 || Number(value) > 65535
        || [3306,6379,8080,8100,15173,18081,18100].includes(Number(value))) fail(name)
  }
  if (env.NEXUS_AUDIT_DB_PORT === env.NEXUS_AUDIT_REDIS_PORT) fail('endpoint port collision')
  required(env, 'NEXUS_AUDIT_DB_PASSWORD')
  for (const name of ['NEXUS_AUDIT_JWT_SECRET','NEXUS_AUDIT_CRYPTO_SECRET','JAVA_INTERNAL_TOKEN','INTERNAL_SIGNING_SECRET']) {
    const value = required(env, name)
    if (Buffer.byteLength(value) < (name === 'NEXUS_AUDIT_JWT_SECRET' ? 64 : 32) || /change.?me|dev.internal|dev.signing|\$\{|\{\{/i.test(value)) fail(name)
  }
  const secrets = ['NEXUS_AUDIT_JWT_SECRET','NEXUS_AUDIT_CRYPTO_SECRET','JAVA_INTERNAL_TOKEN','INTERNAL_SIGNING_SECRET'].map(k=>env[k])
  if (new Set(secrets).size !== secrets.length) fail('audit secrets must be distinct')
  // MCP encryption is optional: absence remains genuinely unavailable.
  if (env.NEXUS_AUDIT_MCP_CREDENTIAL_KEY && (!/^[A-Za-z0-9+/]{43}=$/.test(env.NEXUS_AUDIT_MCP_CREDENTIAL_KEY)
      || Buffer.from(env.NEXUS_AUDIT_MCP_CREDENTIAL_KEY,'base64').length !== 32)) fail('NEXUS_AUDIT_MCP_CREDENTIAL_KEY')
  exact('NEXUS_AUDIT_MODE','true')
  exact('USE_REAL_MODEL','true')
  exact('SERVICE_PORT','18100')
  exact('JAVA_INTERNAL_BASE_URL','http://127.0.0.1:18081/internal/agent')
  exact('EXPECTED_CALLER','nexus-chat-backend')
  exact('REDIS_URL',`redis://127.0.0.1:${env.NEXUS_AUDIT_REDIS_PORT}/2`)
  // This initial audit supports only an unauthenticated isolated Redis. Do not
  // silently lose authentication between Java memory and Python.
  if (env.NEXUS_AUDIT_REDIS_USER || env.NEXUS_AUDIT_REDIS_PASSWORD) fail('Redis auth requires a separately reviewed paired URL')
  exact('VITE_DEV_LOOPBACK_PAIR','true')
  exact('VITE_API_BASE_URL','http://127.0.0.1:18081/api')
  exact('VITE_WS_URL','http://127.0.0.1:18081/ws')
  const paths = { CHROMA_PERSIST_DIR:'data/chroma', CHECKPOINT_PATH:'data/checkpoints.sqlite',
    TMPDIR:'tmp', XDG_CACHE_HOME:'cache', PYTHONPYCACHEPREFIX:'cache/pycache',
    HF_HOME:'cache/huggingface', SENTENCE_TRANSFORMERS_HOME:'cache/sentence-transformers', HOME:'home' }
  for (const [key, suffix] of Object.entries(paths)) exact(key,resolve(run,suffix))
  for (const key of Object.keys(env)) {
    if (/^(SPRING_|SERVER_|CORS_|JWT_|AGENT_|COMPANION_|NEXUS_(?!AUDIT_)|MAIL_|JAVA_TOOL_OPTIONS$|JDK_JAVA_OPTIONS$|_JAVA_OPTIONS$|NODE_OPTIONS$|PYTHONPATH$|ELECTRON$)/i.test(key)
        || key.includes('.')) fail('ambient configuration override')
    if (/(API_KEY|EMB_API_KEY|MAIL_PASSWORD|SMTP|OTEL_EXPORTER|EMBEDDING_PROVIDER|MCP_EXTERNAL_SERVERS)/i.test(key) && env[key]) fail('model/mail/exporter configuration not authorized')
  }
  required(env,'NEXUS_AUDIT_JAVA_BIN')
  if (!isAbsolute(env.NEXUS_AUDIT_JAVA_BIN)) fail('NEXUS_AUDIT_JAVA_BIN')
  for(const key of ['NEXUS_AUDIT_JAR','NEXUS_AUDIT_PYTHON_BIN']) {
    const p=required(env,key), r=relative(tree,p)
    if (!isAbsolute(p) || r.startsWith('..'+sep) || r==='..' || isAbsolute(r)) fail(key)
  }
  if (!env.NEXUS_AUDIT_JAR.startsWith(run+sep) || !env.NEXUS_AUDIT_JAR.endsWith('.jar')) fail('NEXUS_AUDIT_JAR')
  return { run, paths: Object.values(paths).map(p=>resolve(run,p)) }
}

// Metadata only. No config/credential/resource contents, no network, spawn,
// import of application code, installation, mkdir, or SQL.
export function inspectAuditPaths(env, io = { existsSync, lstatSync, realpathSync }, cwd = process.cwd()) {
  const {run,paths}=validateAuditEnvironment(env, TREE, cwd)
  const inside = p => {
    const r=relative(TREE,p)
    if (r==='..'||r.startsWith('..'+sep)||isAbsolute(r)) fail('path outside tree')
    let current=TREE
    for(const part of r.split(sep).filter(Boolean)) {
      current=resolve(current,part)
      if(io.existsSync(current) && io.lstatSync(current).isSymbolicLink()) fail('symlink path')
    }
  }
  for(const p of [run,...paths,resolve(run,'uploads/agent-kb'),resolve(run,'storage/workspace-locks'),
    resolve(run,'assets/models'),resolve(run,'assets/motions'),resolve(run,'frontend-env'),resolve(run,'logs'),env.NEXUS_AUDIT_JAR,env.NEXUS_AUDIT_PYTHON_BIN]) inside(p)
  for(const p of [run,resolve(run,'tmp'),resolve(run,'logs'),resolve(run,'frontend-env')]) {
    if(!io.existsSync(p)||!io.lstatSync(p).isDirectory()) fail('required RUN directories absent')
  }
  for(const name of ['.env','.env.local','.env.audit','.env.audit.local']) {
    if(io.existsSync(resolve(run,name))||io.existsSync(resolve(run,'frontend-env',name))) fail('unexpected dotenv file')
  }
  if(!io.existsSync(env.NEXUS_AUDIT_JAR)||!io.lstatSync(env.NEXUS_AUDIT_JAR).isFile()) fail('audit JAR absent')
  if(!io.existsSync(env.NEXUS_AUDIT_PYTHON_BIN)) fail('audit Python interpreter absent')
  return true
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    requireAuditNodeRuntime()
    inspectAuditPaths(process.env)
    console.log('Audit static preflight OK; no connections or startup performed. Endpoint independence/schema correctness remain operator prerequisites.')
  } catch (error) {
    console.error(error.message.startsWith('Audit preflight rejected:') ? error.message : 'Audit preflight rejected: metadata check failed')
    process.exitCode=1
  }
}
