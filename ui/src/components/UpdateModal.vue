<script setup lang="ts">
import { computed } from 'vue'
import { t } from '@/services/i18n'
import BaseModal from '@/components/BaseModal.vue'
import { useAppUpdateFlow } from '@/composables/useAppUpdateFlow'

const {
  open, info, latestVersion, currentVersion, installing, percent, stageLabel, detail, errorText,
  canCancel, cancelling, closeUpdateModal, confirmUpdate, cancelUpdate,
} = useAppUpdateFlow()

const title = computed(() => `${t('发现新版本')}${latestVersion.value ? ` v${latestVersion.value}` : ''}`)
const notes = computed(() => (info.value.latest?.body || '').trim())
</script>

<template>
  <BaseModal :open="open" :title="title" :closable="!installing" card-class="update-modal" @close="closeUpdateModal">
    <div class="update-modal-body">
      <div class="update-modal-versions">
        <span>{{ t('当前版本') }} <strong>v{{ currentVersion || '--' }}</strong></span>
        <span class="update-modal-arrow" aria-hidden="true">→</span>
        <span>{{ t('最新版本') }} <strong>v{{ latestVersion || '--' }}</strong></span>
      </div>
      <div v-if="notes" class="update-modal-notes" tabindex="0" :aria-label="t('更新日志内容')">{{ notes }}</div>
      <p v-else class="hint">{{ t('此版本暂未提供更新日志。') }}</p>
      <div v-if="installing" class="update-modal-progress" role="status" aria-live="polite">
        <div class="update-modal-progress-head">
          <strong>{{ t(stageLabel) }}</strong>
          <span v-if="percent >= 0">{{ percent }}%</span>
        </div>
        <progress v-if="percent >= 0" :value="percent" max="100" :aria-label="t('应用更新进度')" />
        <small v-if="detail">{{ detail }}</small>
        <small>{{ t('更新完成后应用将自动重启，期间请勿退出应用。') }}</small>
      </div>
      <p v-if="errorText" class="update-modal-error" role="alert">{{ t('更新失败：') }}{{ t(errorText) }}</p>
    </div>
    <div class="actions update-modal-actions">
      <template v-if="installing">
        <button v-if="canCancel" class="ghost small" :disabled="cancelling" @click="cancelUpdate">{{ cancelling ? t('正在取消…') : t('取消') }}</button>
        <button class="small" disabled>{{ t('更新中…') }}</button>
      </template>
      <template v-else>
        <button class="ghost small" @click="closeUpdateModal">{{ t('稍后') }}</button>
        <button class="small" @click="confirmUpdate">{{ t('确认更新') }}</button>
      </template>
    </div>
  </BaseModal>
</template>

<style scoped>
.update-modal-body { display: grid; gap: 12px; min-width: 0; }
.update-modal-versions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; color: var(--muted); font-size: 13px; }
.update-modal-versions strong { color: var(--text); font-size: 15px; }
.update-modal-arrow { color: var(--muted); }
.update-modal-notes { max-height: min(42vh, 320px); overflow: auto; overscroll-behavior: contain; padding: 12px 14px; border: 1px solid var(--line); border-radius: 10px; background: var(--surface-inset); color: var(--text); font-size: 13px; line-height: 1.75; white-space: pre-wrap; overflow-wrap: anywhere; }
.update-modal-progress { display: grid; gap: 7px; padding: 12px 14px; border: 1px solid color-mix(in srgb, var(--accent) 28%, transparent); border-radius: 10px; background: color-mix(in srgb, var(--accent) 7%, transparent); }
.update-modal-progress-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; font-size: 13px; }
.update-modal-progress progress { width: 100%; height: 8px; accent-color: var(--accent); }
.update-modal-progress small { color: var(--muted); font-size: 12px; }
.update-modal-error { margin: 0; padding: 10px 12px; border: 1px solid color-mix(in srgb, var(--bad) 34%, transparent); border-radius: 9px; background: color-mix(in srgb, var(--bad) 10%, transparent); color: var(--bad); font-size: 12px; line-height: 1.55; overflow-wrap: anywhere; }
.update-modal-actions { justify-content: flex-end; margin-top: 16px; }
</style>
