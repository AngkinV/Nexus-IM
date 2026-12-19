import axios from 'axios'
import { API_BASE_URL } from './runtimeConfig'
import { agentData, agentOwnerId } from './agentApi'

const terminalClient = axios.create({
  baseURL: API_BASE_URL,
  headers: { 'Content-Type': 'application/json' }
})

function authConfig(signal) {
  const token = localStorage.getItem('token')
  if (!token || !agentOwnerId()) {
    throw Object.assign(new Error('Terminal sign-in required'), { code: 'TERMINAL_AUTH_REQUIRED' })
  }
  return {
    headers: { Authorization: `Bearer ${token}` },
    ...(signal ? { signal } : {})
  }
}

export const terminalAPI = {
  listHosts: ({ signal } = {}) => terminalClient.get('/terminal/hosts', authConfig(signal)),
  listTargets: ({ signal } = {}) => terminalClient.get('/terminal/targets', authConfig(signal)),
  getTarget: (targetId, { signal } = {}) =>
    terminalClient.get(`/terminal/targets/${encodeURIComponent(targetId)}`, authConfig(signal)),
  getTargetEvents: (targetId, { hostEpoch, instanceId, targetGeneration, cursor = '', limit = 50, signal }) =>
    terminalClient.get(`/terminal/targets/${encodeURIComponent(targetId)}/events`, {
      ...authConfig(signal),
      params: { hostEpoch, instanceId, targetGeneration, cursor, limit }
    })
}

export { agentData as terminalData }
