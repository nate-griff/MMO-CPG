import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import './index.css'
import AdminView from './views/AdminView.tsx'

// Separate entry point from main.tsx: mounts only <AdminView />, no App.tsx,
// no nav, no player views. See admin.html and vite.config.ts's
// build.rollupOptions.input for the second Vite entry this feeds.
createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <AdminView />
  </StrictMode>,
)
