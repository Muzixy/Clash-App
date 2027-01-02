import type { AppUpdateInfo } from '@/types/api'
import { runtime } from '@/services/runtime'

type TauriCore = { invoke<T>(command: string, args?: Record<string, unknown>): Promise<T> }
declare global {
  interface Window { __TAURI_INTERNALS__?: TauriCore }
}

export type WindowsUpdaterCommand = 'check_app_update' | 'install_app_update' | 'cancel_app_update' | 'get_update_progress' | 'get_app_version' | 'get_autostart_enabled' | 'set_autostart_enabled' | 'open_external_url'

export function invokeWindowsUpdater<T>(command: WindowsUpdaterCommand, args: Record<string, unknown> = {}): Promise<T> {
  if (runtime.value.platform !== 'windows') return Promise.reject(new Error('Windows 更新器仅适用于 Windows 桌面版'))
  const invoke = window.__TAURI_INTERNALS__?.invoke as TauriCore['invoke'] | undefined
  if (!invoke) return Promise.reject(new Error('Windows 桌面更新器不可用'))
  return invoke<T>(command, args)
}

export async function checkWindowsAppUpdate(force = false): Promise<AppUpdateInfo> {
  return invokeWindowsUpdater<AppUpdateInfo>('check_app_update', { force })
}
