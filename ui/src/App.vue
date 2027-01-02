<script setup lang="ts">
import { t } from '@/services/i18n'

import { computed, onBeforeUnmount, onMounted, ref, watch, type Component } from 'vue'
import { Monitor, PanelLeftClose, PanelLeftOpen, RefreshCw, Smartphone } from 'lucide-vue-next'
import NavIcon from '@/components/NavIcon.vue'
import ToastHost from '@/components/ToastHost.vue'
import PreflightBanner from '@/components/PreflightBanner.vue'
import UpdateModal from '@/components/UpdateModal.vue'
import LanguageSelect from '@/components/LanguageSelect.vue'
import DashboardPage from '@/pages/DashboardPage.vue'
import ProxiesPage from '@/pages/ProxiesPage.vue'
import ProfilesPage from '@/pages/ProfilesPage.vue'
import ConfigPage from '@/pages/ConfigPage.vue'
import RulesPage from '@/pages/RulesPage.vue'
import ConnectionsPage from '@/pages/ConnectionsPage.vue'
import LogsPage from '@/pages/LogsPage.vue'
import SettingsPage from '@/pages/SettingsPage.vue'
import BypassPage from '@/pages/BypassPage.vue'
import { useBypassPagePreference } from '@/composables/useBypassPagePreference'
import { useCoreHealth } from '@/composables/useCoreHealth'
import { onAndroidVpnStateChanged } from '@/services/android-vpn'
import { useAppUpdateNotice } from '@/composables/useAppUpdateNotice'
import { useAppUpdateFlow } from '@/composables/useAppUpdateFlow'
import { useFnosTheme } from '@/composables/useFnosTheme'
import { useWindowMode } from '@/composables/useWindowMode'
import { api, APP_PREFIX } from '@/services/api'
import { initDeepLinkListener } from '@/services/deep-link'
import { isBrowserHistoryShortcut } from '@/services/navigation'
import type { AppIconsResponse } from '@/types/api'

import { appDisplayName, runtime, setDocumentTitle, showsLogout } from '@/services/runtime'

type PageName = 'dashboard' | 'proxies' | 'profiles' | 'config' | 'rules' | 'connections' | 'logs' | 'settings' | 'bypass'
const pages: Array<{ name: PageName; label: string; component: Component }> = [
  { name: 'dashboard', label: '仪表盘', component: DashboardPage },
  { name: 'proxies', label: '代理节点', component: ProxiesPage },
  { name: 'profiles', label: '订阅配置', component: ProfilesPage },
  { name: 'config', label: '配置文件', component: ConfigPage },
  { name: 'rules', label: '规则', component: RulesPage },
  { name: 'connections', label: '连接', component: ConnectionsPage },
  { name: 'logs', label: '日志', component: LogsPage },
  { name: 'bypass', label: '旁路由检查', component: BypassPage },
  { name: 'settings', label: '设置', component: SettingsPage },
]

const { enabled: bypassPageEnabled, ready: bypassPreferenceReady, initialize: initializeBypassPreference } = useBypassPagePreference()
const bypassPreferenceError = ref('')
const visiblePages = computed(() => pages.filter(page => page.name !== 'bypass' || (bypassPreferenceReady.value && bypassPageEnabled.value)))
const mobileTabNames: PageName[] = ['dashboard', 'proxies', 'profiles', 'connections', 'settings']
const mobileTabPages = computed(() => mobileTabNames
  .map(name => visiblePages.value.find(page => page.name === name))
  .filter((page): page is (typeof pages)[number] => Boolean(page)))
