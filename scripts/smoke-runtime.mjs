// Starts the sidecar on a bundled Java runtime with an empty library and waits for it to be ready.
// Verifies CoverProxyServer listens on 127.0.0.1 under preferIPv6Addresses=system and a fresh profile starts with Incognito off.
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
  [
    "-Djava.awt.headless=true",
    "-Djava.net.useSystemProxies=true",
    "-Djava.net.preferIPv6Addresses=system",
    "-cp",
    join(root, "sidecar", "lib", "*"),
    "io.grimoire.desktop.DaemonMainKt",
    "--chapter-protocol", "1",
    "--data",
    data,
  ],
  { stdio: ["pipe", "pipe", "inherit"] },
);

const pending = new Set(["ready", "coverProxy", "state"]);
let failed = false;
const timer = setTimeout(() => fail(`Timed out waiting for: ${[...pending].join(", ")}`), 60_000);

function cleanup() {
  try {
    rmSync(data, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  } catch (err) {
    console.error(`Could not remove ${data}: ${err.message}`);
  }
}

function fail(message) {
  if (failed) return;
  failed = true;
  clearTimeout(timer);
  console.error(message);
  const done = () => {
    cleanup();
    process.exit(1);
  };
  if (child.exitCode !== null || child.signalCode !== null) {
    done();
    return;
  }
  const force = setTimeout(done, 3_000);
  force.unref();
  child.once("exit", () => {
    clearTimeout(force);
    done();
  });
  child.kill();
}

function maybeShutdown() {
  if (!failed && pending.size === 0 && !child.stdin.writableEnded) {
    child.stdin.end('{"method":"shutdown"}\n');
  }
}

async function verifyCoverProxy(coverBaseUrl) {
  if (typeof coverBaseUrl !== "string" || !/^http:\/\/127\.0\.0\.1:\d+$/.test(coverBaseUrl)) {
    fail(`Unexpected coverBaseUrl: ${JSON.stringify(coverBaseUrl)}`);
    return;
  }
  try {
    const response = await fetch(`${coverBaseUrl}/cover`, { signal: AbortSignal.timeout(5_000) });
    if (response.status !== 400) {
      fail(`CoverProxyServer returned unexpected HTTP ${response.status} from ${coverBaseUrl}/cover`);
      return;
    }
    pending.delete("coverProxy");
    maybeShutdown();
  } catch (err) {
    fail(`CoverProxyServer at ${coverBaseUrl}/cover was unreachable: ${err.message}`);
  }
}

child.on("error", (err) => fail(`Could not start ${java}: ${err.message}`));
child.on("exit", (code) => {
  if (failed) return;
  clearTimeout(timer);
  if (pending.size > 0 || code !== 0) {
    fail(`Sidecar exited with code ${code} (pending: ${[...pending].join(", ") || "none"})`);
    return;
  }
  cleanup();
  console.log("Bundled runtime OK");
});

createInterface({ input: child.stdout }).on("line", (line) => {
  if (failed || !line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.type === "ready" && pending.has("ready")) {
    pending.delete("ready");
    void verifyCoverProxy(msg.coverBaseUrl);
  } else if (msg.type === "state" && pending.has("state")) {
    if (msg.state?.historyRecording !== true) {
      fail(`Fresh profile started with Incognito active (historyRecording=${JSON.stringify(msg.state?.historyRecording)})`);
      return;
    }
    pending.delete("state");
    maybeShutdown();
  }
});
