// SPDX-License-Identifier: Apache-2.0
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { resolve } from 'path'

// 构建产物直接输出到 tunlink-server-web 的 assembly 目录（打包进 distribution/web）
export default defineConfig({
  plugins: [vue()],
  base: './',
  build: {
    outDir: resolve(__dirname, '../tunlink-server-web/target/web'),
    emptyOutDir: true,
    chunkSizeWarningLimit: 1500
  },
  server: {
    port: 5173,
    proxy: {
      '/login': { target: 'http://127.0.0.1:8090', changeOrigin: true },
      '/logout': { target: 'http://127.0.0.1:8090', changeOrigin: true },
      '/config': { target: 'http://127.0.0.1:8090', changeOrigin: true },
      '/metrics': { target: 'http://127.0.0.1:8090', changeOrigin: true }
    }
  }
})
