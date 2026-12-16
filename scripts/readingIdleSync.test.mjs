import assert from "node:assert/strict";
import { test } from "node:test";
import { createReadingIdleSync, READING_IDLE_MS } from "../src/utils/readingIdleSync.ts";

/** A clock that only moves when told to, and the sends it saw. */
function harness(idleMs) {
  let now = 0;
  let timers = [];
  const sends = [];
  const idle = createReadingIdleSync({
    send: () => sends.push(now),
    idleMs,
    setTimer: (run, ms) => {
      const timer = { at: now + ms, run };
      timers.push(timer);
      return timer;
    },
    clearTimer: (timer) => { timers = timers.filter((t) => t !== timer); },
  });
  const until = (ms) => {
    while (true) {
      const next = timers.filter((t) => t.at <= ms).sort((a, b) => a.at - b.at)[0];
      if (!next) break;
      timers = timers.filter((t) => t !== next);
      now = next.at;
      next.run();
    }
    now = ms;
  };
  return { idle, sends, until, pending: () => timers.length };
}

test("the pause lasts five to ten seconds", () => {
  assert.ok(READING_IDLE_MS >= 5_000 && READING_IDLE_MS <= 10_000);
});

test("a saved position is sent once the reader has stood still for the pause", () => {
  const { idle, sends, until } = harness(6_000);
  idle.saved("/c1#3:0", true);
  until(5_999);
  assert.deepEqual(sends, []);
  until(6_000);
  assert.deepEqual(sends, [6_000]);
  until(60_000);
  assert.deepEqual(sends, [6_000]);
});

test("scrolling on puts the send off, and many saves make one send", () => {
  const { idle, sends, until } = harness(6_000);
  for (let at = 0; at <= 30_000; at += 1_000) {
    until(at);
    idle.touch();
    if (at % 3_000 === 0) idle.saved(`/c1#${at}:0`, true);
  }
  assert.deepEqual(sends, []);
  until(36_000);
  assert.deepEqual(sends, [36_000]);
});

test("each move puts the send off until the reader stands still", () => {
  const { idle, sends, until } = harness(6_000);
  idle.saved("/c1#1:0", true);
  for (let at = 1_000; at <= 10_000; at += 1_000) {
    until(at);
    idle.touch();
  }
  until(15_999);
  assert.deepEqual(sends, []);
  until(16_000);
  assert.deepEqual(sends, [16_000]);
});

test("moving without a save sends nothing", () => {
  const { idle, sends, until, pending } = harness(6_000);
  idle.touch();
  assert.equal(pending(), 0);
  until(20_000);
  assert.deepEqual(sends, []);
});

test("the place last sent is not sent again", () => {
  const { idle, sends, until } = harness(6_000);
  idle.saved("/c1#3:10", true);
  until(6_000);
  idle.saved("/c1#3:10", true);
  until(20_000);
  assert.deepEqual(sends, [6_000]);
  // Away and back again before the pause: still where the last send left it.
  idle.saved("/c1#4:0", true);
  until(21_000);
  idle.saved("/c1#3:10", true);
  until(40_000);
  assert.deepEqual(sends, [6_000]);
  idle.saved("/c1#5:0", true);
  until(46_000);
  assert.deepEqual(sends, [6_000, 46_000]);
});

test("leaving or changing the chapter sends what waits at once", () => {
  const { idle, sends, until, pending } = harness(6_000);
  idle.saved("/c1#9:0", true);
  until(2_000);
  idle.flush();
  assert.deepEqual(sends, [2_000]);
  assert.equal(pending(), 0);
  until(20_000);
  assert.deepEqual(sends, [2_000]);
  // Nothing new since: leaving again sends nothing.
  idle.flush();
  assert.deepEqual(sends, [2_000]);
});

test("incognito sends nothing and drops what waited", () => {
  const { idle, sends, until, pending } = harness(6_000);
  idle.saved("/c1#1:0", false);
  assert.equal(pending(), 0);
  idle.flush();
  until(20_000);
  assert.deepEqual(sends, []);
  idle.saved("/c1#2:0", true);
  until(21_000);
  idle.saved("/c1#3:0", false);
  idle.flush();
  until(40_000);
  assert.deepEqual(sends, []);
});
