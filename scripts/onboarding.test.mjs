import assert from "node:assert/strict";
import { currentHooks, find, mount, reactShim, textOf } from "./componentHarness.mjs";
import { createServer } from "vite";
import { test } from "node:test";
import {
  ONBOARDING_STEPS,
  clampOnboardingIndex,
  isLastOnboardingStep,
  nextOnboardingMove,
  onboardingLanguages,
  previousOnboardingIndex,
} from "../src/utils/onboarding.ts";

test("onboarding runs welcome, languages, then appearance", () => {
  assert.deepEqual([...ONBOARDING_STEPS], ["welcome", "languages", "appearance"]);
  assert.deepEqual(nextOnboardingMove(0), { kind: "step", index: 1 });
  assert.deepEqual(nextOnboardingMove(1), { kind: "step", index: 2 });
  assert.deepEqual(nextOnboardingMove(2), { kind: "finish" });
  assert.equal(isLastOnboardingStep(2), true);
  assert.equal(isLastOnboardingStep(0), false);
});

test("Back stops at the first step and out-of-range indexes are clamped", () => {
  assert.equal(previousOnboardingIndex(2), 1);
  assert.equal(previousOnboardingIndex(0), 0);
  assert.equal(clampOnboardingIndex(-4), 0);
  assert.equal(clampOnboardingIndex(99), 2);
  assert.equal(clampOnboardingIndex(Number.NaN), 0);
  assert.deepEqual(nextOnboardingMove(99), { kind: "finish" });
});

test("offered languages merge extensions, common ones and saved picks", () => {
  const offered = onboardingLanguages(["EN", "multi", "tl", ""], ["xx", "fil"]);
  assert.ok(offered.includes("en"));
  assert.ok(offered.includes("tl"));
  assert.ok(offered.includes("fil"));
  assert.ok(offered.includes("ja"));
  assert.ok(!offered.includes("multi"));
  assert.ok(!offered.includes("xx"));
  // In the order of the names shown, so Arabic comes before English and German.
  assert.ok(offered.indexOf("de") > offered.indexOf("en"));
  assert.equal(new Set(offered).size, offered.length);
});

test("Welcome counts a rendered offer once and keeps navigation available while the library arrives", async (t) => {
  globalThis.__componentTestHooks = currentHooks;
  const calls = [];
  let fail = true;
  globalThis.window = {
    addEventListener() {}, removeEventListener() {},
    __TAURI_INTERNALS__: {
      metadata: { currentWindow: { label: "main" } },
      async invoke(cmd, args) {
        if (cmd === "rpc_call") {
          calls.push(args.method);
          if (fail) throw new Error("browser unavailable");
        }
        return null;
      },
    },
  };
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    plugins: [reactShim],
  });
  t.after(async () => {
    await server.close();
    delete globalThis.__componentTestHooks;
    delete globalThis.window;
  });
  const { WelcomeModal, SetupCloud } = await server.ssrLoadModule("/src/components/WelcomeModal.tsx");
  let offers = 0, exits = 0, accounts = 0;
  const props = (cloud, online = true) => ({
    state: { cloud, library: cloud?.email ? [{}] : [] }, online, resolvedDark: true,
    onOfferShown: () => offers++, onDismiss: (offered) => { assert.ok(offered); exits++; }, onAccount: () => accounts++,
  });
  const setup = mount(WelcomeModal, props(undefined));
  assert.equal(offers, 0);
  setup.render(props({ loading: true }));
  assert.equal(offers, 1);
  const next = () => find(setup.render().props.footer, (el) => textOf(el) === "Next" && el.props.onClick);
  setup.render(props({ signingIn: true }));
  assert.ok(!next().props.disabled);
  setup.render(props({ email: "reader@example.org" }));
  next().props.onClick();
  assert.equal(setup.render().props.dataAttributes["data-onboarding"], "languages");
  find(setup.render().props.footer, (el) => textOf(el) === "Back" && el.props.onClick).props.onClick();
  setup.render().props.onClose();
  assert.equal(offers, 1);
  assert.equal(exits, 1);
  setup.unmount();

  const card = mount(SetupCloud, props(undefined));
  assert.equal(card.render(), null);
  const action = (cloud, online) => find(card.render(props(cloud, online)), (el) => el.props?.onClick);
  assert.ok(action({ loading: true }).props.disabled);
  assert.ok(action({}, false).props.disabled);
  const click = async (cloud, online) => {
    action(cloud, online).props.onClick();
    await new Promise((done) => setImmediate(done));
  };
  await click({});
  assert.match(textOf(card.render()), /try again/i);
  fail = false;
  await click({});
  assert.equal(textOf(action({ signingIn: true }, false)), "Cancel");
  await click({ signingIn: true }, false);
  await click({ error: "access_denied" });
  assert.deepEqual(calls, ["startCloudSignIn", "startCloudSignIn", "cancelCloudSignIn", "startCloudSignIn"]);
  await click({ email: "reader@example.org", accountMismatch: {} });
  await click({ error: "restore" });
  assert.equal(accounts, 2);
  card.unmount();
});
