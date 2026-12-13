// Starts a packaged app with an empty data folder and waits for its engine to create the library.
// This covers what smoke-runtime.mjs cannot: whether the installed app finds its own Java and JARs.
// Usage: node scripts/smoke-app.mjs <executable>
import { spawn } from "node:child_process";
import { existsSync, mkdtempSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";

const data = mkdtempSync(join(tmpdir(), "grimoire-smoke-"));
// Hide any system Java, which would otherwise stand in for a missing bundled one.
const env = { ...process.env, GRIMOIRE_DATA_DIR: data, PATH: process.platform === "win32" ? "" : "/usr/bin:/bin" };
delete env.JAVA_HOME;
const app = spawn(resolve(process.argv[2]), [], { env, stdio: "inherit" });

let failure = null;
app.on("error", (err) => (failure = err.message));
app.on("exit", (code) => (failure ??= `App exited early with code ${code}`));

let started = false;
for (let i = 0; i < 120 && !failure && !started; i++) {
  await sleep(500);
  started = existsSync(join(data, "library.sqlite"));
}
// Catch an app or engine that starts and then falls over.
if (started) await sleep(3000);
app.removeAllListeners("exit");
app.kill();

if (failure || !started) {
  console.error(failure ?? "The engine did not create its library within 60 seconds.");
  process.exit(1);
}
console.log("Packaged app OK");
process.exit(0);
