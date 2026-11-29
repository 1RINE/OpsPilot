import tailwindcss from '@tailwindcss/vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath } from 'node:url'
import { defineConfig, loadEnv } from 'vite'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, fileURLToPath(new URL('..', import.meta.url)), [
    'OPSPILOT_PORT',
    'OPSPILOT_BACKEND_URL',
  ])
  const backend = env.OPSPILOT_BACKEND_URL || `http://127.0.0.1:${env.OPSPILOT_PORT || '8080'}`
  const proxy = {
    '/api': { target: backend },
    '/ws': { target: backend, ws: true },
  }
  return {
    plugins: [vue(), tailwindcss()],
    server: { host: '127.0.0.1', port: 15173, strictPort: true, proxy },
    preview: { host: '127.0.0.1', port: 15173, strictPort: true, proxy },
  }
})
