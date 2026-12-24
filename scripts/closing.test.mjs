import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { answerFlush, FLUSH_EVENT } from "../src/utils/closing.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

function page(flush = async () => {}) {
  const steps = [];
  return {
    steps,
    tools: {
      stopAudio: () => steps.push("quiet"),
      flush: async () => {
        await flush();
        steps.push("saved");
      },
      answer: async (id) => steps.push(`answer ${id}`),
    },
  };
}

test("a closing window saves the reading place before the shell goes on", async () => {
  const { steps, tools } = page();
  await answerFlush({ id: 3, quitting: true }, tools);
  assert.deepEqual(steps, ["quiet", "saved", "answer 3"]);
});

test("going to the tray leaves the voice reading", async () => {
  const { steps, tools } = page();
  await answerFlush({ id: 4, quitting: false }, tools);
  assert.deepEqual(steps, ["saved", "answer 4"]);
});

test("the shell gets its answer when saving failed, and a lost answer is no error", async () => {
  const { steps, tools } = page(async () => {
    throw new Error("engine gone");
  });
  await answerFlush({ id: 5, quitting: true }, tools);
  assert.deepEqual(steps, ["quiet", "answer 5"]);
  await answerFlush({ id: 6, quitting: true }, { ...tools, answer: async () => Promise.reject(new Error("closed")) });
});

test("the page and the shell agree on the event and the command", () => {
  const shell = read("src-tauri/src/closing.rs");
  assert.ok(shell.includes(`const FLUSH_EVENT: &str = "${FLUSH_EVENT}"`));
  assert.match(shell, /pub fn reader_flushed\(/);
  assert.match(read("src-tauri/src/lib.rs"), /closing::reader_flushed,/);
  assert.match(read("src/App.tsx"), /listen<FlushRequest>\(FLUSH_EVENT[\s\S]+?invoke\("reader_flushed", \{ id \}\)/);
});
