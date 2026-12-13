import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { playwright } from '@vitest/browser-playwright'

export default defineConfig({
  base: '/',
  plugins: [vue()],
  build: {
    outDir: 'target/dist',
    emptyOutDir: true,
    license: { fileName: 'THIRD_PARTY_LICENSES.md' },
  },
  server: {
    port: Number(process.env.VITE_PORT || 4173),
    proxy: {
      '/api': process.env.VITE_BACKEND_URL || 'http://localhost:8000',
    },
  },
  test: {
    projects: [
      {
        extends: true,
        test: {
          name: 'unit',
          environment: 'jsdom',
          include: ['src/**/*.test.js'],
          exclude: ['src/**/*.browser.test.js'],
        },
      },
      {
        // Layout, stacking order and hit-testing do not exist in jsdom, so whatever
        // depends on them is asserted here against a real browser.
        extends: true,
        test: {
          name: 'browser',
          include: ['src/**/*.browser.test.js'],
          // Failure screenshots are build output, so they belong in the ignored target.
          attachmentsDir: 'target/vitest-attachments',
          browser: {
            enabled: true,
            headless: true,
            provider: playwright({
              // Headless Chromium refuses both halves of a clipboard round-trip without
              // these grants, whichever click the write is made from.
              contextOptions: { permissions: ['clipboard-read', 'clipboard-write'] },
            }),
            instances: [{ browser: 'chromium' }],
            screenshotDirectory: 'target/vitest-screenshots',
          },
        },
      },
    ],
  },
})
