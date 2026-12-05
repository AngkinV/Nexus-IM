import { onScopeDispose, reactive, shallowRef, watch } from 'vue'
import { assetRequest } from '../utils/assetRequest.js'

// Each source/account selection owns its requests, image handlers and Blob URLs.
export function usePortraitImages({ getSources, getIdentity, serverBase }) {
  const images = shallowRef(new Map())
  const stop = watch(() => [getSources(), ...getIdentity()], ([sources, owner, token], _previous, onCleanup) => {
    const controller = new AbortController()
    const objectURLs = new Map()
    onCleanup(() => {
      controller.abort()
      for (const url of objectURLs.values()) URL.revokeObjectURL(url)
      objectURLs.clear()
      images.value = new Map()
    })

    const selected = new Map()
    for (const source of new Set(sources)) {
      const image = reactive({
        url: null,
        failed: false,
        onError: () => {
          if (controller.signal.aborted) return
          const url = objectURLs.get(source)
          if (url) {
            objectURLs.delete(source)
            URL.revokeObjectURL(url)
          }
          image.url = null
          image.failed = true
        }
      })
      selected.set(source, image)
      void (async () => {
        try {
          const request = assetRequest(source, serverBase, token)
          if (!request.headers.Authorization) {
            image.url = request.url
            return
          }
          if (owner == null) throw new Error('Sign in before loading private portraits')
          const response = await fetch(request.url, {
            headers: request.headers,
            signal: controller.signal,
            credentials: 'omit',
            redirect: 'error',
            cache: 'no-store'
          })
          if (controller.signal.aborted) return
          if (!response.ok) throw new Error(`Portrait request failed: ${response.status}`)
          const blob = await response.blob()
          if (controller.signal.aborted || image.failed) return
          const url = URL.createObjectURL(blob)
          objectURLs.set(source, url)
          image.url = url
        } catch {
          image.onError()
        }
      })()
    }
    images.value = selected
  }, { immediate: true, flush: 'sync' })
  onScopeDispose(stop)
  return images
}
