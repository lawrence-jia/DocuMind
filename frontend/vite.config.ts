import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
const proxy = {
  '^/api/documind(?:/|$)': {
    target: process.env.API_ORIGIN || 'http://127.0.0.1:9090',
    changeOrigin: true,
    timeout: 0,
    proxyTimeout: 0,
  },
}
export default defineConfig({
  plugins: [react()],
  server: { host: '127.0.0.1', port: 5181, strictPort: true, proxy },
  preview: { proxy },
})
