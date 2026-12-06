import { mount } from '@vue/test-utils'
import { userEvent } from 'vitest/browser'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'

// The unit tests replace navigator.clipboard and read the spy's first argument, so they cannot
// tell whether the browser accepted the write or what a reader would actually paste.
const responses = {
  me: { userId: 'admin', organization: '', admin: true },
  routes: { routes: [] },
  lifecycleState: 'orion: RUNNING',
  transports: { https: { enabled: true, url: 'https://git.example' } },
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
  formatRelativeDate: () => 'just now',
}))

import App from './App.vue'
import './styles.css'

let wrapper

beforeEach(() => {
  localStorage.clear()
  sessionStorage.clear()
  sessionStorage.setItem('orion.ui.token', 'test-token')
  window.history.replaceState(null, '', '/#/repositories')
  wrapper = mount(App, { attachTo: document.body })
})

afterEach(() => {
  wrapper.unmount()
})

it('puts a clone command a reader can paste on the clipboard, without the token', async () => {
  const label = '[aria-label="Copy token-free HTTPS clone command"]'
  await vi.waitFor(() => expect(document.querySelector(label)).not.toBe(null))

  await userEvent.click(document.querySelector(label))

  const pasted = await navigator.clipboard.readText()
  expect(pasted).toBe('git --config-env=http.extraHeader=ORION_AUTH_HEADER'
    + ' clone "https://git.example/r/team/project.git"')
  expect(pasted, 'the token reached the clipboard').not.toContain('test-token')
})
