import { runtime } from '@/services/runtime'

/**
 * A-U2：Android APK 更新桥接。
 * Kotlin 侧（ApkUpdateManager）通过 `clash-apk-update` 事件推送状态 JSON，
 * 前端同时每 300ms 轮询 consumeApkUpdateState() 兜底（与 SAF 导入同策略）。
 */
export type AndroidApkUpdateState = {
  stage: 'idle' | 'downloading' | 'verifying' | 'installing' | 'success' | 'error'
  downloaded?: number
  total?: number
  percent?: number
  error?: string
}

export const ANDROID_APK_UPDATE_EVENT = 'clash-apk-update'

type AndroidApkBridge = {
  startApkUpdate?: (url: string) => void
  cancelApkUpdate?: () => void
  consumeApkUpdateState?: () => string
}

export function androidApkBridge(): AndroidApkBridge | undefined {
  return (window as unknown as { ClashAndroid?: AndroidApkBridge }).ClashAndroid
}

export function isAndroidApkUpdateSupported(): boolean {
  if (runtime.value.platform !== 'android') return false
  const bridge = androidApkBridge()
  return Boolean(bridge?.startApkUpdate)
}

export function startAndroidApkUpdate(url: string): void {
  if (runtime.value.platform !== 'android') throw new Error('APK 更新仅在 Android 平台可用')
  const bridge = androidApkBridge()
  if (!bridge?.startApkUpdate) throw new Error('Android 更新通道尚未就绪')
  bridge.startApkUpdate(url)
}

/** 取消正在进行的 APK 下载；旧版壳未实现该桥接方法时返回 false。 */
export function cancelAndroidApkUpdate(): boolean {
  const bridge = androidApkBridge()
  if (!bridge?.cancelApkUpdate) return false
  bridge.cancelApkUpdate()
  return true
}

export function consumeAndroidApkUpdateState(): AndroidApkUpdateState | null {
  const raw = androidApkBridge()?.consumeApkUpdateState?.() || ''
  if (!raw) return null
  try {
    const parsed = JSON.parse(raw) as AndroidApkUpdateState
    return parsed && typeof parsed === 'object' && parsed.stage ? parsed : null
  } catch {
    return null
  }
}
