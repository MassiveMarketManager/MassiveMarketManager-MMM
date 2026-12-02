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
})