import { defineConfig } from 'vitest/config';
import react from '@vitejs/plugin-react';

const gateway = 'http://127.0.0.1:8088';

export default defineConfig({
  plugins: [react()],
  server: {
    host: '127.0.0.1',
    port: 5173,
    strictPort: true,
    proxy: {
      '/auth': gateway,
      '/jobs': gateway,
      '/search': gateway,
      '/applications': gateway,
      '/notifications': gateway,
      '/users': gateway,
    },
  },
  build: {
    outDir: 'dist',
    assetsInlineLimit: 0,
    cssCodeSplit: false,
    modulePreload: {
      polyfill: false,
    },
  },
  test: {
    environment: 'node',
  },
});
