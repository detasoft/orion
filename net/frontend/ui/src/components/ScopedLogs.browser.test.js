import { mount } from '@vue/test-utils'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'

const client = { scopedLogFiles: vi.fn(), scopedLog: vi.fn() }
vi.mock('../lib/orion-api.js', () => ({ createOrionClient: vi.fn(() => client) }))

import ScopedLogs from './ScopedLogs.vue'

const MATCHING_LINE = 320
const text = Array.from(
  { length: 400 },
  (line, index) => (index === MATCHING_LINE ? `line ${index} IllegalStateException` : `line ${index}`),
).join('\n')

let wrapper

beforeEach(() => {
  vi.clearAllMocks()
  client.scopedLogFiles.mockResolvedValue([{ id: 'acme-certificate', file: 'current.log', size: text.length }])
  client.scopedLog.mockResolvedValue({ text, nextOffset: text.length, more: false, version: 'one' })
})

afterEach(() => {
  wrapper?.unmount()
})

async function openLog() {
  wrapper = mount(ScopedLogs, { props: { token: 'token' }, attachTo: document.body })
  await vi.waitFor(() => expect(wrapper.find('select[aria-label="Log file"]').exists()).toBe(true))
  await wrapper.get('select[aria-label="Log file"]').setValue('0')
  await vi.waitFor(() => expect(wrapper.find('pre[aria-label="Log text"]').exists()).toBe(true))
  return wrapper.get('pre[aria-label="Log text"]').element
}

it('scrolls the loaded log down to the line it matched', async () => {
  const output = await openLog()

  // Without a line box to measure, the component scrolls by NaN and silently stays put,
  // which is exactly what a jsdom run cannot tell apart from working.
  const lineHeight = parseFloat(getComputedStyle(output).lineHeight)
  expect(lineHeight, 'the log text declares no line height to scroll by').toBeGreaterThan(0)
  expect(output.scrollHeight, 'the log text is too short to scroll at all').toBeGreaterThan(output.clientHeight)
  expect(output.scrollTop).toBe(0)

  await wrapper.get('input[aria-label="Find in loaded log text"]').setValue('IllegalStateException')
  await wrapper.get('form.log-search').trigger('submit')

  expect(output.scrollTop).toBeCloseTo(MATCHING_LINE * lineHeight, 0)
  expect(window.getSelection().toString()).toBe('IllegalStateException')
})
