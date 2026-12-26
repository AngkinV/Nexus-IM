// A paint barrier, not a request-success timer. Callers still prove account,
// navigation ownership and component readiness before revealing the new canvas.
export function creationPaintBarrier({ env = globalThis, signal, minimum = 200 } = {}) {
  let firstVisiblePaintAt = null
  const clock = () => (env.performance || globalThis.performance).now()
  const cancelled = () => signal?.aborted
  const abortError = () => Object.assign(new Error('Creation intent changed'), { name: 'AbortError' })
  function visible() {
    if (cancelled()) return Promise.reject(abortError())
    const doc = env.document
    if (!doc?.hidden) return Promise.resolve()
    return new Promise((resolve, reject) => {
      const finish = () => { doc.removeEventListener('visibilitychange', change); signal?.removeEventListener('abort', abort) }
      const change = () => { if (!doc.hidden) { finish(); resolve() } }
      const abort = () => { finish(); reject(abortError()) }
      doc.addEventListener('visibilitychange', change); signal?.addEventListener('abort', abort, { once: true })
    })
  }
  async function frame() {
    await visible()
    if (cancelled()) throw abortError()
    // The Node custom renderer has no paint surface. Browser verification uses
    // real rAF; this fallback makes no assertion about a visual frame.
    if (typeof env.requestAnimationFrame !== 'function') return
    await new Promise((resolve, reject) => {
      const abort = () => { env.cancelAnimationFrame(id); reject(abortError()) }
      const id = env.requestAnimationFrame(() => { signal?.removeEventListener('abort', abort); resolve() })
      signal?.addEventListener('abort', abort, { once: true })
    })
  }
  const painted = async () => {
    await frame(); await frame()
    if (cancelled()) throw abortError()
    // The second frame runs after the first frame that could display the overlay.
    // Starting here conservatively counts only time after a visible paint opportunity.
    firstVisiblePaintAt ??= clock()
  }
  async function reveal() {
    if (firstVisiblePaintAt === null) await painted()
    const remaining = Math.max(0, minimum - (clock() - firstVisiblePaintAt))
    if (remaining) await new Promise((resolve, reject) => {
      const schedule = env.setTimeout || setTimeout
      const cancel = env.clearTimeout || clearTimeout
      let id
      const abort = () => { cancel(id); reject(abortError()) }
      id = schedule(() => { signal?.removeEventListener('abort', abort); resolve() }, remaining)
      signal?.addEventListener('abort', abort, { once: true })
      if (cancelled()) abort()
    })
    await painted()
  }
  return { painted, reveal }
}
