import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

const sfu = 'http://127.0.0.1:8092'
// Subpath: npm run build:sfu  →  vite --base=/sfu/
// Or: SFU_BASE=/sfu/ vite build  (CLI --base wins over this)

export default defineConfig({
  base: process.env.SFU_BASE || '/',
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url))
    }
  },
  server: {
    host: true, // 0.0.0.0 — allow phone / LAN access (not only localhost)
    port: 5173,
    proxy: {
      '/api': { target: sfu, changeOrigin: true },
      '/ws': { target: sfu, ws: true, changeOrigin: true }
    }
  },
  preview: {
    host: true,
    port: 5173,
    proxy: {
      '/api': { target: sfu, changeOrigin: true },
      '/ws': { target: sfu, ws: true, changeOrigin: true }
    }
  },
  build: {
    rollupOptions: {
      input: {
        main: fileURLToPath(new URL('./index.html', import.meta.url)),
        demo: fileURLToPath(new URL('./demo/index.html', import.meta.url))
      }
    }
  }
})
