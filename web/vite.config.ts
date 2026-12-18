import { execSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { defineConfig } from "vite";

const WEB_DIR = fileURLToPath(new URL(".", import.meta.url));

// Stamps each build with its git commit and time, shown in the page footer. "dirty" means web/ had
// uncommitted changes, so the commit alone doesn't describe the build.
function git(args: string): string {
  try {
    return execSync(`git ${args}`, { cwd: WEB_DIR, stdio: ["ignore", "pipe", "ignore"] }).toString().trim();
  } catch {
    return "";
  }
}

const buildInfo = {
  commit: git("rev-parse --short HEAD") || "unknown",
  dirty: git("status --porcelain -- .") !== "",
  builtAt: new Date().toISOString(),
};

export default defineConfig({
  define: {
    __BUILD_INFO__: JSON.stringify(buildInfo),
  },
  build: {
    outDir: "dist",
    emptyOutDir: true,
    target: "es2022",
  },
});
