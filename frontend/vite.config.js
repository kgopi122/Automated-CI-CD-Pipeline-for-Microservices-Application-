import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';
import path from 'path';

export default defineConfig(({ mode }) => {
  const rootEnv = loadEnv(mode, path.resolve(__dirname, '..'), '');
  const localEnv = loadEnv(mode, process.cwd(), '');
  const targetPort = localEnv.VITE_BACKEND_PORT || rootEnv.SERVER_PORT || localEnv.SERVER_PORT || '8081';
  const target = localEnv.VITE_API_URL || `http://localhost:${targetPort}`;

  return {
    plugins: [react()],
    server: {
      port: 5173,
      proxy: {
        '/api': {
          target,
          changeOrigin: true,
        },
      },
    },
  };
});
