import { computed, ref, watch } from 'vue'
import { api, errorMessage } from '@/services/api'
import { formatBytes } from '@/services/format'
import { runtime } from '@/services/runtime'
import type { AppUpdateInfo, ManagerSettings } from '@/types/api'
import { useAppUpdateNotice } from '@/composables/useAppUpdateNotice'
import { useAppInstall } from '@/composables/useAppInstall'
import { useWindowsUpdate } from '@/composables/useWindowsUpdate'
import { useApkUpdate } from '@/composables/useApkUpdate'
import { openExternalUrl } from '@/services/external-links'

// 全局单例：启动检查与设置页“立即更新”共用同一个弹窗与安装状态。
const modalOpen = ref(false)
const actionError = ref('')
// 已点击“取消”，等待 Rust/Kotlin 侧结束下载并回到空闲状态。
const cancelling = ref(false)
// Windows 更新信息独立保存：Core 的 /api/app/update-info 属于内核版本通道，
// 不能覆盖 Tauri 更新器的 App 版本、最新版本号与更新日志（否则弹窗显示 v0.1.0-dev.15 → v--）。
const windowsInfo = ref<AppUpdateInfo>({})

export function useAppUpdateFlow() {
  const notice = useAppUpdateNotice()
  const windowsUpdate = useWindowsUpdate()
  const apkUpdate = useApkUpdate()
  const appInstall = useAppInstall()

  const isWindows = computed(() => runtime.value.platform === 'windows')
  const isAndroid = computed(() => runtime.value.platform === 'android')
  const info = computed<AppUpdateInfo>(() => isWindows.value ? windowsInfo.value : notice.info.value)
  const latestVersion = computed(() => String(info.value.latest?.tag || info.value.latest?.name || '').replace(/^v/i, ''))
  const currentVersion = computed(() => String(info.value.currentVersion || runtime.value.version || '').replace(/^v/i, ''))
  const installing = computed(() => {
    if (isWindows.value) return windowsUpdate.installing.value
    if (isAndroid.value) return apkUpdate.installing.value
    return appInstall.active.value
  })
  const percent = computed(() => {
    if (isWindows.value) return windowsUpdate.percent.value
    if (isAndroid.value) return apkUpdate.percent.value
    const value = appInstall.status.value.progress
    return typeof value === 'number' ? value : -1
  })
  const stageLabel = computed(() => {
    if (isWindows.value) return windowsUpdate.stageLabel.value
    if (isAndroid.value) return apkUpdate.stageLabel.value
    const stage = appInstall.status.value.stage
    return ({
      queued: '正在准备更新…',
      downloading: '正在下载更新…',
      verifying: '正在校验更新包…',
      installing: '正在安装更新，应用即将重启…',
      restarting: '正在安装更新，应用即将重启…',
      success: '更新完成',
      error: '更新失败',
    } as Record<string, string>)[stage] || '正在准备更新…'
  })
  const detail = computed(() => {
    if (isWindows.value) {
      const total = windowsUpdate.progress.value.total
      return total ? `${formatBytes(windowsUpdate.progress.value.downloaded || 0)} / ${formatBytes(total)}` : ''
    }
    if (isAndroid.value) return apkUpdate.detail.value
    const status = appInstall.status.value
    return status.total ? `${formatBytes(status.downloaded || 0)} / ${formatBytes(status.total)}` : ''
  })
  const errorText = computed(() => {
    if (actionError.value) return actionError.value
    if (isAndroid.value && apkUpdate.errorText.value) return apkUpdate.errorText.value
    if (!isWindows.value && appInstall.status.value.stage === 'error') return appInstall.status.value.error || appInstall.reason.value || '更新失败'
    return ''
  })
  // 仅 Windows 桌面壳与 Android 壳支持中途取消下载；fnOS/Docker 的应用中心安装任务无法由界面中止。
  const canCancel = computed(() => {
    if (isWindows.value) return windowsUpdate.canCancel.value
    if (isAndroid.value) return apkUpdate.canCancel.value
    return false
  })
  watch(installing, (value) => { if (!value) cancelling.value = false })

  function applyWindowsUpdateResult(result: AppUpdateInfo) {
    windowsInfo.value = result
    notice.applyResult(result)
  }

  function openUpdateModal() {
    actionError.value = ''
    modalOpen.value = true
    // 从设置页“立即更新”进入时，如果尚未拿到详细版本信息，后台补充检查一次供弹窗展示。
    if (isWindows.value) {
      if (!windowsInfo.value.latest?.tag) {
        void windowsUpdate.check(false).then(applyWindowsUpdateResult).catch(() => undefined)
      }
      return
    }
    // Android 等端：设置页“立即更新”可能早于启动检查完成，此时 info 里没有 latest，
    // 弹窗只能显示 v-- 且确认更新拿不到 APK 地址，这里补一次检查。
    if (runtime.value.capabilities.appUpdates && !notice.info.value.latest?.tag) {
      void notice.check().catch(() => undefined)
    }
  }

  function closeUpdateModal() {
    if (installing.value) return
    modalOpen.value = false
    actionError.value = ''
  }

  async function cancelUpdate() {
    if (!installing.value || !canCancel.value || cancelling.value) return
    cancelling.value = true
    actionError.value = ''
    try {
      if (isWindows.value) await windowsUpdate.cancel()
      else if (isAndroid.value) await apkUpdate.cancel()
    } catch (cause) {
      cancelling.value = false
      actionError.value = errorMessage(cause)
    }
  }

  async function confirmUpdate() {
    if (installing.value) return
    actionError.value = ''
    if (isWindows.value) {
      try {
        await windowsUpdate.install()
      } catch (cause) {
        actionError.value = errorMessage(cause)
      }
      return
    }
    // Android：走 APK 应用内更新链路（Kotlin 下载 + SHA-256 校验 + FileProvider 安装）。
    if (isAndroid.value) {
      try {
        let assetUrl = notice.info.value.latest?.asset?.url
        if (!assetUrl) {
          // 弹窗打开时补检查可能尚未返回或失败，确认更新前再取一次最新结果。
          const result = await notice.check()
          assetUrl = result.latest?.asset?.url
        }
        await apkUpdate.install(assetUrl)
      } catch (cause) {
        actionError.value = errorMessage(cause)
      }
      return
    }
    if (appInstall.supported.value === null) {
      try {
        await appInstall.refresh()
      } catch (cause) {
        actionError.value = errorMessage(cause)
        return
      }
    }
    const tag = info.value.latest?.tag
    if (appInstall.supported.value === true && tag) {
      await appInstall.start(tag)
      if (appInstall.status.value.stage === 'error') actionError.value = appInstall.status.value.error || '更新失败'
      return
    }
    const url = info.value.latest?.asset?.url || info.value.latest?.htmlUrl
    if (url) openExternalUrl(url)
    modalOpen.value = false
  }

  // 启动时检查：Windows 走 Tauri 更新器，其余平台沿用 Core 更新检查；发现新版本自动弹出更新弹窗。
  async function checkOnStartup(signal?: AbortSignal) {
    try {
      if (runtime.value.platform === 'windows') {
        let enabled = true
        try {
          const settings = await api<ManagerSettings>('/api/settings', { signal })
          enabled = settings.notifyAppUpdates !== false
        } catch { /* 读取设置失败时按默认“开启更新提示”处理 */ }
        notice.setEnabled(enabled)
        if (!enabled) return null
        const result = await windowsUpdate.check(false)
        applyWindowsUpdateResult(result)
        if (result.updateAvailable === true && result.sourceConfigured !== false) openUpdateModal()
        return result
      }
      if (runtime.value.capabilities.appUpdates) {
        const result = await notice.initialize(signal)
        if (result?.updateAvailable === true) openUpdateModal()
        return result
      }
    } catch { /* 启动检查失败不打扰使用 */ }
    return null
  }

  return {
    open: modalOpen, info, latestVersion, currentVersion, installing, percent, stageLabel, detail,
    errorText, isWindows, isAndroid, canCancel, cancelling, applyWindowsUpdateResult, openUpdateModal, closeUpdateModal,
    confirmUpdate, cancelUpdate, checkOnStartup,
  }
}
