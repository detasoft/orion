import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import AppearancePanel from './AppearancePanel.vue'
import { THEMES } from '../themes/index.js'

const appearance = { theme: 'azure', mode: 'light', status: 'all' }

describe('appearance panel', () => {
  it('offers every shipped theme and marks the selected one', () => {
    const panel = mount(AppearancePanel, { props: { appearance } })
    const names = panel.findAll('.appearance-theme-name').map((name) => name.text())
    expect(names).toEqual(THEMES.map((theme) => theme.name))
    expect(panel.find('.appearance-theme.selected .appearance-theme-name').text()).toBe('Azure')
  })

  it('reports a chosen theme without discarding the other two settings', async () => {
    const panel = mount(AppearancePanel, { props: { appearance: { ...appearance, status: 'accent' } } })
    await panel.findAll('.appearance-theme')[3].trigger('click')
    expect(panel.emitted('update')[0][0]).toEqual({ theme: THEMES[3].id, mode: 'light', status: 'accent' })
  })

  it('reports a chosen mode', async () => {
    const panel = mount(AppearancePanel, { props: { appearance } })
    await panel.findAll('.appearance-row.inline')[0].findAll('.appearance-option')[2].trigger('click')
    expect(panel.emitted('update')[0][0]).toEqual({ ...appearance, mode: 'system' })
  })
})