const mobileMorePages = computed(() => visiblePages.value.filter(page => !mobileTabNames.includes(page.name)))
const moreOpen = ref(false)
// Desktop sidebar collapse state; the rail is always wider than 0 so the
// button that expands it stays reachable. Mobile hides the sidebar entirely.
const SIDEBAR_COLLAPSED_KEY = 'clash-sidebar-collapsed-v1'
function readSidebarCollapsed() {
  try { return localStorage.getItem(SIDEBAR_COLLAPSED_KEY) === '1' } catch { return false }
}
const sidebarCollapsed = ref(readSidebarCollapsed())
function toggleSidebar() {
  sidebarCollapsed.value = !sidebarCollapsed.value
  try { localStorage.setItem(SIDEBAR_COLLAPSED_KEY, sidebarCollapsed.value ? '1' : '0') } catch { /* Storage may be disabled. */ }
}
function onMoreKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') moreOpen.value = false
}
const readPage = (): PageName => {
  const value = location.hash.slice(1).split('?')[0] as PageName
  if (value === 'bypass' && bypassPreferenceReady.value && !bypassPageEnabled.value) {
    history.replaceState(history.state, '', '#settings?section=bypass')
    return 'settings'
  }
  return pages.some(item => item.name === value) ? value : 'dashboard'
}
const current = ref<PageName>(readPage())
const inMorePages = computed(() => mobileMorePages.value.some(page => page.name === current.value))
watch(current, () => { moreOpen.value = false })
const refreshKey = ref(0)
const activePageRef = ref<{ refreshPage?: () => void | Promise<void> } | null>(null)
const pageRefreshing = ref(false)
let refreshAgain = false
const contentRef = ref<HTMLElement | null>(null)
const pageTitleRef = ref<HTMLElement | null>(null)
const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)')
let pageAnimation: Animation | null = null
function cancelPageMotion() { pageAnimation?.cancel(); pageAnimation = null }
watch(current, () => {
  cancelPageMotion()
  // Moving focus to the heading announces the new page to assistive technology and
  // keeps the keyboard position in sync with the visible page.
  pageTitleRef.value?.focus()
  if (reducedMotion.matches || !contentRef.value) return
  // Animate the existing scroll surface, without overlapping page mounts or Teleports.
  pageAnimation = contentRef.value.animate([
    { opacity: 0.65, transform: 'translateY(4px)' },
    { opacity: 1, transform: 'translateY(0)' },
  ], { duration: 200, easing: 'cubic-bezier(.22, 1, .36, 1)' })
}, { flush: 'post' })
const activePage = computed(() => pages.find(item => item.name === current.value) || pages[0]!)
watch([activePage, appDisplayName], () => setDocumentTitle(t(activePage.value.label)), { immediate: true })
const { footer, health, refresh } = useCoreHealth()
const {
  supported: windowModeSupported,
  compact: windowModeCompact,
  busy: windowModeBusy,
  label: windowModeLabel,
  toggleWindowMode,
} = useWindowMode()
const hideEmbeddedStoppedPreflight = computed(() => runtime.value.platform === 'android' && health.value?.bootstrap?.mode === 'embedded' && health.value.bootstrap.state === 'stopped')
const { available: appUpdateAvailable } = useAppUpdateNotice()
const { checkOnStartup: checkAppUpdateOnStartup } = useAppUpdateFlow()
useFnosTheme()
let timer = 0
let stopDeepLink: (() => void) | undefined
let stopVpnStateListener: (() => void) | undefined
let vpnRefreshTimer = 0
const appUpdateController = new AbortController()
const scrollTimers = new Map<HTMLElement, number>()

function markScrollActivity(event: Event) {
  const target = event.target
  if (!(target instanceof HTMLElement)) return
  target.classList.add('is-scrolling')
  const previous = scrollTimers.get(target)
  if (previous) window.clearTimeout(previous)
  scrollTimers.set(target, window.setTimeout(() => {
    target.classList.remove('is-scrolling')
    scrollTimers.delete(target)
  }, 800))
}

function onHashChange() {
  current.value = readPage()
}

