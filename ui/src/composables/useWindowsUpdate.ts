import { computed, ref } from 'vue'
import type { AppUpdateInfo } from '@/types/api'
import { invokeWindowsUpdater } from '@/services/windows-updater'

export type NativeUpdateProgress = {
  stage?: string
  version?: string
  downloaded?: number
  total?: number | null
  percent?: number
  error?: string
}

const NATIVE_CHECK_CACHE_MS = 60_000
const progress = ref<NativeUpdateProgress>({ stage: 'idle' })
const installing = ref(false)
let pollTimer: number | undefined
let inFlight: Promise<AppUpdateInfo> | null = null
let lastResult: AppUpdateInfo | null = null
let lastCheckAt = 0

const percent = computed(() => (typeof progress.value.percent === 'number' ? progress.value.percent : -1))
// 只有下载阶段能取消：一旦进入 installing（已拉起安装器/准备退出），取消不再生效。
const canCancel = computed(() => installing.value && String(progress.value.stage || '') !== 'installing')
const stageLabel = computed(() => ({
  downloading: '正在下载更新…',
  verifying: '正在校验更新包…',
  installing: '正在安装更新，应用即将重启…',
  error: '更新失败',
} as Record<string, string>)[String(progress.value.stage || '')] || '正在准备更新…')

async function poll() {
  try {
    const value = await invokeWindowsUpdater<NativeUpdateProgress>('get_update_progress')
    if (value && typeof value === 'object') progress.value = value
  } catch { /* 忽略单次轮询失败 */ }
}

function startPolling() {
  stopPolling()
  void poll()
  pollTimer = window.setInterval(() => { void poll() }, 300)
}

function stopPolling() {
  if (pollTimer !== undefined) {
    window.clearInterval(pollTimer)
    pollTimer = undefined
  }
}

// 检查结果缓存 60 秒，并合并进行中的请求；启动弹窗与设置页共用同一份缓存。
export function nativeCheckUpdate(force = false): Promise<AppUpdateInfo> {
  if (!force && lastResult && Date.now() - lastCheckAt < NATIVE_CHECK_CACHE_MS) return Promise.resolve(lastResult)
  if (inFlight) return inFlight
  const request = invokeWindowsUpdater<AppUpdateInfo>('check_app_update', { force })
    .then(result => {
      lastResult = result
      lastCheckAt = Date.now()
      return result
    })
    .finally(() => { if (inFlight === request) inFlight = null })
  inFlight = request
  return request
}

export async function installNativeUpdate(): Promise<void> {
  if (installing.value) throw new Error('更新正在进行中，请稍候')
  installing.value = true
  progress.value = { stage: 'downloading', downloaded: 0, total: null, percent: 0 }
  startPolling()
  try {
    // Rust 侧返回 false 表示下载阶段被用户取消：复位进度，弹窗回到可重试状态。
    const completed = await invokeWindowsUpdater<boolean>('install_app_update')
    if (completed === false) progress.value = { stage: 'idle' }
  } catch (cause) {
    stopPolling()
    progress.value = { stage: 'idle' }
    throw cause
  } finally {
    stopPolling()
    installing.value = false
  }
}

/** 请求取消正在进行的下载；实际中止由 Rust 侧完成，install 的 Promise 随后以 false 结束。 */
export async function cancelNativeUpdate(): Promise<void> {
  if (!installing.value) return
  await invokeWindowsUpdater<boolean>('cancel_app_update')
}

export function useWindowsUpdate() {
  return { progress, installing, percent, stageLabel, canCancel, check: nativeCheckUpdate, install: installNativeUpdate, cancel: cancelNativeUpdate }
}
