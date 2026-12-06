import { mount } from '@vue/test-utils'
import { userEvent } from 'vitest/browser'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

vi.mock('./lib/orion-api.js', () => ({
  createOrionClient: () => new Proxy({}, {
    get: (_target, name) => (name === 'dispose' ? () => {} : () => Promise.reject(new Error('offline'))),
  }),
  formatRelativeDate: () => 'just now',
}))

import App from './App.vue'
import { THEMES } from './themes/index.js'
import './styles.css'

let wrapper

beforeEach(async () => {
  window.history.replaceState(null, '', '/#/overview')
  localStorage.clear()
  sessionStorage.clear()
  wrapper = mount(App, { attachTo: document.body })
  await userEvent.click(document.querySelector('[aria-label="Appearance"]'))
})

afterEach(() => {
  wrapper.unmount()
})

function choose(label) {
  const control = [...document.querySelectorAll('.appearance-panel button')]
    .find((button) => button.textContent.trim().startsWith(label))
  if (!control) throw new Error(`The appearance panel offers no "${label}"`)
  return userEvent.click(control)
}

function token(name) {
  return getComputedStyle(document.querySelector('.app-shell')).getPropertyValue(name).trim()
}

describe('Theme stylesheets', () => {
  it('paints a palette of its own for every theme in the registry', async () => {
    const accents = new Map()

    for (const theme of THEMES) {
      await choose(theme.name)
      expect(document.documentElement.dataset.theme).toBe(theme.id)
      // An unimported stylesheet, or a selector that matches nothing, leaves these empty.
      expect(token('--canvas'), `${theme.name} leaves the canvas unstyled`).not.toBe('')
      expect(token('--accent'), `${theme.name} leaves the accent unstyled`).not.toBe('')
      accents.set(theme.id, token('--accent'))
    }

    const shared = JSON.stringify([...accents])
    expect(new Set(accents.values()).size, `two themes paint one accent: ${shared}`).toBe(THEMES.length)
  })

  it('repaints the canvas when the mode turns dark', async () => {
    await choose('GitHub')
    await choose('Light')
    const light = token('--canvas')

    await choose('Dark')
    expect(token('--canvas')).not.toBe(light)
  })
})

describe('Status treatment', () => {
  // GitHub is the one theme that redeclares the status scale for its dark mode, so it is
  // where a status rule of too low specificity loses without any test noticing.
  it('keeps the theme scale under "all" and overrides it for the other treatments', async () => {
    await choose('GitHub')
    await choose('Dark')

    await choose('All')
    const scale = token('--state-ok')
    expect(scale).not.toBe('')
    expect(scale, 'the theme scale is already the accent, so this proves nothing').not.toBe(token('--accent'))

    await choose('Accent')
    expect(token('--state-ok')).toBe(token('--accent'))

    await choose('Exceptions')
    expect(token('--state-ok')).toBe(token('--faint'))

    await choose('All')
    expect(token('--state-ok')).toBe(scale)
  })
})
