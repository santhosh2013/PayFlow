import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export function proxyForMode(mode: string): Record<string, { target: string; changeOrigin: boolean }> {
  if (mode !== 'local-demo') return { '/api': { target: 'http://localhost:8080', changeOrigin: false } };
  const routes: Array<[string, number]> = [
    ['/api/auth', 8081], ['/api/admin/accounts', 8082], ['/api/accounts', 8082],
    ['/api/admin/reconciliation', 8086], ['/api/admin/transfers', 8083], ['/api/transfers', 8083],
    ['/api/notifications', 8085],
  ];
  return Object.fromEntries(routes.map(([path, port]) => [path, { target: `http://127.0.0.1:${port}`, changeOrigin: false }]));
}

export default defineConfig(({ mode }) => ({
  plugins: [react()],
  server: { proxy: proxyForMode(mode) },
}));
