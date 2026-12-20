import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [
    vue(),
    {
      name: 'build-revision',
      apply: 'build',
      transformIndexHtml(html) {
        const revision = process.env.SQW_REVISION || ''
        if (!/^[0-9a-f]{40}$/.test(revision)) return html
        return {
          html,
          tags: [{ tag: 'meta', attrs: { name: 'git-revision', content: revision }, injectTo: 'head' }],
        }
      },
    },
  ],
  server: {
    host: '0.0.0.0',
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8081',
        changeOrigin: true,
      },
      '/ai': {
        target: 'http://localhost:8000',
        changeOrigin: true,
        rewrite: (path) => path.replace(/^\/ai/, ''),
      },
    },
  },
  build: {
    chunkSizeWarningLimit: 2500,
  },
})
