import test from 'node:test'
import assert from 'node:assert/strict'
import { validateRevisionPage } from './revisionPaging.mjs'
const page = { revision: '9007199254740993', messages: [], chats: [], contacts: [], removedChatIds: [], removedContactIds: [], complete: true, nextCursor: null }
test('revision validation preserves BIGINT strings', () => assert.equal(validateRevisionPage(page).revision, '9007199254740993'))
test('unfinished page must make progress', () => assert.throws(() => validateRevisionPage({ ...page, complete: false, nextCursor: 'same' }, 'same')))
test('final watermark must not carry another cursor', () => assert.throws(() => validateRevisionPage({ ...page, nextCursor: 'next' })))
