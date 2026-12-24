// Starts the sidecar on a bundled Java runtime with an empty library and waits for it to be ready.
// Usage: node scripts/smoke-runtime.mjs [directory containing jre/ and sidecar/]
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { createInterface } from "node:readline";

const root = resolve(process.argv[2] ?? "src-tauri/resources");
const java = join(root, "jre", "bin", process.platform === "win32" ? "java.exe" : "java");
const data = mkdtempSync(join(tmpdir(), "grimoire-smoke-"));
const child = spawn(
  java,
  ["-Djava.awt.headless=true", "-Djava.net.useSystemProxies=true", "-Djava.net.preferIPv6Addresses=system", "-cp", join(root, "sidecar", "lib", "*"), "io.grimoire.desktop.DaemonMainKt", "--data", data],
  { stdio: ["pipe", "pipe", "inherit"] },
);

const pending = new Set(["ready", "state"]);
const timer = setTimeout(() => fail(`Timed out waiting for: ${[...pending].join(", ")}`), 60_000);

function fail(message) {
  console.error(message);
  child.kill();
  process.exit(1);
}

child.on("error", (err) => fail(`Could not start ${java}: ${err.message}`));
child.on("exit", (code) => {
  clearTimeout(timer);
  if (pending.size > 0 || code !== 0) fail(`Sidecar exited with code ${code}`);
  rmSync(data, { recursive: true, force: true });
  console.log("Bundled runtime OK");
});
createInterface({ input: child.stdout }).on("line", (line) => {
  pending.delete(JSON.parse(line).type);
  if (pending.size === 0 && !child.stdin.writableEnded) child.stdin.end('{"method":"shutdown"}\n');
});
