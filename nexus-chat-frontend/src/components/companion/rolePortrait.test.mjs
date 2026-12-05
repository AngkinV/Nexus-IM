import test from 'node:test'
import assert from 'node:assert/strict'
import { BUILT_IN_PORTRAITS, characterPortrait, portraitIsPrivate, portraitSource } from './rolePortrait.js'

const id = '00000000-0000-0000-0000-000000000000'

test('a stored portrait is used only when it is a reference this client can render', () => {
  assert.equal(portraitSource({ portraitUrl: `/api/companion/user-assets/file/portrait/${id}` }), `/api/companion/user-assets/file/portrait/${id}`)
  assert.equal(portraitSource({ portraitUrl: '/portraits/portrait-2.svg' }), '/portraits/portrait-2.svg')
  for (const refused of [
    'https://example.invalid/a.png', '/portraits/../secret.svg', '/portraits/a/b.svg', 'javascript:alert(1)',
    `/api/companion/user-assets/file/model/${id}`, `/api/companion/user-assets/file/portrait/${id}/../other`,
    '/api/companion/user-assets/file/portrait/not-an-id', '', '   ', null, undefined, 42
  ]) {
    assert.equal(portraitSource({ portraitUrl: refused }), null, String(refused))
  }
})

test('a character with no stored portrait gets a built-in one, the same one every time', () => {
  assert.equal(characterPortrait(null), null)
  for (const roleId of [1, 2, 3, 41, 0]) {
    const first = characterPortrait({ id: roleId })
    assert.ok(BUILT_IN_PORTRAITS.includes(first))
    assert.equal(characterPortrait({ id: roleId }), first)
  }
  // A stored portrait wins over the built-in fallback.
  assert.equal(characterPortrait({ id: 7, portraitUrl: '/portraits/portrait-3.svg' }), '/portraits/portrait-3.svg')
})

test('only an uploaded portrait is private, so only it needs the account credential', () => {
  assert.equal(portraitIsPrivate(`/api/companion/user-assets/file/portrait/${id}`), true)
  assert.equal(portraitIsPrivate('/portraits/portrait-1.svg'), false)
  assert.equal(portraitIsPrivate(null), false)
})
