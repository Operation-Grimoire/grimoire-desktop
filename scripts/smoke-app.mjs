// Starts a packaged app with an empty data folder and waits for its engine to report ready.
// This covers what smoke-runtime.mjs cannot: whether the installed app finds its own Java and JARs,
// whether a Linux AppImage launches cleanly without AppDir-polluted LD_LIBRARY_PATH or duplicate JRE
// shared libraries in usr/lib, and whether the packaged sidecar's CoverProxyServer and fresh-profile
// defaults (Incognito off) work end-to-end.
// Usage: node scripts/smoke-app.mjs <executable>
import { execFileSync, spawn } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { basename, dirname, join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { setTimeout as sleep } from "node:timers/promises";
import { fileURLToPath, pathToFileURL } from "node:url";

const CRITICAL_JRE_LIBS = new Set(["libjvm.so", "libnet.so", "libnio.so", "libjli.so", "libjava.so"]);

/** Lexically normalizes a POSIX absolute path (collapses //, ., and ..); returns null if not absolute. */
export function normalizePosixPath(path) {
  if (typeof path !== "string" || !path.startsWith("/")) return null;
  const parts = [];
  for (const segment of path.split("/")) {
    if (segment === "" || segment === ".") continue;
    if (segment === "..") {
      parts.pop();
    } else {
      parts.push(segment);
    }
  }
  return `/${parts.join("/")}`;
}

/** True when POSIX path `candidate` is equal to or inside `root` (matching whole path segments). */
export function isUnderDir(candidate, root) {
  const normCandidate = normalizePosixPath(candidate);
  const normRoot = normalizePosixPath(root);
  if (!normCandidate || !normRoot || normRoot === "/") return false;
  return normCandidate === normRoot || normCandidate.startsWith(`${normRoot}/`);
}

/** Returns sorted filenames present in both AppImage `usr/lib` and bundled `jre/`. */
export function findDuplicateJreLibs(usrLibEntries, jreLibNames) {
  const jreSet = new Set(jreLibNames);
  const dupes = [];
  for (const name of usrLibEntries) {
    if (jreSet.has(name)) dupes.push(name);
  }
  return dupes.sort();
}

/** Parses a NUL-separated `/proc/<pid>/environ` buffer or string into a Map. */
export function parseProcEnviron(raw) {
  const text = Buffer.isBuffer(raw) ? raw.toString("utf8") : String(raw);
  const env = new Map();
  for (const entry of text.split("\0")) {
    if (!entry) continue;
    const eq = entry.indexOf("=");
    if (eq > 0) env.set(entry.slice(0, eq), entry.slice(eq + 1));
  }
  return env;
}

/** Audits a running Linux JRE sidecar's environment for `$APPDIR`-polluted library/module variables. */
export function auditJavaProcessEnv(envMap, appDir) {
  const errors = [];
  const normAppDir = normalizePosixPath(appDir);
  const grimoireDir = normAppDir ? `${normAppDir}/usr/lib/Grimoire` : null;
  const ld = envMap.get("LD_LIBRARY_PATH");
  if (ld) {
    // OpenJDK's libjli.so may prepend its own <jre>/lib* paths when a caller had a custom
    // LD_LIBRARY_PATH; those stay inside AppDir/usr/lib/Grimoire and never shadow AppDir/usr/lib.
    const polluted = ld
      .split(":")
      .filter((p) => isUnderDir(p, appDir) && (!grimoireDir || !isUnderDir(p, grimoireDir)));
    if (polluted.length > 0) {
      errors.push(`Sidecar inherited APPDIR-polluted LD_LIBRARY_PATH entries: ${polluted.join(", ")}`);
    }
  }
  const gio = envMap.get("GIO_MODULE_DIR");
  if (gio && isUnderDir(gio, appDir)) {
    errors.push(`Sidecar inherited APPDIR-polluted GIO_MODULE_DIR: ${gio}`);
  }
  const schemas = envMap.get("GSETTINGS_SCHEMA_DIR");
  if (schemas) {
    const polluted = schemas.split(":").filter((p) => isUnderDir(p, appDir));
    if (polluted.length > 0) {
      errors.push(`Sidecar inherited APPDIR-polluted GSETTINGS_SCHEMA_DIR entries: ${polluted.join(", ")}`);
    }
  }
  return errors;
}

/** Audits `/proc/<pid>/maps` of a running Linux JRE sidecar for shadowed or duplicated JRE shared libraries. */
export function auditJavaProcessMaps(mapsText, appDir, jreLibNames = CRITICAL_JRE_LIBS) {
  const jreSet = new Set(jreLibNames);
  const normAppDir = normalizePosixPath(appDir);
  const usrLibDir = normAppDir ? `${normAppDir}/usr/lib` : null;
  const jreDir = usrLibDir ? `${usrLibDir}/Grimoire/jre` : null;
  const byName = new Map();
  const shadowed = new Set();

  for (const line of mapsText.split("\n")) {
    const slash = line.indexOf("/");
    if (slash < 0) continue;
    const rawPath = line.slice(slash).trim().replace(/ \(deleted\)$/, "");
    const normPath = normalizePosixPath(rawPath);
    if (!normPath) continue;
    const name = basename(normPath);
    if (jreSet.has(name) && usrLibDir && isUnderDir(normPath, usrLibDir) && !isUnderDir(normPath, jreDir)) {
      shadowed.add(normPath);
    }
    if (CRITICAL_JRE_LIBS.has(name)) {
      let paths = byName.get(name);
      if (!paths) {
        paths = new Set();
        byName.set(name, paths);
      }
      paths.add(normPath);
    }
  }

  const errors = [];
  if (shadowed.size > 0) {
    errors.push(`Sidecar loaded shadowed JRE libraries from AppDir/usr/lib: ${[...shadowed].sort().join(", ")}`);
  }
  for (const [name, paths] of [...byName.entries()].sort()) {
    if (paths.size > 1) {
      errors.push(`Sidecar loaded multiple copies of ${name}: ${[...paths].sort().join(", ")}`);
    }
  }
  return errors;
}

function collectSharedLibNames(dir) {
  const names = new Set();
  const stack = [dir];
  while (stack.length > 0) {
    const current = stack.pop();
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const full = join(current, entry.name);
      if (entry.isDirectory()) {
        stack.push(full);
      } else if (/\.so(\.|$)/.test(entry.name)) {
        names.add(entry.name);
      }
    }
  }
  return names;
}

