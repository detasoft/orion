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

describe('Section strip at medium widths', () => {
  it('keeps every section reachable by scrolling instead of clipping the strip', async () => {
    // Wide enough for the strip to stay visible, narrow enough for ten sections not to fit.
    await page.viewport(900, 800)
    // The admin-only sections arrive with the identity, and they are what overflows 900px.
    await open('overview', '.section-strip .section-link[href="#/key-material"]')
    const strip = document.querySelector('.section-strip')
    const links = strip.querySelectorAll('.section-link')
    const last = links[links.length - 1]

    expect(box(strip).height, 'the strip is hidden at this width, so nothing is proven').toBeGreaterThan(0)
    expect(strip.scrollWidth, 'every section already fits, so clipping cannot show up here')
      .toBeGreaterThan(strip.clientWidth)
    // scrollLeft can be set on a clipped element too, so only the computed value tells
    // whether a reader with a wheel or a finger can reach what sticks out.
    expect(['auto', 'scroll'], 'the overflow is clipped, so no gesture reaches the rest')
      .toContain(getComputedStyle(strip).overflowX)
    expect(box(last).left, 'the last section is already in view').toBeGreaterThan(box(strip).right)

    strip.scrollLeft = strip.scrollWidth
    expect(strip.scrollLeft, 'the strip refuses to scroll, so the sections past its edge are lost')
      .toBeGreaterThan(0)
    expect(box(last).right).toBeLessThanOrEqual(box(strip).right + 1)
    expect(box(last).left).toBeGreaterThanOrEqual(box(strip).left - 1)
  })
})

describe('Dialogs on a phone', () => {
  it('opens as a sheet on the bottom edge instead of a centred card', async () => {
    // The widest phone the breakpoint claims: below 440px every card is full-bleed anyway,
    // so only here does the sheet's own width rule show up.
    await page.viewport(600, 800)
    const create = await open('repositories', '.content-toolbar .primary-button')
    await userEvent.click(create)
    await vi.waitFor(() => expect(document.querySelector('.modal')).not.toBe(null))
    const modal = document.querySelector('.modal')

    expect(Math.round(box(modal).width)).toBe(window.innerWidth)
    expect(Math.round(box(modal).bottom)).toBe(window.innerHeight)
    expect(box(modal).top, 'the sheet is taller than the phone and loses its top').toBeGreaterThanOrEqual(0)

    const corners = getComputedStyle(modal)
    expect(parseFloat(corners.borderTopLeftRadius)).toBeGreaterThan(0)
    expect(corners.borderBottomLeftRadius, 'a sheet on the bottom edge has no rounded bottom').toBe('0px')
  })
})

describe('Section switcher', () => {
  it('drops the title menu as soon as the section strip itself is visible', async () => {
    await open('overview', '.section-switcher h1')
    const switcher = document.querySelector('.section-switcher')

    const title = switcher.querySelector('.section-title')
    expect(title, 'the only navigation at this width is missing').not.toBe(null)
    await userEvent.click(title)
    expect(document.querySelector('.section-menu'), 'the menu does not open').not.toBe(null)

    await page.viewport(900, 800)

    await vi.waitFor(() => expect(switcher.querySelector('.section-title'),
      'the switcher still repeats the strip beside it').toBe(null))
    expect(document.querySelector('.section-menu'), 'the open menu outlived the switcher').toBe(null)
    expect(switcher.querySelector('h1').textContent.trim()).toBe('Overview')
    expect(box(document.querySelector('.section-strip')).height,
      'the strip is hidden too, so this width has no navigation left').toBeGreaterThan(0)

    await page.viewport(375, 812)
    await vi.waitFor(() => expect(switcher.querySelector('.section-title')).not.toBe(null))
    expect(document.querySelector('.section-menu'), 'the menu reopened on its own').toBe(null)
  })
})
