import test from 'node:test'
import assert from 'node:assert/strict'
import { characterPortrait, portraitIsPrivate, portraitSource } from './rolePortrait.js'

const id = '00000000-0000-0000-0000-000000000000'

test('only a stored private portrait route is accepted for rendering', () => {
  assert.equal(portraitSource({ portraitUrl: `/api/companion/user-assets/file/portrait/${id}` }), `/api/companion/user-assets/file/portrait/${id}`)
  assert.equal(portraitSource({ portraitUrl: `  /api/companion/user-assets/file/portrait/${id}  ` }), `/api/companion/user-assets/file/portrait/${id}`)
  for (const refused of [
    '/portraits/portrait-1.svg', '/portraits/portrait-2.svg', '/portraits/portrait-3.svg', '/portraits/face.png',
    'https://example.invalid/a.png', '/portraits/../secret.svg', '/portraits/a/b.svg', 'javascript:alert(1)',
    `/api/companion/user-assets/file/model/${id}`, `/api/companion/user-assets/file/portrait/${id}/../other`,
    `/api/companion/user-assets/file/portrait/${id}?download=1`, `/api/companion/user-assets/file/portrait/${id}%2Fother`,
    '/api/companion/user-assets/file/portrait/not-an-id', '', '   ', null, undefined, 42
  ]) {
    assert.equal(portraitSource({ portraitUrl: refused }), null, String(refused))
  }
})

test('missing and legacy portraits stay empty for every character id', () => {
  assert.equal(characterPortrait(null), null)
  for (const roleId of [1, 2, 3, 41, 0]) {
    assert.equal(characterPortrait({ id: roleId }), null)
    assert.equal(characterPortrait({ id: roleId, portraitUrl: '/portraits/portrait-3.svg' }), null)
    assert.equal(characterPortrait({ id: roleId, portraitUrl: 'https://example.invalid/a.png' }), null)
    assert.equal(characterPortrait({ id: roleId, portraitUrl: `/api/companion/user-assets/file/portrait/${id}` }), `/api/companion/user-assets/file/portrait/${id}`)
  }
})

test('private portrait list entries require an exact string route', () => {
  assert.equal(portraitIsPrivate(`/api/companion/user-assets/file/portrait/${id}`), true)
  for (const refused of ['/portraits/portrait-1.svg', `https://example.invalid/api/companion/user-assets/file/portrait/${id}`,
    `/api/companion/user-assets/file/portrait/${id}/../other`, null, undefined, 42]) {
    assert.equal(portraitIsPrivate(refused), false)
  }
})
