// Starts a packaged app with an empty data folder and waits for its engine to report ready.
// This covers what smoke-runtime.mjs cannot: whether the installed app finds its own Java and JARs.
// Usage: node scripts/smoke-app.mjs <executable>
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { setTimeout as sleep } from "node:timers/promises";

const data = mkdtempSync(join(tmpdir(), "grimoire-smoke-"));
const app = spawn(resolve(process.argv[2]), [], {
  env: { ...process.env, GRIMOIRE_DATA_DIR: data },
  stdio: ["ignore", "inherit", "pipe"],
});

let java = null;
let ready = false;
let failure = null;
app.on("error", (err) => (failure = err.message));
app.on("exit", (code) => (failure ??= `App exited early with code ${code}`));
createInterface({ input: app.stderr }).on("line", (line) => {
  console.error(line);
  if (line.startsWith("[sidecar] starting ")) java = line.slice("[sidecar] starting ".length);
  if (line === "[sidecar] ready") ready = true;
  if (line.startsWith("[sidecar] exited")) failure ??= line;
});

for (let i = 0; i < 120 && !failure && !ready; i++) await sleep(500);
if (!failure && !ready) failure = "The engine was not ready within 60 seconds.";
// The app falls back to a system Java, which would hide a missing bundled one.
if (!failure && !/[\\/]jre[\\/]bin[\\/]java(\.exe)?$/.test(java ?? "")) failure = `Not using the bundled Java: ${java}`;

// Catch an app or engine that starts and then falls over.
if (!failure) await sleep(3000);

app.removeAllListeners("exit");
app.kill();
// The engine exits when the app does, but may hold its files open for a moment.
await sleep(2000);
try {
  rmSync(data, { recursive: true, force: true, maxRetries: 5, retryDelay: 500 });
} catch (err) {
  console.error(`Could not remove ${data}: ${err.message}`);
}

console[failure ? "error" : "log"](failure ?? "Packaged app OK");
process.exit(failure ? 1 : 0);
