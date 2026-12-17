import assert from "node:assert/strict";
import { test } from "node:test";
import { offerBiometric, uiLocations } from "../src/utils/system.ts";

test("biometric unlock requires an existing PIN, enrolled OS verification and opt-in", async () => {
  const yes = async () => true;
  const no = async () => false;
  const missing = async () => { throw Error("unsupported"); };
  assert.equal(await offerBiometric(false, yes, yes), false);
  assert.equal(await offerBiometric(true, no, yes), false);
  assert.equal(await offerBiometric(true, missing, yes), false);
  assert.equal(await offerBiometric(true, yes, missing), false);
  assert.equal(await offerBiometric(true, yes, no), false);
  assert.equal(await offerBiometric(true, yes, yes), true);
});

test("rejected values, filenames, URL queries and exception messages stay out of crash RPCs", () => {
  const error = new Error();
  error.stack = "Cookie: secret\nreader@https://example.org/?token=secret:77:12\n    at fn (/home/person/private.js:4:5)";
  assert.equal(uiLocations(error), "77:12\n4:5");
  assert.equal(uiLocations("Bearer secret"), "");
  assert.equal(uiLocations(null), "");
  error.stack = "Error without locations";
  assert.equal(uiLocations(error), "");
  error.stack = "at foo:3:4\n".repeat(100);
  assert.equal(uiLocations(error).split("\n").length, 32);
});
