import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import {
  connectDaemonStartup,
  formatStartupTechnicalDetails,
  STARTUP_RESYNC_MS,
  STARTUP_SLOW_MS,
  STARTUP_TIMEOUT_MS,
} from "../src/utils/daemonStartup.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function flushMicrotasks() {
  return new Promise((resolve) => setImmediate(resolve));
}

function fakeTimers() {
  let nextId = 1;
  const scheduled = new Map();
  return {
    scheduled,
    setTimer(fn, ms) {
      const id = nextId++;
      scheduled.set(id, { fn, ms });
      return id;
    },
    clearTimer(id) {
      scheduled.delete(id);
    },
    fireAll() {
      for (const [id, entry] of [...scheduled.entries()]) {
        scheduled.delete(id);
        entry.fn();
      }
    },
  };
}

test("connectDaemonStartup awaits subscribeDaemon before calling getInitialState", async () => {
  const events = [];
  const subDeferred = deferred();
  let unsubscribed = false;

  const stop = connectDaemonStartup({
    subscribeDaemon: () => {
      events.push("subscribe:start");
      return subDeferred.promise;
    },
    getInitialState: async () => {
      events.push("getInitialState");
      return {
        generation: 1,
        ready: true,
        coverBaseUrl: "http://127.0.0.1:1234",
        hostApi: "1.6.0",
        state: { view: "LIBRARY" },
        startupError: null,
        startupPhase: "running",
      };
    },
    onReady: () => events.push("ready"),
    onState: () => events.push("state"),
    onExited: () => events.push("exited"),
    onTimeout: () => events.push("timeout"),
    onSnapshot: (snap) => events.push(`snapshot:${snap.startupPhase}`),
    onError: (err) => events.push(`error:${err}`),
  });

  await flushMicrotasks();
  assert.deepEqual(events, ["subscribe:start"], "getInitialState must wait until listeners are registered");

  subDeferred.resolve(() => {
    unsubscribed = true;
  });
  await flushMicrotasks();
  assert.deepEqual(events, ["subscribe:start", "getInitialState", "snapshot:running"]);

  stop();
  await flushMicrotasks();
  assert.equal(unsubscribed, true);
});

test("unmounting before subscribeDaemon resolves skips getInitialState and still unsubscribes", async () => {
  const subDeferred = deferred();
  let initialStateCalls = 0;
  let unsubscribed = false;

  const stop = connectDaemonStartup({
    subscribeDaemon: () => subDeferred.promise,
    getInitialState: async () => {
      initialStateCalls++;
      return { generation: 1, ready: false, coverBaseUrl: null, hostApi: null, state: null, startupError: null };
    },
    onReady: () => {},
    onState: () => {},
    onExited: () => {},
    onTimeout: () => {},
    onSnapshot: () => {},
    onError: () => {},
  });

  stop();
  subDeferred.resolve(() => {
    unsubscribed = true;
  });
  await flushMicrotasks();

  assert.equal(initialStateCalls, 0);
  assert.equal(unsubscribed, true);
});

test("early state or exited events arriving during initial snapshot do not stall startup", async () => {
  const timers = fakeTimers();
  let emitState;
  let emitExited;
  const states = [];
  const exits = [];
  const initialDeferred = deferred();

  const stop = connectDaemonStartup({
    subscribeDaemon: (_onReady, onState, onExited) => {
      emitState = onState;
      emitExited = onExited;
      return Promise.resolve(() => {});
    },
    getInitialState: () => initialDeferred.promise,
    onReady: () => {},
    onState: (s) => states.push(s),
    onExited: (e) => exits.push(e),
    onTimeout: () => {},
    onSnapshot: () => {},
    onError: () => {},
    setTimer: timers.setTimer,
    clearTimer: timers.clearTimer,
  });

  await flushMicrotasks();
  emitState({ view: "LIBRARY" });
  initialDeferred.resolve({
    generation: 1,
    ready: false,
    coverBaseUrl: null,
    hostApi: null,
    state: null,
    startupError: null,
  });
  await flushMicrotasks();

  assert.equal(states.length, 1);
  assert.equal(timers.scheduled.size, 0, "no resync timer needed once state has arrived");

  emitExited({ generation: 1, wasReady: true, message: "stopped" });
  assert.equal(exits.length, 1);
  stop();
});

