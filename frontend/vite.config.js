import { fileURLToPath } from "node:url"
import tailwindcss from "@tailwindcss/vite"
import react from "@vitejs/plugin-react"
import { defineConfig } from "vite"

// https://vite.dev/config/
export default defineConfig({
  plugins: [react(), tailwindcss()],
  resolve: {
    alias: {
      // __dirname does not exist in an ES module; resolve relative to this file's URL instead.
      "@": fileURLToPath(new URL("./src", import.meta.url)),
    },
  },
  server: {
    proxy: {
      // Vite matches a key as a prefix: without the trailing slash, /apiary would be passed on too.
      "/api/": {
        // Not "localhost": it may resolve to ::1, and the backend listens on 127.0.0.1 only.
        target: "http://127.0.0.1:9000",
        // The backend must see the Host the browser used, so that it matches Origin.
        changeOrigin: false,
      },
    },
  },
})