import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { playwright } from '@vitest/browser-playwright'
import { execFileSync } from 'node:child_process'
import { appendFileSync, mkdirSync } from 'node:fs'
import { dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const devProcessRecord = {
  name: 'orion-dev-process-record',
  configureServer(server) {
    if (server.config.mode === 'test' || !server.httpServer) return
    server.httpServer.once('listening', () => {
      const journal = process.env.ORION_DEV_PROCESS_LOG
        || fileURLToPath(new URL('../../../target/dev-processes/processes.tsv', import.meta.url))
      const address = server.httpServer.address()
      if (!address || typeof address === 'string') return
      const home = server.config.root
      if (/[\t\r\n]/.test(home)) return
      try {
        const started = execFileSync('ps', ['-p', String(process.pid), '-o', 'lstart='], {
          encoding: 'utf8', env: { ...process.env, LC_ALL: 'C', TZ: 'UTC' },
        }).trim().replace(/ +/g, ' ')
        const row = ['vite', process.pid, started, address.port, home].join('\t')
        mkdirSync(dirname(journal), { recursive: true })
        appendFileSync(journal, `start\t${row}\n`)
        function stop() {
          process.off('exit', stop)
          server.httpServer.off('close', stop)
          try {
            appendFileSync(journal, `stop\t${row}\n`)
          } catch (error) {
            server.config.logger.warn(`Could not record Vite shutdown: ${error.message}`)
          }
        }
        server.httpServer.once('close', stop)
        process.once('exit', stop)
      } catch (error) {
        server.config.logger.warn(`Could not record Vite startup: ${error.message}`)
      }
    })
  },
}

export default defineConfig({
  base: '/',
  plugins: [vue(), devProcessRecord],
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
