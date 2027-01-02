import { beforeEach, describe, expect, it, vi } from 'vitest'

const invoke = vi.fn()
const setIntervalMock = vi.fn(() => 1)
const clearIntervalMock = vi.fn()

vi.stubGlobal('window', {
  setInterval: setIntervalMock,
  clearInterval: clearIntervalMock,
  __TAURI_INTERNALS__: { invoke },
})

const capabilities = {
  appIcons: false,
  appUpdates: false,
  hostProxyEnvironment: true,
  nativeFolderAuthorization: false,
  externalCore: true,
  tun: true,
  bypassRouter: false,
  installedApps: false,
  foreground: false,
  autoStart: true,
  deepLink: true,
  proxyAuth: true,
  uiLanguage: true,
}

describe('windows native updater cancel', () => {
  beforeEach(async () => {
    vi.resetModules()
    invoke.mockReset()
    setIntervalMock.mockClear()
    clearIntervalMock.mockClear()
    const { runtime } = await import('@/services/runtime')
    runtime.value = { platform: 'windows', version: '0.1.12', capabilities }
  })

  it('turns a cancelled install back to idle so the modal can retry', async () => {
    let finishInstall: (value: boolean) => void = () => undefined
    invoke.mockImplementation((command: string) => {
      if (command === 'install_app_update') return new Promise<boolean>(resolve => { finishInstall = resolve })
      if (command === 'get_update_progress') return Promise.resolve({ stage: 'downloading', downloaded: 863, total: 31800, percent: 2 })
      if (command === 'cancel_app_update') return Promise.resolve(true)
      return Promise.resolve(null)
    })
    const { useWindowsUpdate } = await import('./useWindowsUpdate')
    const update = useWindowsUpdate()
    const running = update.install()
    await Promise.resolve()
    await Promise.resolve()

    expect(update.installing.value).toBe(true)
    expect(update.canCancel.value).toBe(true)
    expect(update.percent.value).toBe(2)

    await update.cancel()
    expect(invoke).toHaveBeenCalledWith('cancel_app_update', {})
    finishInstall(false)
    await running

    expect(update.installing.value).toBe(false)
    expect(update.progress.value.stage).toBe('idle')
    expect(update.canCancel.value).toBe(false)
    expect(clearIntervalMock).toHaveBeenCalled()
  })

  it('hides cancelling once the installer stage has started', async () => {
    let finishInstall: (value: boolean) => void = () => undefined
    invoke.mockImplementation((command: string) => {
      if (command === 'install_app_update') return new Promise<boolean>(resolve => { finishInstall = resolve })
      if (command === 'get_update_progress') return Promise.resolve({ stage: 'installing', percent: 100 })
      return Promise.resolve(null)
    })
    const { useWindowsUpdate } = await import('./useWindowsUpdate')
    const update = useWindowsUpdate()
    const running = update.install()
    await Promise.resolve()
    await Promise.resolve()

    expect(update.installing.value).toBe(true)
    expect(update.canCancel.value).toBe(false)

    finishInstall(true)
    await running
  })
})
