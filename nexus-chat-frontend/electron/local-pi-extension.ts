import type { ExtensionAPI } from '@earendil-works/pi-coding-agent'
import { attachPiMonitor } from './monitor.cjs'

export default function registerNexusPiMonitor(pi: ExtensionAPI): void {
  attachPiMonitor(pi)
}
