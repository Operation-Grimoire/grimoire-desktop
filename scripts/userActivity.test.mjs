import assert from "node:assert/strict";
import { test } from "node:test";
import { createUserActivity, watchUserActivity, USER_ACTIVITY_EVENTS, USER_ACTIVITY_EVERY_MS } from "../src/utils/userActivity.ts";

function harness(everyMs) {
  let now = 0;
  const sends = [];
  const activity = createUserActivity({ send: () => sends.push(now), everyMs, now: () => now });
  return { activity, sends, at: (ms) => { now = ms; } };
}

test("the first use is reported at once, then at most once a minute", () => {
  const { activity, sends, at } = harness();
  activity.touch();
  at(1_000);
  activity.touch();
  at(59_999);
  activity.touch();
  assert.deepEqual(sends, [0]);
  at(60_000);
  activity.touch();
  activity.touch();
  assert.deepEqual(sends, [0, 60_000]);
  // Far below the engine's half hour, so a window in use never looks idle.
  assert.ok(USER_ACTIVITY_EVERY_MS * 10 <= 30 * 60_000);
});

test("a clock set back reports again instead of going quiet", () => {
  const { activity, sends, at } = harness(60_000);
  at(500_000);
  activity.touch();
  at(1_000);
  activity.touch();
  assert.deepEqual(sends, [500_000, 1_000]);
});

test("input events count, and stopping removes every listener", () => {
  const listeners = new Map();
  const target = {
    addEventListener: (name, fn, options) => {
      assert.equal(options.passive, true);
      assert.equal(options.capture, true);
      listeners.set(name, fn);
    },
    removeEventListener: (name, fn) => {
      if (listeners.get(name) === fn) listeners.delete(name);
    },
  };
  let touches = 0;
  const stop = watchUserActivity(target, { touch: () => touches++ });
  assert.deepEqual([...listeners.keys()].sort(), [...USER_ACTIVITY_EVENTS].sort());
  assert.ok(!listeners.has("pointermove"));
  for (const fn of listeners.values()) fn();
  assert.equal(touches, USER_ACTIVITY_EVENTS.length);
  stop();
  assert.equal(listeners.size, 0);
});
