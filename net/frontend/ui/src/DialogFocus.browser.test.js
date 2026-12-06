import { mount } from '@vue/test-utils'
import { page, userEvent } from 'vitest/browser'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const responses = {
  me: { userId: 'admin', organization: '', admin: true },
  routes: {
    routes: [{ urlPattern: '/api/admin/key-material', methods: ['GET', 'POST'], authorization: 'admin' }],
  },
  lifecycleState: 'orion: RUNNING',
  repositories: {
    repositories: [{
      name: 'team/project', language: 'Java', color: '#b07219', updated: '2026-01-01T00:00:00Z', size: '12.4 MB',
    }],
  },
  providers: { providers: ['okta'] },
  remoteAliases: { aliases: [] },
  keyMaterial: { entries: [] },
  decisions: { decisions: [] },
  systemUsers: { revision: '1', users: [] },
  sessions: { sessions: [] },
  oidcSettings: { revision: '1', organizations: [] },
  invitations: { organizations: [] },
}

vi.mock('./lib/orion-api.js', () => ({
  createOrionClient: () => new Proxy({}, {
    get: (_target, name) => (name === 'dispose'
      ? () => {}
      : () => Promise.resolve(responses[name] ?? {})),
  }),
  formatRelativeDate: () => 'just now',
}))

import App from './App.vue'
import OrganizationSignIn from './components/OrganizationSignIn.vue'
import './styles.css'

let wrapper

beforeEach(async () => {
  localStorage.clear()
  sessionStorage.clear()
  sessionStorage.setItem('orion.ui.token', 'test-token')
  await page.viewport(1280, 860)
})

afterEach(() => {
  wrapper?.unmount()
})

const describeControl = (control) => (control
  ? `${control.tagName.toLowerCase()}.${control.className || '-'}`
  : 'nothing')

async function open(view, selector) {
  window.history.replaceState(null, '', `/#/${view}`)
  wrapper = mount(App, { attachTo: document.body })
  await vi.waitFor(() => expect(document.querySelector(selector)).not.toBe(null))
  return document.querySelector(selector)
}

async function openCreateDialog() {
  const opener = await open('repositories', '.content-toolbar .primary-button')
  opener.focus()
  await userEvent.click(opener)
  await vi.waitFor(() => expect(document.querySelector('.modal')).not.toBe(null))
  return opener
}

describe('Dialog focus', () => {
  it('moves focus to the control the dialog marks for it', async () => {
    await openCreateDialog()
    const modal = document.querySelector('.modal')

    const held = `focus stayed on ${describeControl(document.activeElement)}`
    expect(modal.contains(document.activeElement), held).toBe(true)
    expect(document.activeElement.hasAttribute('autofocus')).toBe(true)
  })

  it('keeps Tab inside the dialog instead of walking the page behind it', async () => {
    await openCreateDialog()
    const modal = document.querySelector('.modal')

    for (let press = 0; press < 12; press += 1) {
      await userEvent.tab()
      const reached = `Tab ${press + 1} reached ${describeControl(document.activeElement)}`
      expect(modal.contains(document.activeElement), reached).toBe(true)
    }
  })

  it('wraps Shift+Tab from the first control round to the last', async () => {
    await openCreateDialog()
    const modal = document.querySelector('.modal')
    const close = modal.querySelector('.close-button')

    close.focus()
    await userEvent.tab({ shift: true })
    expect(modal.contains(document.activeElement)).toBe(true)
    expect(document.activeElement).not.toBe(close)
  })

  it('closes on Escape without a click to put focus in reach first', async () => {
    const opener = await openCreateDialog()

    await userEvent.keyboard('{Escape}')
    await vi.waitFor(() => expect(document.querySelector('.modal')).toBe(null))
    expect(document.activeElement).toBe(opener)
  })
})

describe('Sign-in dialog', () => {
  it('takes focus and closes on Escape like the other dialogs', async () => {
    const signIn = mount(OrganizationSignIn, { attachTo: document.body })
    await vi.waitFor(() => expect(document.querySelector('.modal.sign-in')).not.toBe(null))
    const dialog = document.querySelector('.modal.sign-in')

    const held = `focus stayed on ${describeControl(document.activeElement)}`
    expect(dialog.contains(document.activeElement), held).toBe(true)

    await userEvent.keyboard('{Escape}')
    expect(signIn.emitted('close') ?? []).toHaveLength(1)
    signIn.unmount()
  })
})

describe('Keyboard reach', () => {
  it('walks from the brand through every header control and section link', async () => {
    // The admin-only sections arrive with the identity, so wait for the strip to be whole.
    await open('overview', '.section-strip .section-link[href="#/key-material"]')
    const wanted = [
      ...document.querySelectorAll('.topbar-main a, .topbar-main button'),
      ...document.querySelectorAll('.section-strip .section-link'),
    ]
    expect(wanted.length, 'the header rendered nothing to reach').toBeGreaterThan(8)

    const brand = document.querySelector('.brand')
    brand.focus()
    const reached = new Set([document.activeElement])
    for (let press = 0; press < wanted.length + 6; press += 1) {
      await userEvent.tab()
      reached.add(document.activeElement)
    }

    expect(wanted.filter((control) => !reached.has(control)).map(describeControl)).toEqual([])
  })
})
