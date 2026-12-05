import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { TREE, validateAuditEnvironment, inspectAuditPaths, requireAuditNodeRuntime } from './preflight.mjs'

// Deterministic synthetic input, not operational credentials or an env file.
function fixture() {
  const run=resolve(TREE,'RUN/local-audit')
  const e={ NEXUS_AUDIT_RUN:run,NEXUS_AUDIT_ISOLATED_ENDPOINTS_CONFIRMED:'true',
    NEXUS_AUDIT_DB_PORT:'13306',NEXUS_AUDIT_DB_NAME:'nexus_audit_synthetic',NEXUS_AUDIT_DB_USER:'nexus_audit_synthetic',
    NEXUS_AUDIT_DB_PASSWORD:'synthetic-only',NEXUS_AUDIT_REDIS_PORT:'16379',
    NEXUS_AUDIT_MODE:'true',USE_REAL_MODEL:'true',SERVICE_PORT:'18100',
    JAVA_INTERNAL_BASE_URL:'http://127.0.0.1:18081/internal/agent',EXPECTED_CALLER:'nexus-chat-backend',REDIS_URL:'redis://127.0.0.1:16379/2',
    VITE_DEV_LOOPBACK_PAIR:'true',VITE_API_BASE_URL:'http://127.0.0.1:18081/api',VITE_WS_URL:'http://127.0.0.1:18081/ws',
    NEXUS_AUDIT_JAVA_BIN:'/synthetic/java',NEXUS_AUDIT_JAR:run+'/app.jar',NEXUS_AUDIT_PYTHON_BIN:TREE+'/audit-python/bin/python' }
  for(const [i,k] of ['NEXUS_AUDIT_JWT_SECRET','NEXUS_AUDIT_CRYPTO_SECRET','JAVA_INTERNAL_TOKEN','INTERNAL_SIGNING_SECRET'].entries()) e[k]=`synthetic-fixture-${i}`.padEnd(80,'_')
  for(const [k,p] of Object.entries({CHROMA_PERSIST_DIR:'data/chroma',CHECKPOINT_PATH:'data/checkpoints.sqlite',TMPDIR:'tmp',XDG_CACHE_HOME:'cache',PYTHONPYCACHEPREFIX:'cache/pycache',HF_HOME:'cache/huggingface',SENTENCE_TRANSFORMERS_HOME:'cache/sentence-transformers',HOME:'home'}))e[k]=run+'/'+p
  return e
}
test('audit runtime requires Node 24 without imposing it on pure imported tests',()=>{
  assert.equal(requireAuditNodeRuntime('24.21.0'),true)
  assert.equal(requireAuditNodeRuntime('26.0.0'),true)
  for(const version of ['18.20.0','20.11.0','22.7.0','invalid']) assert.throws(()=>requireAuditNodeRuntime(version),/Node 24/)
})

test('pure preflight validates synthetic isolation without IO',()=>{
  const e=fixture(); assert.equal(validateAuditEnvironment(e,TREE,e.NEXUS_AUDIT_RUN).run,e.NEXUS_AUDIT_RUN)
})
test('missing and dangerous targets fail closed with redacted errors',()=>{
  for(const [k,v] of [['NEXUS_AUDIT_DB_NAME','nexus_chat'],['NEXUS_AUDIT_DB_PORT','3306'],['NEXUS_AUDIT_REDIS_PORT','6379'],['REDIS_URL','redis://127.0.0.1:6379/2'],['VITE_WS_URL','http://127.0.0.1:8080/ws'],['CHECKPOINT_PATH','/outside/checkpoint'],['USE_REAL_MODEL','false'],['SPRING_DATASOURCE_URL','sensitive-override'],['OPENAI_API_KEY','sensitive-provider'],['NEXUS_AUDIT_JWT_SECRET','']]) {
    const e={...fixture(),[k]:v}
    assert.throws(()=>validateAuditEnvironment(e,TREE,e.NEXUS_AUDIT_RUN),err=>err.message.startsWith('Audit preflight rejected:')&&!err.message.includes('sensitive-'))
  }
  const e=fixture();assert.throws(()=>validateAuditEnvironment(e,TREE,TREE),/CWD/)
})
test('metadata preflight contains no network/spawn/write APIs',()=>{
  const code=readFileSync(new URL('./preflight.mjs',import.meta.url),'utf8')
  assert.doesNotMatch(code,/from ['"]node:(?:net|http|https|child_process)['"]|writeFile|mkdirSync|fetch\(/)
  // Invalid environment must reject before even injected metadata access.
  let reads=0
  const io={existsSync:()=>{reads++;throw Error('must not touch')},lstatSync:()=>{reads++;throw Error('must not touch')}}
  assert.throws(()=>inspectAuditPaths({},io));assert.equal(reads,0)
})
test('synthetic metadata rejects symlinks and dotenv without resource reads',()=>{
  const e=fixture(), run=e.NEXUS_AUDIT_RUN
  const io={
    existsSync:p=>!p.includes('/.env'),
    lstatSync:p=>({isSymbolicLink:()=>false,isDirectory:()=>!p.endsWith('.jar'),isFile:()=>p.endsWith('.jar')})
  }
  assert.equal(inspectAuditPaths(e,io,run),true)
  assert.throws(()=>inspectAuditPaths(e,{...io,lstatSync:p=>({...io.lstatSync(p),isSymbolicLink:()=>p===run+'/cache'})},run),/symlink/)
  assert.throws(()=>inspectAuditPaths(e,{...io,existsSync:p=>p===run+'/.env'||io.existsSync(p)},run),/dotenv/)
})

test('schema contains JDBC/entity dependencies and no quota zero seeding',()=>{
  const sql=readFileSync(new URL('../nexus-chat-backend/src/main/resources/schema_full.sql',import.meta.url),'utf8')
  for(const table of ['message_pipeline_clock','user_asset_owner_ledger','user_asset_journal','workspace_quota_ledger','workspace_source_journal','agent_workspace','agent_workspace_upload','agent_run','agent_scope_binding','agent_scope_grant','agent_mcp_servers','companion_skills','tavern_sessions'])assert.ok(sql.includes('CREATE TABLE IF NOT EXISTS '+table+' ('),table)
  for(const col of ['client_request_id','client_request_fingerprint','ingestion_attempt','ingestion_token','ingestion_deadline','ingestion_retry_at','file_id','uploader_id','expires_at'])assert.ok(sql.includes(col),col)
  assert.match(sql,/Historical file_id mapping required/)
  assert.doesNotMatch(sql,/INSERT[^;]*public_storage_ledger[^;]*VALUES\s*\(1,\s*0\)/i)
  assert.match(sql,/idx_messages_client_msg_id \(client_message_id\)/)
  assert.match(sql,/ix_messages_sender_request ON messages\(sender_id,client_request_id\)/)
})
