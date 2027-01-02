import { computed, ref } from 'vue'
import {
  ANDROID_APK_UPDATE_EVENT,
  cancelAndroidApkUpdate,
  consumeAndroidApkUpdateState,
  isAndroidApkUpdateSupported,
  startAndroidApkUpdate,
  type AndroidApkUpdateState,
} from '@/services/android-apk-update'
import { formatBytes } from '@/services/format'

/**
 * A-U2：Android 应用内更新，对齐 useWindowsUpdate 的语义：
 * 共享单例状态、事件推送 + 300ms 轮询兜底、阶段文案与 percent/detail，
 * 供 useAppUpdateFlow 与 UpdateModal 复用。
 */
const progress = ref<AndroidApkUpdateState>({ stage: 'idle' })
const installing = ref(false)
let eventBound = false
let pollTimer: number | undefined

const percent = computed(() => {
  const value = progress.value.percent
  return typeof value === 'number' ? value : -1
})
const stageLabel = computed(() => ({
  downloading: '正在下载更新…',
  verifying: '正在校验更新包…',
  installing: '正在安装更新，请在系统安装器中确认…',
  success: '更新完成',
  error: '更新失败',
} as Record<string, string>)[String(progress.value.stage || '')] || '正在准备更新…')
const detail = computed(() => {
  const total = progress.value.total
  if (!progress.value.downloaded) return ''
  return total ? `${formatBytes(progress.value.downloaded)} / ${formatBytes(total)}` : `${formatBytes(progress.value.downloaded)}`
})
const errorText = computed(() => (progress.value.stage === 'error' ? progress.value.error || '更新失败' : ''))
// 仅下载/校验阶段可取消；进入 installing 后系统安装器已拉起，取消没有意义。
const canCancel = computed(() => installing.value && ['downloading', 'verifying'].includes(String(progress.value.stage || '')))

function applyState(value: AndroidApkUpdateState) {
  if (!value || typeof value !== 'object' || !value.stage) return
  progress.value = value
  if (value.stage === 'error' || value.stage === 'success' || value.stage === 'idle') {
    installing.value = false
    stopPolling()
  }
}

function handleEvent(event: Event) {
  const detail = (event as CustomEvent<unknown>).detail
  if (detail && typeof detail === 'object') applyState(detail as AndroidApkUpdateState)
}

function startPolling() {
  stopPolling()
  pollTimer = window.setInterval(() => {
    const state = consumeAndroidApkUpdateState()
    if (state) applyState(state)
  }, 300)
}

function stopPolling() {
  if (pollTimer !== undefined) {
    window.clearInterval(pollTimer)
    pollTimer = undefined
  }
}

function bindOnce() {
  if (eventBound) return
  eventBound = true
  window.addEventListener(ANDROID_APK_UPDATE_EVENT, handleEvent)
}

/** 校验下载地址并启动原生下载/校验/安装链路；失败时抛错由调用方展示。 */
export async function installAndroidApkUpdate(url: string | undefined): Promise<void> {
  if (!url) throw new Error('未找到可用的 APK 下载地址')
  if (!isAndroidApkUpdateSupported()) throw new Error('当前构建不支持应用内更新')
  bindOnce()
  if (installing.value) throw new Error('更新正在进行中，请稍候')
  installing.value = true
  progress.value = { stage: 'downloading', downloaded: 0, percent: 0 }
  startPolling()
  try {
    startAndroidApkUpdate(url)
  } catch (cause) {
    stopPolling()
    installing.value = false
    progress.value = { stage: 'idle' }
    throw cause
  }
}

/** 取消正在下载的更新包；原生侧会中断连接并推送 idle 状态，这里只负责转发请求。 */
export async function cancelAndroidApkDownload(): Promise<void> {
  if (!installing.value) return
  if (!cancelAndroidApkUpdate()) throw new Error('当前版本不支持取消更新')
}

export function useApkUpdate() {
  return { progress, installing, percent, stageLabel, detail, errorText, canCancel, install: installAndroidApkUpdate, cancel: cancelAndroidApkDownload }
}