watch([bypassPageEnabled, bypassPreferenceReady], () => {
  if (bypassPreferenceReady.value && !bypassPageEnabled.value && current.value === 'bypass') onHashChange()
})
async function loadBypassPreference() {
  bypassPreferenceError.value = ''
  try { await initializeBypassPreference(appUpdateController.signal) }
  catch { bypassPreferenceError.value = '无法读取旁路由显示设置，请刷新重试。' }
}
function navigate(page: PageName, event: MouseEvent) {
  event.preventDefault()
  if (page === 'bypass' && (!bypassPreferenceReady.value || !bypassPageEnabled.value)) return
  moreOpen.value = false
  if (page === current.value) return
  history.replaceState(history.state, '', `#${page}`)
  current.value = page
}

function blockBrowserHistoryShortcut(event: KeyboardEvent) {
  if (!isBrowserHistoryShortcut(event)) return
  event.preventDefault()
  event.stopPropagation()
}

function blockBrowserMouseNavigation(event: MouseEvent) {
  if (event.button !== 3 && event.button !== 4) return
  event.preventDefault()
  event.stopPropagation()
}

async function refreshActivePage() {
  if (pageRefreshing.value) {
    refreshAgain = true
    return
  }
  pageRefreshing.value = true
  try {
    do {
      refreshAgain = false
      if (current.value === 'bypass' && !bypassPreferenceReady.value) { await loadBypassPreference(); continue }
      if (activePageRef.value?.refreshPage) {
        await activePageRef.value.refreshPage()
        continue
      }
      refreshKey.value += 1
    } while (refreshAgain)
  } finally {
    pageRefreshing.value = false
  }
}

function syncIcon(iconId: string) {
  if (!/^[a-z0-9][a-z0-9-]{0,63}$/.test(iconId)) return
  let link = document.querySelector<HTMLLinkElement>('link[rel~="icon"]')
  if (!link) {
    link = document.createElement('link')
    link.rel = 'icon'
    link.type = 'image/png'
    document.head.appendChild(link)
  }
  link.href = `${location.origin}${APP_PREFIX}/icons/${iconId}_64.png?v=${Date.now()}`
}

async function logout() {
  await api('/api/auth/logout', { method: 'POST' })
  window.dispatchEvent(new CustomEvent('clash-auth-expired', { detail: { loggedOut: true } }))
}

async function checkAppUpdateSilently() {
  try {
    // 统一入口：Windows 走桌面更新器，其余平台走 Core 更新检查；有新版本时弹出更新弹窗。
    await checkAppUpdateOnStartup(appUpdateController.signal)
  } catch {
    // 启动检查不打扰页面使用；用户仍可在设置中手动重试。
  }
}

onMounted(() => {
  reducedMotion.addEventListener('change', cancelPageMotion)
  window.addEventListener('hashchange', onHashChange)
  window.addEventListener('keydown', blockBrowserHistoryShortcut, true)
  window.addEventListener('pointerdown', blockBrowserMouseNavigation, true)
  window.addEventListener('auxclick', blockBrowserMouseNavigation, true)
  document.addEventListener('scroll', markScrollActivity, true)
  refresh().catch(() => undefined)
  if (runtime.value.platform === 'android') {
    stopVpnStateListener = onAndroidVpnStateChanged(() => {
      window.clearTimeout(vpnRefreshTimer)
      vpnRefreshTimer = window.setTimeout(() => {
        if (current.value === 'dashboard') {
          // Recreate Dashboard after the native kernel transition. This discards any
          // in-flight online snapshot so the new health response decides the view.
          refreshKey.value += 1
        } else {
          void refreshActivePage()
          refresh().catch(() => undefined)
        }
      }, 500)
    })
  }
  void loadBypassPreference()
  void checkAppUpdateSilently()
  // Windows 桌面壳 clash:// 深链：切到订阅配置页并弹出待确认的订阅表单。
  stopDeepLink = initDeepLinkListener(sub => {
    history.replaceState(history.state, '', '#profiles')
    current.value = 'profiles'
    window.dispatchEvent(new CustomEvent('clash-open-subscribe', { detail: sub }))
  })
  timer = window.setInterval(() => refresh().catch(() => undefined), 30_000)
  if (runtime.value.capabilities.appIcons) api<AppIconsResponse>('/api/app/icons').then(value => syncIcon(value.selected || value.defaultId || 'cat-orbit')).catch(() => syncIcon('cat-orbit'))
})
onBeforeUnmount(() => {
  reducedMotion.removeEventListener('change', cancelPageMotion)
  cancelPageMotion()
  window.removeEventListener('hashchange', onHashChange)
  window.removeEventListener('keydown', blockBrowserHistoryShortcut, true)
  window.removeEventListener('pointerdown', blockBrowserMouseNavigation, true)
  window.removeEventListener('auxclick', blockBrowserMouseNavigation, true)
  document.removeEventListener('scroll', markScrollActivity, true)
  scrollTimers.forEach((scrollTimer, element) => {
    window.clearTimeout(scrollTimer)
    element.classList.remove('is-scrolling')
  })
  scrollTimers.clear()
  window.clearInterval(timer)
  window.clearTimeout(vpnRefreshTimer)
  stopVpnStateListener?.()
  stopDeepLink?.()
  appUpdateController.abort()
})
</script>

