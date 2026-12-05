/**
 * Which picture a character wears when no 3D model is on stage.
 *
 * The server decides what is bindable; this only reads what it stored. A role
 * with no stored portrait still gets a built-in one, chosen by her id so the
 * same character always looks the same — three built-ins ship with the app.
 */
export const BUILT_IN_PORTRAITS = ['/portraits/portrait-1.svg', '/portraits/portrait-2.svg', '/portraits/portrait-3.svg']

const OWN_PORTRAIT = /^\/api\/companion\/user-assets\/file\/portrait\/[a-f0-9-]{36}$/
const BUILT_IN = /^\/portraits\/[A-Za-z0-9._-]+$/

/** A reference this client is willing to render; null for anything else. */
export function portraitSource(character) {
  const url = typeof character?.portraitUrl === 'string' ? character.portraitUrl.trim() : ''
  if (OWN_PORTRAIT.test(url)) return url
  if (BUILT_IN.test(url) && !url.includes('..')) return url
  return null
}

/**
 * The picture to show for this character, or null when there is nothing to
 * show. An uploaded portrait wins over the built-in fallback; a character
 * wearing a 3D model is drawn by the stage, not by this.
 */
export function characterPortrait(character) {
  if (!character) return null
  return portraitSource(character) || BUILT_IN_PORTRAITS[Math.abs(Number(character.id) || 0) % BUILT_IN_PORTRAITS.length]
}

/** Whether a portrait reference has to be fetched with the account's own credentials. */
export function portraitIsPrivate(url) {
  return OWN_PORTRAIT.test(String(url || ''))
}
