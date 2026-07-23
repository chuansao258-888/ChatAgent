import { defineConfig } from "vite";
import react from "@vitejs/plugin-react-swc";
import tailwindcss from "@tailwindcss/vite";

export default defineConfig({
  plugins: [react(), tailwindcss()],
  test: {
    environment: "jsdom",
    setupFiles: "./src/test/setup.ts",
    css: false,
    include: [
      "src/**/*.{test,spec}.{ts,tsx}",
      "e2e/helpers/**/*.{test,spec}.{ts,tsx}",
    ],
  },
});
