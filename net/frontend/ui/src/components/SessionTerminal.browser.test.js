import { flushPromises, mount } from '@vue/test-utils'
import { userEvent } from 'vitest/browser'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { encode } from 'cbor2'

// The unit tests replace @xterm/xterm with a stub, so nothing there exercises the terminal
// itself: not that it accepts our container, not that write() ever calls its completion
// callback, and not that a byte we receive becomes a character a reader can see.
const { client } = vi.hoisted(() => ({
  client: {
    sessions: vi.fn(), sessionEvents: vi.fn(), sendSessionCommand: vi.fn(), sessionCommandStatus: vi.fn(),
  },
}))
vi.mock('../lib/orion-api.js', () => ({ createOrionClient: () => client }))

import SessionTerminal from './SessionTerminal.vue'

let wrapper
const sources = []

beforeEach(() => {
  sources.length = 0
  client.sessions.mockReset()
    .mockResolvedValue({ sessions: [{ id: 'session-1', agent: 'agent-a', state: 'RUNNING' }] })
  client.sendSessionCommand.mockReset().mockResolvedValue({ phase: 'CONFIRMED', outcome: 'SUCCEEDED' })
  client.sessionCommandStatus.mockReset()
  client.sessionEvents.mockReset().mockImplementation((id, after, signal, follow) => Promise.resolve(
    new Response(new ReadableStream({
      start(controller) {
        if (follow) sources.push(controller)
        else controller.close()
      },
    }), { headers: { 'Content-Type': 'application/cbor-seq' } }),
  ))
  wrapper = mount(SessionTerminal, {
    attachTo: document.body,
    props: { token: 'token', onSelectSession: (sessionId) => wrapper.setProps({ sessionId }) },
  })
})

afterEach(() => {
  wrapper.unmount()
})

async function open() {
  await flushPromises()
  await wrapper.get('select[aria-label="Session"]').setValue('session-1')
  await wrapper.get('form').trigger('submit')
  await flushPromises()
  return wrapper.get('.terminal-viewport').element
}

describe('Session terminal in a browser', () => {
  it('renders the bytes it receives and carries on to the next record', async () => {
    const viewport = await open()
    const screen = viewport.querySelector('.xterm-screen')

    expect(screen, 'xterm never opened in the container').not.toBe(null)
    expect(screen.getBoundingClientRect().width, 'the terminal has no width to draw in').toBeGreaterThan(0)

    sources[0].enqueue(encode([1, 0x100, new TextEncoder().encode('Orion ready\r\n')]))
    // followSessionTerminal awaits write()'s completion callback before the next record, so a
    // terminal that never calls back leaves this resize unapplied however long we wait.
    sources[0].enqueue(encode([2, 0x102, [100, 30]]))

    await vi.waitFor(() => expect(viewport.innerText, 'the received bytes were never drawn')
      .toContain('Orion ready'))
    await vi.waitFor(() => expect(viewport.querySelectorAll('.xterm-rows > div'),
      'the journal resize never reached the grid').toHaveLength(30))
  })

  it('sends what the reader actually types once the handoff enables input', async () => {
    const viewport = await open()

    await userEvent.click(viewport)
    await userEvent.keyboard('hi')

    const sent = client.sendSessionCommand.mock.calls.map(([, command]) => command.bytes)
    expect(sent, 'the keystrokes never left the terminal').toEqual(['aA==', 'aQ=='])
  })
})
