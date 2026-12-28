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
      // (scripts/split-dashboard-dist.sh) that the Dockerfile and
      // ci-vault.yml each run against their own copy of dist/ to strip the
      // entry that doesn't belong -- see that script and the Dockerfile's
      // vault-build stage for how the split and its guarantees actually
      // work.
      input: {
        main: resolve(__dirname, 'index.html'),
        admin: resolve(__dirname, 'admin.html'),
      },
    },
  },
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/auth': 'http://localhost:8080',
      // The admin SPA's own API calls (adminApi.ts, relative /admin/...
      // paths) need to reach the admin listener during `npm run dev`.
      // Note: /auth above still only proxies to the player listener
      // (:8080) -- both routers register the same /auth/discord/login and
      // /auth/discord/callback paths, and Vite's dev proxy can only bind
      // one target per path prefix, so admin login can't be fully
      // exercised through the dev server's single origin the way it can
      // in production (where the two routers are genuinely different
      // hostnames). Testing admin login locally means hitting the admin
      // listener directly (e.g. http://localhost:8081/auth/discord/login)
      // rather than going through http://localhost:5173/admin.html.
      '/admin': 'http://localhost:8081',
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/setupTests.ts'],
  },
})
