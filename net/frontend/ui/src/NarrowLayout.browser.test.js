import { mount } from '@vue/test-utils'
import { page } from 'vitest/browser'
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
  formatRelativeDate: () => '2 days ago',
}))

import App from './App.vue'
import './styles.css'

let wrapper

beforeEach(async () => {
  localStorage.clear()
  sessionStorage.clear()
  sessionStorage.setItem('orion.ui.token', 'test-token')
  localStorage.setItem('orion.ui.ssh-username', 'alice')
  await page.viewport(375, 812)
})

afterEach(() => {
  wrapper?.unmount()
})

async function open(view, selector) {
  window.history.replaceState(null, '', `/#/${view}`)
  wrapper = mount(App, { attachTo: document.body })
  await vi.waitFor(() => expect(document.querySelector(selector)).not.toBe(null))
  return document.querySelector(selector)
}

const box = (element) => element.getBoundingClientRect()

describe('Narrow repository rows', () => {
  it('keeps every repository fact instead of hiding the columns that do not fit', async () => {
    const row = await open('repositories', '.repository-row')
    const name = row.querySelector('.repo-name')
    const updated = row.querySelector('.repo-update')
    const size = row.querySelector('.repo-size')

    expect(box(updated).height, 'the update time is hidden on a phone').toBeGreaterThan(0)
    expect(box(size).height, 'the repository size is hidden on a phone').toBeGreaterThan(0)

    expect(box(updated).top).toBeGreaterThanOrEqual(box(name).bottom)
    expect(Math.round(box(updated).top)).toBe(Math.round(box(size).top))
    expect(box(size).left).toBeGreaterThan(box(updated).left)
  })
})

describe('Narrow route rows', () => {
  it('keeps the methods and the authorization on one line below the path', async () => {
    const row = await open('overview', '.route-row')
    const [path, methods, authorization] = row.children

    expect(box(methods).top).toBeGreaterThanOrEqual(box(path).bottom)
    expect(Math.round(box(methods).top)).toBe(Math.round(box(authorization).top))
    expect(box(authorization).left).toBeGreaterThan(box(methods).right)
  })
})