function findSidecarJavaPid(dataDir) {
  for (const entry of readdirSync("/proc")) {
    if (!/^\d+$/.test(entry)) continue;
    try {
      const args = readFileSync(`/proc/${entry}/cmdline`, "utf8").split("\0");
      const hasMain = args.includes("io.grimoire.desktop.DaemonMainKt");
      const dataIdx = args.indexOf("--data");
      if (hasMain && dataIdx >= 0 && args[dataIdx + 1] === dataDir) {
        return Number(entry);
      }
    } catch {
      // Process exited or belongs to another user.
    }
  }
  return null;
}

async function stopProcessTree(child) {
  child.removeAllListeners("exit");
  if (child.exitCode !== null || child.signalCode !== null) return;

  const exited = new Promise((resolveExit) => {
    child.once("exit", () => resolveExit(true));
  });

  if (process.platform !== "win32" && child.pid) {
    try {
      process.kill(-child.pid, "SIGTERM");
    } catch {
      child.kill("SIGTERM");
    }
  } else {
    child.kill();
  }

  const closedCleanly = await Promise.race([exited, sleep(4_000).then(() => false)]);
  if (!closedCleanly) {
    if (process.platform !== "win32" && child.pid) {
      try {
        process.kill(-child.pid, "SIGKILL");
      } catch {
        child.kill("SIGKILL");
      }
    } else {
      child.kill("SIGKILL");
    }
    await Promise.race([exited, sleep(2_000)]);
  }
}

