import assert from 'node:assert/strict'
import { test } from 'node:test'
import { resolveDevBackendUrls } from './devBackendUrls.mjs'

test('DEV default ignores production variables without explicit opt-in', () => {
  assert.equal(resolveDevBackendUrls(undefined,'https://unused.invalid/api','https://unused.invalid/ws').serverBaseUrl,'http://127.0.0.1:8080')
})
test('isolated loopback API, SockJS and assets share exact origin', () => {
  assert.deepEqual(resolveDevBackendUrls('true','http://127.0.0.1:18081/api','http://127.0.0.1:18081/ws'), {
    apiBaseUrl:'http://127.0.0.1:18081/api',wsUrl:'http://127.0.0.1:18081/ws',serverBaseUrl:'http://127.0.0.1:18081'
  })
})
test('opt-in cannot fallback or accept ambiguous/public/credentialed pairs', () => {
  for(const [api,ws] of [
    [undefined,undefined],['http://127.0.0.1:18081/api',undefined],
    ['http://public.invalid/api','http://public.invalid/ws'],
    ['http://127.0.0.1:18081/api','http://127.0.0.1:8080/ws'],
    ['http://localhost:18081/api','http://127.0.0.1:18081/ws'],
    ['http://u:p@127.0.0.1:18081/api','http://127.0.0.1:18081/ws'],
    ['http://127.0.0.1:18081/api?x=1','http://127.0.0.1:18081/ws'],
    ['http://127.0.0.1:18081/api/','http://127.0.0.1:18081/ws'],
    ['http://127.0.0.1:18081/wrong','http://127.0.0.1:18081/ws'],
    ['http://127.0.0.1:18081/api','ws://127.0.0.1:18081/ws']
  ]) assert.throws(()=>resolveDevBackendUrls('true',api,ws))
  assert.throws(()=>resolveDevBackendUrls('yes'))
})
