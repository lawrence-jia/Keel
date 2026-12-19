import { createRoot } from 'react-dom/client'
import { BrowserRouter } from 'react-router-dom'
import { QueryClientProvider } from '@tanstack/react-query'
import { cache } from './api/http'
import App from './app/App'
import './ui/style.css'
import './features/runs/runs.css'
import './features/memory/memory.css'

createRoot(document.getElementById('root')!).render(
  <BrowserRouter>
    <QueryClientProvider client={cache}>
      <App />
    </QueryClientProvider>
  </BrowserRouter>,
)
import './features/access/access.css'