<template>
  <aside class="sidebar" :class="{ 'is-collapsed': sidebarCollapsed }">
    <div class="sidebar-head">
      <button type="button" class="sidebar-toggle" :title="t(sidebarCollapsed ? '展开侧栏' : '收起侧栏')" :aria-label="t(sidebarCollapsed ? '展开侧栏' : '收起侧栏')" :aria-expanded="!sidebarCollapsed" aria-controls="sidebar-nav" @click="toggleSidebar">
        <span class="sidebar-toggle-icon" aria-hidden="true"><PanelLeftOpen v-if="sidebarCollapsed" :size="18" :stroke-width="1.8" /><PanelLeftClose v-else :size="18" :stroke-width="1.8" /></span>
        <span class="sidebar-toggle-label">{{ t(sidebarCollapsed ? '展开侧栏' : '收起侧栏') }}</span>
      </button>
    </div>
    <nav id="sidebar-nav">
      <a v-for="page in visiblePages" :key="page.name" :href="`#${page.name}`" class="nav-item" :class="{ active: current === page.name }" :title="t(page.label)" :aria-label="t(page.label)" :aria-current="current === page.name ? 'page' : undefined" @click="navigate(page.name, $event)">
        <span class="nav-icon" aria-hidden="true"><NavIcon :name="page.name" /></span><span class="nav-label">{{ t(page.label) }}</span>
      </a>
    </nav>
    <button v-if="windowModeSupported" type="button" class="sidebar-window-mode" :disabled="windowModeBusy" :title="windowModeLabel" :aria-label="windowModeLabel" @click="toggleWindowMode">
      <span class="sidebar-window-mode-icon" aria-hidden="true"><Monitor v-if="windowModeCompact" :size="18" :stroke-width="1.8" /><Smartphone v-else :size="18" :stroke-width="1.8" /></span>
    </button>
    <div class="sidebar-footer" :title="`${t(footer.state)} ${t(footer.version)}`">
      <div class="core-dot" :class="footer.className" />
      <div><strong>{{ t(footer.state) }}</strong><small>{{ t(footer.version) }}</small></div>
      <span v-if="appUpdateAvailable" class="sidebar-update-notice" role="status" :title="t('有新版本')"><span class="update-notice-dot" aria-hidden="true" />{{ t("有新版本") }}</span>
    </div>
  </aside>
  <main class="main" :class="{ 'settings-page': current === 'settings' }">
    <header class="topbar" :class="`topbar-page-${current}`">
      <div class="topbar-main-row">
        <div class="topbar-title"><h1 ref="pageTitleRef" tabindex="-1">{{ t(activePage.label) }}</h1><div id="page-title-meta" class="page-title-meta" :class="{ 'has-dashboard-final-node': current === 'dashboard' }" /></div>
        <div id="page-search" class="page-search" />
        <LanguageSelect v-if="current === 'settings'" />
        <button v-if="showsLogout" class="ghost topbar-logout" @click="logout">{{ t("退出登录") }}</button>
      </div>
      <div class="top-actions">
        <div id="page-actions-lead" class="page-actions-lead" />
        <div id="page-actions" class="page-actions" />
        <button class="ghost page-refresh" :disabled="pageRefreshing" :aria-busy="pageRefreshing" @click="refreshActivePage"><RefreshCw :size="14" :stroke-width="1.8" aria-hidden="true" /><span>{{ t(pageRefreshing ? '刷新中…' : '刷新') }}</span></button>
      </div>
    </header>
    <div id="page-navigation" class="page-navigation" />
    <PreflightBanner v-if="!hideEmbeddedStoppedPreflight" :refresh-token="refreshKey" @updated="refresh().catch(() => undefined)" />
    <section ref="contentRef" class="content" :class="{ 'dashboard-content': current === 'dashboard', 'config-content': current === 'config', 'connections-content': current === 'connections', 'logs-content': current === 'logs', 'rules-content': current === 'rules' }" @scroll.passive="markScrollActivity">
      <component v-if="current !== 'bypass' || (bypassPreferenceReady && bypassPageEnabled)" :is="activePage.component" :key="`${current}-${refreshKey}`" ref="activePageRef" />
      <p v-else role="status">{{ t(bypassPreferenceError || '正在读取旁路由显示设置…') }}</p>
    </section>
    <div id="page-footer" class="page-footer" />
  </main>
  <div v-if="moreOpen" class="mobile-more-backdrop" @click="moreOpen = false" />
  <div v-if="moreOpen" class="mobile-more-sheet" role="dialog" :aria-label="t('更多')" @keydown="onMoreKeydown">
    <div class="mobile-more-head">
      <strong>{{ t('更多') }}</strong>
      <button class="ghost" @click="moreOpen = false">{{ t('关闭') }}</button>
    </div>
    <div class="mobile-more-list">
      <a v-for="page in mobileMorePages" :key="page.name" :href="`#${page.name}`" class="mobile-more-item" :class="{ active: current === page.name }" :aria-current="current === page.name ? 'page' : undefined" @click="navigate(page.name, $event)">
        <span class="nav-icon" aria-hidden="true"><NavIcon :name="page.name" /></span><span>{{ t(page.label) }}</span>
      </a>
      <button v-if="windowModeSupported" type="button" class="mobile-more-item mobile-more-window-mode" :disabled="windowModeBusy" :title="windowModeLabel" @click="toggleWindowMode(); moreOpen = false">
        <span class="nav-icon" aria-hidden="true"><Monitor v-if="windowModeCompact" :size="18" :stroke-width="1.8" /><Smartphone v-else :size="18" :stroke-width="1.8" /></span><span>{{ windowModeLabel }}</span>
      </button>
    </div>
  </div>
  <nav class="mobile-tabbar" :aria-label="t('主导航')">
    <a v-for="page in mobileTabPages" :key="page.name" :href="`#${page.name}`" class="mobile-tab" :class="{ active: !moreOpen && !inMorePages && current === page.name }" :aria-current="current === page.name ? 'page' : undefined" @click="navigate(page.name, $event)">
      <span class="nav-icon" aria-hidden="true"><NavIcon :name="page.name" /></span><span class="mobile-tab-label">{{ t(page.label) }}</span>
    </a>
    <button v-if="mobileMorePages.length" class="mobile-tab mobile-more-tab" :class="{ active: moreOpen || inMorePages }" :aria-expanded="moreOpen" @click="moreOpen = !moreOpen">
      <span class="nav-icon" aria-hidden="true"><NavIcon name="more" /></span><span class="mobile-tab-label">{{ t('更多') }}</span>
    </button>
  </nav>
  <UpdateModal />
  <ToastHost />
</template>
