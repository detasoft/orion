import { DEFAULT_THEME, isKnownTheme } from '../themes/index.js'

const THEME_KEY = 'orion.ui.palette'
const MODE_KEY = 'orion.ui.mode'
const STATUS_KEY = 'orion.ui.status'

/** Held the light/dark choice before themes existed; still read so the preference survives. */
const LEGACY_MODE_KEY = 'orion.ui.theme'

export const MODES = ['light', 'dark', 'system']
export const STATUS_MODES = ['all', 'accent', 'exceptions']

const DEFAULT_APPEARANCE = { theme: DEFAULT_THEME, mode: 'light', status: 'all' }

export function loadAppearance(local = localStorage) {
  const theme = local.getItem(THEME_KEY)
  const mode = local.getItem(MODE_KEY) ?? local.getItem(LEGACY_MODE_KEY)
  const status = local.getItem(STATUS_KEY)
  return {
    theme: isKnownTheme(theme) ? theme : DEFAULT_APPEARANCE.theme,
    mode: MODES.includes(mode) ? mode : DEFAULT_APPEARANCE.mode,
    status: STATUS_MODES.includes(status) ? status : DEFAULT_APPEARANCE.status,
  }
}

export function saveAppearance(appearance, local = localStorage) {
  local.setItem(THEME_KEY, appearance.theme)
  local.setItem(MODE_KEY, appearance.mode)
  local.setItem(STATUS_KEY, appearance.status)
}

export function applyAppearance(appearance, root = document.documentElement) {
  root.dataset.theme = appearance.theme
  root.dataset.status = appearance.status
}

export function darkMediaQuery(view = window) {
  return view.matchMedia ? view.matchMedia('(prefers-color-scheme: dark)') : null
}
