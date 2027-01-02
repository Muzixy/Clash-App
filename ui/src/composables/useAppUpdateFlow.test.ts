import { beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  installApk: vi.fn(),
  cancelApk: vi.fn(),
  apkInstalling: { value: false },
  apkCanCancel: { value: false },
}))

vi.mock('@/services/api', () => ({
  api: mocks.api,
  APP_PREFIX: '',
  errorMessage: (cause: unknown) => (cause instanceof Error ? cause.message : String(cause)),
}))
vi.mock('@/composables/useApkUpdate', () => ({
  useApkUpdate: () => ({
    progress: { value: { stage: 'idle' } },
    installing: mocks.apkInstalling,
    percent: { value: -1 },
    stageLabel: { value: '' },
    detail: { value: '' },
    errorText: { value: '' },
    canCancel: mocks.apkCanCancel,
    install: mocks.installApk,
    cancel: mocks.cancelApk,
  }),
}))

const androidRelease = {
  currentVersion: '0.1.12',
  sourceConfigured: true,
  updateAvailable: true,
  latest: { tag: 'v0.1.13', asset: { name: 'Clash-Android-0.1.13.apk', url: 'https://github.com/Muzixy/Clash-App/releases/download/v0.1.13/Clash-Android-0.1.13.apk' } },
}

describe('android in-app update flow', () => {
  beforeEach(() => {
    vi.resetModules()
    mocks.api.mockReset()
    mocks.installApk.mockReset().mockResolvedValue(undefined)
    mocks.cancelApk.mockReset().mockResolvedValue(undefined)
    mocks.apkInstalling.value = false
    mocks.apkCanCancel.value = false
  })

  it('fetches release info on demand before starting the apk download', async () => {
    const { runtime } = await import('@/services/runtime')
    runtime.value = {
      platform: 'android',
      version: '0.1.12',
      capabilities: { appIcons: false, appUpdates: true, hostProxyEnvironment: false, nativeFolderAuthorization: false, externalCore: false, tun: true, bypassRouter: false, installedApps: false, foreground: false, autoStart: false, deepLink: false, proxyAuth: false, uiLanguage: false },
    }
    mocks.api.mockImplementation(async (path: string) => path === '/api/app/check-update' ? androidRelease : {})
    const { useAppUpdateFlow } = await import('./useAppUpdateFlow')
    const flow = useAppUpdateFlow()

    // 设置页“立即更新”在启动检查完成前打开弹窗：此时 info.latest 为空。
    expect(flow.latestVersion.value).toBe('')
    await flow.confirmUpdate()

    expect(mocks.api).toHaveBeenCalledWith('/api/app/check-update', expect.anything())
    expect(mocks.installApk).toHaveBeenCalledWith(androidRelease.latest.asset.url)
    expect(flow.latestVersion.value).toBe('0.1.13')
  })

  it('opens the modal with version info by checking when latest is unknown', async () => {
    const { runtime } = await import('@/services/runtime')
    runtime.value = {
      platform: 'android',
      version: '0.1.12',
      capabilities: { appIcons: false, appUpdates: true, hostProxyEnvironment: false, nativeFolderAuthorization: false, externalCore: false, tun: true, bypassRouter: false, installedApps: false, foreground: false, autoStart: false, deepLink: false, proxyAuth: false, uiLanguage: false },
    }
    mocks.api.mockImplementation(async (path: string) => path === '/api/app/check-update' ? androidRelease : {})
    const { useAppUpdateFlow } = await import('./useAppUpdateFlow')
    const flow = useAppUpdateFlow()
    flow.openUpdateModal()
    await Promise.resolve()
    await Promise.resolve()
    expect(mocks.api).toHaveBeenCalledWith('/api/app/check-update', expect.anything())
    expect(flow.latestVersion.value).toBe('0.1.13')
  })

  it('forwards cancel to apk updater only while the download can be cancelled', async () => {
    const { runtime } = await import('@/services/runtime')
    runtime.value = {
      platform: 'android',
      version: '0.1.12',
      capabilities: { appIcons: false, appUpdates: true, hostProxyEnvironment: false, nativeFolderAuthorization: false, externalCore: false, tun: true, bypassRouter: false, installedApps: false, foreground: false, autoStart: false, deepLink: false, proxyAuth: false, uiLanguage: false },
    }
    const { useAppUpdateFlow } = await import('./useAppUpdateFlow')
    let flow = useAppUpdateFlow()

    // 空闲时取消按钮不显示，也不能被触发。
    expect(flow.canCancel.value).toBe(false)
    await flow.cancelUpdate()
    expect(mocks.cancelApk).not.toHaveBeenCalled()

    mocks.apkInstalling.value = true
    mocks.apkCanCancel.value = true
    flow = useAppUpdateFlow()
    expect(flow.canCancel.value).toBe(true)
    await flow.cancelUpdate()
    expect(mocks.cancelApk).toHaveBeenCalledTimes(1)
  })
})
