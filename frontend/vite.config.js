import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [
    vue({
      template: {
        compilerOptions: { isCustomElement: tag => tag.startsWith('m3e-') },
      },
    }),
  ],
  build: {
    outDir: '../static/vue',
    emptyOutDir: true,
    rollupOptions: {
      input: {
        app: 'src/main.js',
        editor: 'src/editor.js',
      },
      output: {
        entryFileNames: '[name].js',
        assetFileNames: '[name][extname]',
      },
    },
  },
})
