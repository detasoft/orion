import { describe, expect, it } from 'vitest'
import { applyAppearance, loadAppearance, saveAppearance } from './appearance-store.js'

function memoryStorage(values = {}) {
  const stored = new Map(Object.entries(values))
  return {
    getItem: (key) => stored.get(key) ?? null,
    removeItem: (key) => stored.delete(key),
    setItem: (key, value) => stored.set(key, value),
  }
}

describe('appearance storage', () => {
  it('restores a saved selection', () => {
    const local = memoryStorage()
    const selection = { theme: 'github', mode: 'dark', status: 'exceptions' }
    saveAppearance(selection, local)
    expect(loadAppearance(local)).toEqual(selection)
  })

  it('falls back to the defaults for values the build does not ship', () => {
    const local = memoryStorage({
      'orion.ui.palette': 'removed-theme',
      'orion.ui.mode': 'sepia',
      'orion.ui.status': 'rainbow',
    })
    expect(loadAppearance(local)).toEqual({ theme: 'cyan-deep', mode: 'light', status: 'all' })
  })

  it('keeps the light/dark choice made before themes existed', () => {
    expect(loadAppearance(memoryStorage({ 'orion.ui.theme': 'dark' })).mode).toBe('dark')
  })

  it('publishes the selection on the element the stylesheets select on', () => {
    const root = document.createElement('html')
    applyAppearance({ theme: 'teal', mode: 'light', status: 'accent' }, root)
    expect(root.getAttribute('data-theme')).toBe('teal')
    expect(root.getAttribute('data-status')).toBe('accent')
  })
})
