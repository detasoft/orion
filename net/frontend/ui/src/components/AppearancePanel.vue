<script setup>
import { THEMES } from '../themes/index.js'
import { MODES, STATUS_MODES } from '../lib/appearance-store.js'

const MODE_LABELS = { light: 'Light', dark: 'Dark', system: 'System' }
const STATUS_LABELS = { all: 'All', accent: 'Accent', exceptions: 'Exceptions' }

const props = defineProps({
  appearance: { type: Object, required: true },
})
const emit = defineEmits(['update', 'close'])

function choose(field, value) {
  emit('update', { ...props.appearance, [field]: value })
}
</script>

<template>
  <div class="appearance-panel" role="dialog" aria-label="Appearance">
    <div class="appearance-row">
      <span class="appearance-label">Theme</span>
      <div class="appearance-themes">
        <button
          v-for="theme in THEMES"
          :key="theme.id"
          type="button"
          class="appearance-theme"
          :class="{ selected: appearance.theme === theme.id }"
          :aria-pressed="appearance.theme === theme.id"
          @click="choose('theme', theme.id)"
        >
          <span :data-theme-swatch="theme.id" class="appearance-theme-name">{{ theme.name }}</span>
          <span v-if="appearance.theme === theme.id" class="appearance-active">Active</span>
        </button>
      </div>
    </div>

    <div class="appearance-row inline">
      <span class="appearance-label">Mode</span>
      <div class="appearance-options">
        <button
          v-for="mode in MODES"
          :key="mode"
          type="button"
          class="appearance-option"
          :class="{ selected: appearance.mode === mode }"
          :aria-pressed="appearance.mode === mode"
          @click="choose('mode', mode)"
        >{{ MODE_LABELS[mode] }}</button>
      </div>
    </div>

    <div class="appearance-row inline">
      <span class="appearance-label">Status</span>
      <div class="appearance-options">
        <button
          v-for="status in STATUS_MODES"
          :key="status"
          type="button"
          class="appearance-option"
          :class="{ selected: appearance.status === status }"
          :aria-pressed="appearance.status === status"
          @click="choose('status', status)"
        >{{ STATUS_LABELS[status] }}</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.appearance-panel {
  display: flex;
  flex-direction: column;
  gap: 14px;
  width: 260px;
  padding: 16px;
  border: 1px solid var(--border);
  border-radius: 12px;
  background: var(--surface-raised);
  box-shadow: var(--shadow);
}

.appearance-row {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.appearance-row.inline {
  flex-direction: row;
  align-items: center;
  gap: 10px;
}

.appearance-label {
  flex: none;
  width: 52px;
  font-size: 11px;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--faint);
}

.appearance-themes {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.appearance-theme {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 9px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: none;
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.appearance-theme:hover {
  background: var(--surface-soft);
}

.appearance-theme.selected {
  border-color: var(--border);
  background: var(--surface-soft);
}

.appearance-theme-name {
  font-size: 13px;
  font-weight: 600;
}

.appearance-active {
  font-size: 10px;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--faint);
}

.appearance-options {
  display: flex;
  flex: 1;
  min-width: 0;
  gap: 5px;
}

.appearance-option {
  flex: 1 1 0;
  min-width: 0;
  padding: 5px 4px;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--surface);
  color: var(--muted);
  font: inherit;
  font-size: 11px;
  text-align: center;
  cursor: pointer;
}

.appearance-option:hover {
  border-color: var(--border-strong);
  color: var(--text);
}

.appearance-option.selected {
  border-color: var(--accent);
  background: var(--accent);
  color: var(--accent-text);
}
</style>
