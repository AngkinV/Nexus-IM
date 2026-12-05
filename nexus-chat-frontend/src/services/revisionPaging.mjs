// Snapshot paging is intentionally separate from timestamp delta compatibility.
// Decimal strings avoid losing database BIGINT precision in JavaScript.
export function validateRevisionPage(page, previousCursor) {
  if (!page || !/^\d+$/.test(String(page.revision)) || !Array.isArray(page.messages) ||
      !Array.isArray(page.chats) || !Array.isArray(page.contacts) ||
      !Array.isArray(page.removedChatIds) || !Array.isArray(page.removedContactIds) ||
      typeof page.complete !== 'boolean') throw new Error('Invalid revision page')
  if (page.complete && page.nextCursor != null) throw new Error('Unexpected final cursor')
  if (!page.complete && (typeof page.nextCursor !== 'string' || !page.nextCursor || page.nextCursor === previousCursor)) {
    throw new Error('Non-progressing snapshot cursor')
  }
  return page
}
