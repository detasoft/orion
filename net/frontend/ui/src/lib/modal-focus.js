/**
 * Keeps keyboard focus inside a dialog for as long as it is mounted.
 *
 * Usage: <form class="modal" v-modal-focus>
 *
 * mounted:   remembers the focused element and moves focus into the dialog — to the
 *            control carrying `autofocus` when there is one, else the first control.
 * while on:  Tab and Shift+Tab wrap around the dialog's own controls instead of
 *            reaching the page behind the overlay.
 * unmounted: returns focus to the remembered element if it is still in the document.
 */

const FOCUSABLE = 'a[href], button, input, select, textarea, [tabindex]'

const openedFrom = new WeakMap()

function controlsOf(dialog) {
  const controls = []
  for (const control of dialog.querySelectorAll(FOCUSABLE)) {
    // Tab skips what is disabled, taken out of the order, or collapsed by the layout.
    if (control.disabled || control.tabIndex < 0) continue
    if (!control.offsetWidth && !control.offsetHeight) continue
    controls.push(control)
  }
  return controls
}

function containTab(event) {
  if (event.key !== 'Tab') return
  const dialog = event.currentTarget
  const controls = controlsOf(dialog)
  if (controls.length === 0) return

  const first = controls[0]
  const last = controls[controls.length - 1]
  const current = document.activeElement
  if (event.shiftKey ? current === first : current === last) {
    event.preventDefault()
    ;(event.shiftKey ? last : first).focus()
  }
}

export const vModalFocus = {
  mounted(dialog) {
    openedFrom.set(dialog, document.activeElement)
    dialog.addEventListener('keydown', containTab)
    const controls = controlsOf(dialog)
    const entry = controls.find((control) => control.hasAttribute('autofocus')) ?? controls[0]
    entry?.focus()
  },
  unmounted(dialog) {
    dialog.removeEventListener('keydown', containTab)
    const opener = openedFrom.get(dialog)
    openedFrom.delete(dialog)
    if (opener?.isConnected) opener.focus()
  },
}
