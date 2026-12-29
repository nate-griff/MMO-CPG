/// <reference types="vitest/config" />
import { resolve } from 'node:path'
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

export default defineConfig({
  plugins: [react()],
  build: {
    rollupOptions: {
      // Two genuinely separate SPA entries in one build: index.html (the
      // player dashboard, main.tsx -> <App />) and admin.html (the
      // admin-only SPA, admin-main.tsx -> <AdminView /> alone, no nav, no
      // player views, no App.tsx involvement at all). Since App.tsx no
      // longer imports AdminView, Rollup's module graph for the "main"
      // entry has zero references to admin code -- the player bundle
      // genuinely never ships it, rather than shipping it inert behind a
      // client-side view check the way the single-bundle design this
      // replaces did.
      //
      // That's module-graph isolation only, though -- it is NOT artifact
      // isolation. `vite build` still emits both entries' HTML + JS into
      // this same dist/ directory, sharing a common runtime chunk; nothing
      // here keeps admin.html out of a player-facing deploy. The actual
      // artifact-level separation is a post-build filter step
      // (scripts/split-dashboard-dist.sh) that vault-worker's
      // `npm run assets` runs on its own copy of dist/ for each host.
      input: {
        main: resolve(__dirname, 'index.html'),
        admin: resolve(__dirname, 'admin.html'),
      },
    },
  },
  server: {
    proxy: {
      // `npm run dev` in vault-worker serves both hosts on one port, told
      // apart by name (see vault-worker/.dev.vars.example).
      '/api': 'http://localhost:8080',
      // Sign-in goes through the player host for both apps here. Cookies
      // ignore the port, so the session it sets works on this server too, and
      // on /admin if the account is an administrator.
      '/auth': 'http://localhost:8080',
      '/admin/': 'http://127.0.0.1:8080',
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/setupTests.ts'],
  },
})
