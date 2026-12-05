import './cyan-deep.css'
import './azure.css'
import './github.css'
import './teal.css'
import './emerald.css'
import './status.css'

/**
 * Themes shipped with the console. Each entry owns one stylesheet in this
 * directory that declares the full token set for the light mode and overrides
 * the differing tokens under `.dark-mode`. The list is fixed at build time;
 * editing a stylesheet during development updates the page through Vite.
 */
export const THEMES = [
  { id: 'cyan-deep', name: 'Cyan Deep', note: 'dense grey canvas, black dark theme' },
  { id: 'azure', name: 'Azure', note: 'neutral light, Primer-based dark' },
  { id: 'github', name: 'GitHub', note: 'full Primer, with its own status scale' },
  { id: 'teal', name: 'Teal', note: 'zinc in both themes, teal accent' },
  { id: 'emerald', name: 'Emerald', note: 'green accent, Primer-based dark' },
]

export const DEFAULT_THEME = THEMES[0].id

export function isKnownTheme(id) {
  return THEMES.some((theme) => theme.id === id)
}
