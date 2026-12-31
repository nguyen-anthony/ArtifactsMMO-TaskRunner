import { defineConfig } from 'vite'
import { svelte } from '@sveltejs/vite-plugin-svelte'

// In dev, `npm run dev` serves the UI on :5173 and forwards /api to the Kotlin server on :8080,
// so the browser sees a single origin (the session cookie then works without CORS).
// In production Caddy does the same job: static files from dist/, /api proxied to the backend.
export default defineConfig({
  plugins: [svelte()],
  server: {
    // VITE_API_TARGET points a dev UI at another backend: a beta instance on :8081, or the home
    // PC over Tailscale (https://<pc>.<tailnet>.ts.net). Remote targets need their own Host header.
    proxy: {
      '/api': {
        target: process.env.VITE_API_TARGET ?? 'http://localhost:8080',
        changeOrigin: !/^https?:\/\/(localhost|127\.0\.0\.1)(:|\/|$)/.test(process.env.VITE_API_TARGET ?? 'http://localhost'),
      },
    },
  },
})