async function runSmoke(targetArg) {
  if (!targetArg) {
    console.error("Usage: node scripts/smoke-app.mjs <executable>");
    process.exit(1);
  }
  const target = resolve(targetArg);
  const isLinuxAppImage = process.platform === "linux" && target.endsWith(".AppImage");
  const smokeRoot = mkdtempSync(join(tmpdir(), "grimoire-smoke-"));
  const data = join(smokeRoot, "data");
  const xdgData = join(smokeRoot, "xdg-data");
  const xdgConfig = join(smokeRoot, "xdg-config");
  const childTmp = join(smokeRoot, "tmp");
  for (const dir of [data, xdgData, xdgConfig, childTmp]) mkdirSync(dir, { recursive: true });

  const childEnv = {
    ...process.env,
    GRIMOIRE_DATA_DIR: data,
    ...(process.platform === "linux"
      ? {
          XDG_DATA_HOME: xdgData,
          XDG_CONFIG_HOME: xdgConfig,
          TMPDIR: childTmp,
        }
      : {}),
  };
  if (isLinuxAppImage) {
    // AppImage runtime treats any defined APPIMAGE_EXTRACT_AND_RUN (even "0") as extract-and-run.
    if (process.env.APPIMAGE_EXTRACT_AND_RUN === undefined) {
      childEnv.APPIMAGE_EXTRACT_AND_RUN = "1";
    } else if (process.env.APPIMAGE_EXTRACT_AND_RUN === "" || process.env.APPIMAGE_EXTRACT_AND_RUN === "0") {
      delete childEnv.APPIMAGE_EXTRACT_AND_RUN;
    }
  }

  let app = null;
  let java = null;
  let ready = false;
  let failure = null;

  try {
    app = spawn(target, [], {
      env: childEnv,
      detached: process.platform !== "win32",
      stdio: ["ignore", "inherit", "pipe"],
    });

    app.on("error", (err) => (failure ??= err.message));
    app.on("exit", (code, signal) => {
      failure ??= `App exited early with ${code !== null ? `code ${code}` : `signal ${signal}`}`;
    });
    createInterface({ input: app.stderr }).on("line", (line) => {
      console.error(line);
      if (line.startsWith("[sidecar] starting ")) java = line.slice("[sidecar] starting ".length);
      if (line === "[sidecar] ready") ready = true;
      if (line.startsWith("[sidecar] exited")) failure ??= line;
    });

    for (let i = 0; i < 120 && !failure && !ready; i++) await sleep(500);
    if (!failure && !ready) failure = "The engine was not ready within 60 seconds.";
    // The app falls back to a system Java, which would hide a missing bundled one.
    if (!failure && !/[\\/]jre[\\/]bin[\\/]java(\.exe)?$/.test(java ?? "")) {
      failure = `Not using the bundled Java: ${java}`;
    }

    if (!failure && isLinuxAppImage) {
      const suffix = "/usr/lib/Grimoire/jre/bin/java";
      const normJava = normalizePosixPath(java);
      const appDir = normJava && normJava.endsWith(suffix) ? normJava.slice(0, -suffix.length) : null;
      const javaPid = findSidecarJavaPid(data);
      if (!appDir) {
        failure = `Unexpected AppImage bundled Java path: ${java}`;
      } else if (!javaPid) {
        failure = "Could not locate running sidecar JVM process in /proc";
      } else {
        const envMap = parseProcEnviron(readFileSync(`/proc/${javaPid}/environ`));
        const mapsText = readFileSync(`/proc/${javaPid}/maps`, "utf8");
        const jreDir = join(appDir, "usr", "lib", "Grimoire", "jre");
        const jreLibs = existsSync(jreDir) ? collectSharedLibNames(jreDir) : CRITICAL_JRE_LIBS;
        const procErrors = [
          ...auditJavaProcessEnv(envMap, appDir),
          ...auditJavaProcessMaps(mapsText, appDir, jreLibs),
        ];
        if (procErrors.length > 0) failure = procErrors.join("; ");
      }
    }

    // Catch an app or engine that starts and then falls over.
    for (let i = 0; i < 6 && !failure; i++) await sleep(500);

    await stopProcessTree(app);
    app = null;

    if (!failure) {
      let runtimeRoot;
      if (isLinuxAppImage) {
        const extractDir = join(smokeRoot, "extracted");
        mkdirSync(extractDir, { recursive: true });
        const extractEnv = { ...childEnv };
        delete extractEnv.APPIMAGE_EXTRACT_AND_RUN;
        execFileSync(target, ["--appimage-extract"], {
          cwd: extractDir,
          env: extractEnv,
          stdio: "pipe",
          timeout: 60_000,
        });
        const squashfs = join(extractDir, "squashfs-root");
        const usrLib = join(squashfs, "usr", "lib");
        const jreDir = join(usrLib, "Grimoire", "jre");
        const usrLibEntries = readdirSync(usrLib).filter((name) => /\.so(\.|$)/.test(name));
        const jreLibs = collectSharedLibNames(jreDir);
        const dupes = findDuplicateJreLibs(usrLibEntries, jreLibs);
        if (dupes.length > 0) {
          failure = `AppImage usr/lib duplicates JRE libraries: ${dupes.join(", ")}`;
        } else {
          runtimeRoot = join(usrLib, "Grimoire");
        }
      } else {
        runtimeRoot = resolve(dirname(java), "..", "..");
      }

      if (!failure && runtimeRoot && existsSync(join(runtimeRoot, "sidecar", "lib"))) {
        const smokeRuntime = join(dirname(fileURLToPath(import.meta.url)), "smoke-runtime.mjs");
        try {
          execFileSync(process.execPath, [smokeRuntime, runtimeRoot], {
            env: childEnv,
            stdio: "inherit",
            timeout: 70_000,
          });
        } catch (err) {
          failure = `Packaged runtime verification failed: ${err.message}`;
        }
      }
    }
  } finally {
    if (app) {
      await stopProcessTree(app);
    }
    try {
      rmSync(smokeRoot, { recursive: true, force: true, maxRetries: 5, retryDelay: 500 });
    } catch (err) {
      console.error(`Could not remove ${smokeRoot}: ${err.message}`);
    }
  }

  console[failure ? "error" : "log"](failure ?? "Packaged app OK");
  process.exit(failure ? 1 : 0);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  await runSmoke(process.argv[2]);
}
