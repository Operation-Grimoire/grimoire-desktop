import assert from "node:assert/strict";
import { test } from "node:test";
import {
  UPDATE_CHANNELS,
  channelForVersion,
  effectiveUpdateChannel,
  isUpdateChannel,
  shouldOfferUpdate,
} from "../src/utils/appUpdateChannel.ts";

test("only the three known channels are accepted", () => {
  assert.deepEqual([...UPDATE_CHANNELS], ["stable", "beta", "alpha"]);
  for (const ok of UPDATE_CHANNELS) assert.equal(isUpdateChannel(ok), true);
  for (const bad of ["", "Alpha", "nightly", "../alpha", "alpha.json", null, 1, {}]) {
    assert.equal(isUpdateChannel(bad), false, String(bad));
  }
});

test("a build follows the channel it was published on", () => {
  assert.equal(channelForVersion("0.1.0-alpha.12"), "alpha");
  assert.equal(channelForVersion("0.2.0-beta.1"), "beta");
  assert.equal(channelForVersion("0.2.0-rc.3"), "beta");
  assert.equal(channelForVersion("1.0.0"), "stable");
  // Before the shell answers, keep the channel every existing install has used.
  assert.equal(channelForVersion(null), "alpha");
});

test("a chosen channel wins over the build's own", () => {
  assert.equal(effectiveUpdateChannel(null, "0.1.0-alpha.3"), "alpha");
  assert.equal(effectiveUpdateChannel("stable", "0.1.0-alpha.3"), "stable");
  assert.equal(effectiveUpdateChannel("beta", "1.0.0"), "beta");
});

test("a skipped version stays quiet until a different one is offered", () => {
  assert.equal(shouldOfferUpdate(null, ""), false);
  assert.equal(shouldOfferUpdate("0.2.0", ""), true);
  assert.equal(shouldOfferUpdate("0.2.0", "0.2.0"), false);
  assert.equal(shouldOfferUpdate("0.2.1", "0.2.0"), true);
});
