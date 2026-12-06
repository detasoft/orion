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
import './styles.css'

let wrapper

beforeEach(() => {
  window.history.replaceState(null, '', '/#/overview')
  localStorage.clear()
  sessionStorage.clear()
  wrapper = mount(App, { attachTo: document.body })
})

afterEach(() => {
  wrapper.unmount()
})

function panelButton(label) {
  return [...document.querySelectorAll('.appearance-panel button')]
    .find((button) => button.textContent.trim().startsWith(label))
}

function topMostAt(element) {
  const box = element.getBoundingClientRect()
  return document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2)
}

describe('Orion appearance in a real browser', () => {
  it('leaves every panel control on top of the dismiss layer', async () => {
    await userEvent.click(document.querySelector('[aria-label="Appearance"]'))

    for (const label of ['GitHub', 'Dark', 'Accent']) {
      const control = panelButton(label)
      expect(topMostAt(control), `${label} is covered by another element`).toBe(control)
    }

    await userEvent.click(panelButton('GitHub'))
    expect(document.documentElement.dataset.theme).toBe('github')

    await userEvent.click(panelButton('Dark'))
    expect(document.querySelector('.app-shell').classList.contains('dark-mode')).toBe(true)
  })

  it('spreads the dismiss layer over the whole viewport', async () => {
    await userEvent.click(document.querySelector('[aria-label="Appearance"]'))

    // A containing block other than the viewport shrinks the layer to its ancestor,
    // which leaves the page below it clickable and the panel impossible to dismiss.
    const box = document.querySelector('.popover-layer').getBoundingClientRect()
    expect(Math.round(box.width)).toBe(window.innerWidth)
    expect(Math.round(box.height)).toBe(window.innerHeight)
  })
})
