import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import App from './App';
import { applyThemePreference, readStoredTheme } from './components/ThemeToggle';
import './styles.css';

applyThemePreference(readStoredTheme());

const root = document.getElementById('root');
if (!root) {
  throw new Error('the #root element is missing');
}

createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