test("self-healing re-sync recovers missed state on daemon://ready and on the 2s timer", async () => {
  // Case 1: daemon://ready triggers immediate re-sync when state is still null.
  {
    let emitReady;
    let calls = 0;
    const snapshots = [];
    const timers = fakeTimers();

    const stop = connectDaemonStartup({
      subscribeDaemon: (onReady) => {
        emitReady = onReady;
        return Promise.resolve(() => {});
      },
      getInitialState: async () => {
        calls++;
        if (calls === 1) {
          return { generation: 1, ready: false, coverBaseUrl: null, hostApi: null, state: null, startupError: null };
        }
        return {
          generation: 1,
          ready: true,
          coverBaseUrl: "http://127.0.0.1:9999",
          hostApi: "1.6.0",
          state: { view: "LIBRARY" },
          startupError: null,
          startupPhase: "running",
        };
      },
      onReady: () => {},
      onState: () => {},
      onExited: () => {},
      onTimeout: () => {},
      onSnapshot: (snap) => snapshots.push(snap),
      onError: () => {},
      setTimer: timers.setTimer,
      clearTimer: timers.clearTimer,
    });

    await flushMicrotasks();
    assert.equal(calls, 1);
    assert.equal(timers.scheduled.size, 1);

    emitReady({ generation: 1, coverBaseUrl: "http://127.0.0.1:9999", hostApi: "1.6.0" });
    await flushMicrotasks();
    assert.equal(calls, 2);
    assert.equal(snapshots.at(-1).state?.view, "LIBRARY");
    assert.equal(timers.scheduled.size, 0);
    stop();
  }

  // Case 2: 2s timer fires once when still waiting and recovers a missed exited/error snapshot.
  {
    let calls = 0;
    const snapshots = [];
    const timers = fakeTimers();

    const stop = connectDaemonStartup({
      subscribeDaemon: () => Promise.resolve(() => {}),
      getInitialState: async () => {
        calls++;
        if (calls === 1) {
          return { generation: 1, ready: false, coverBaseUrl: null, hostApi: null, state: null, startupError: null };
        }
        return {
          generation: 1,
          ready: false,
          coverBaseUrl: null,
          hostApi: null,
          state: null,
          startupError: "Another Grimoire window is already using this library.",
          exited: true,
          startupPhase: "exited",
        };
      },
      onReady: () => {},
      onState: () => {},
      onExited: () => {},
      onTimeout: () => {},
      onSnapshot: (snap) => snapshots.push(snap),
      onError: () => {},
      setTimer: timers.setTimer,
      clearTimer: timers.clearTimer,
    });

    await flushMicrotasks();
    assert.equal(calls, 1);
    const [entry] = [...timers.scheduled.values()];
    assert.equal(entry.ms, STARTUP_RESYNC_MS);

    timers.fireAll();
    await flushMicrotasks();
    assert.equal(calls, 2);
    assert.match(snapshots.at(-1).startupError, /Another Grimoire window/);
    stop();
  }
});

test("formatStartupTechnicalDetails includes startup stage and stderr lines cleanly", () => {
  assert.equal(
    formatStartupTechnicalDetails("waiting_ready", null, []),
    "Startup stage: waiting_ready\nNo engine output was recorded.",
  );
  assert.equal(
    formatStartupTechnicalDetails("waiting_initial_state", null, ["line 1", "line 2"]),
    "Startup stage: waiting_initial_state\nline 1\nline 2",
  );
  assert.equal(
    formatStartupTechnicalDetails("timed_out", "Startup stage: waiting_ready\nGRIMOIRE_ERR_LIBRARY_LOCKED", []),
    "Startup stage: waiting_ready\nGRIMOIRE_ERR_LIBRARY_LOCKED",
  );
  assert.equal(
    formatStartupTechnicalDetails("waiting_ready", "Uncaught JVM failure", []),
    "Startup stage: waiting_ready\nUncaught JVM failure",
  );
});

test("App.tsx and Rust closing/sidecar wiring preserve startup watchdog and shutdown ordering invariants", () => {
  assert.equal(STARTUP_SLOW_MS, 10_000);
  assert.equal(STARTUP_TIMEOUT_MS, 30_000);

  const app = read("src/App.tsx");
  assert.match(app, /connectDaemonStartup\(/);
  assert.match(app, /STARTUP_SLOW_MS/);
  assert.match(app, /STARTUP_TIMEOUT_MS/);
  assert.match(app, /t\("engine\.startingSlow"\)/);
  assert.match(app, /t\("engine\.startTimedOut"\)/);
  assert.match(app, /t\("engine\.openDataFolder"\)/);

  const closing = read("src-tauri/src/closing.rs");
  const shutdownIdx = closing.indexOf("sidecar.shutdown()");
  const destroyIdx = closing.indexOf("tauri_plugin_single_instance::destroy");
  assert.ok(shutdownIdx > 0 && destroyIdx > shutdownIdx, "single_instance::destroy must run after sidecar.shutdown()");
});
