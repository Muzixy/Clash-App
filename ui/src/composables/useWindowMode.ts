import { computed, onMounted, ref } from 'vue'
import { t } from '@/services/i18n'

type TauriCore = { invoke<T>(command: string, args?: Record<string, unknown>): Promise<T> }
declare global {
  interface Window { __TAURI_INTERNALS__?: TauriCore }
}

type WindowModeState = { compact: boolean; supported: boolean }

const supported = ref(false)
const compact = ref(false)
const busy = ref(false)
const error = ref('')

const label = computed(() => t(
  compact.value ? '点击进入完整界面（桌面端）' : '点击进入精简界面（移动端）',
))

let initialized = false
let listening = false

function onModeChanged(event: Event) {
  const detail = (event as CustomEvent<boolean>).detail
  if (typeof detail === 'boolean') compact.value = detail
}

/** 宿主不支持窗口模式命令时（浏览器 / Android / fnOS）自动保持隐藏。 */
async function initialize() {
  if (initialized) return
  initialized = true
  const invoke = window.__TAURI_INTERNALS__?.invoke
  if (!invoke) return
  try {
    const state = await invoke<WindowModeState>('get_window_mode')
    supported.value = Boolean(state?.supported)
    compact.value = Boolean(state?.compact)
  } catch {
    supported.value = false
  }
  if (!listening) {
    listening = true
    window.addEventListener('clash-window-mode-changed', onModeChanged)
  }
}

async function toggleWindowMode() {
  const invoke = window.__TAURI_INTERNALS__?.invoke
  if (!invoke || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const state = await invoke<WindowModeState>('toggle_window_mode')
    supported.value = true
    compact.value = Boolean(state?.compact)
  } catch (cause) {
    error.value = cause instanceof Error ? cause.message : String(cause)
  } finally {
    busy.value = false
  }
}

export function useWindowMode() {
  onMounted(() => { void initialize() })
  return { supported, compact, busy, error, label, initialize, toggleWindowMode }
}
