/** The uploaded picture chosen for a character when no 3D model is on stage. */
const OWN_PORTRAIT = /^\/api\/companion\/user-assets\/file\/portrait\/[a-f0-9-]{36}$/

/** A reference this client is willing to render; null for anything else. */
export function portraitSource(character) {
  const url = typeof character?.portraitUrl === 'string' ? character.portraitUrl.trim() : ''
  if (OWN_PORTRAIT.test(url)) return url
  return null
}

/** No assigned upload means no portrait, regardless of the character's id. */
export function characterPortrait(character) {
  return portraitSource(character)
}

/** Whether a portrait reference has to be fetched with the account's own credentials. */
export function portraitIsPrivate(url) {
  return typeof url === 'string' && OWN_PORTRAIT.test(url)
}
