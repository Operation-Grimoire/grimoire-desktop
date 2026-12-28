/** Runs one component's hooks without a DOM, so a test can press its buttons and drive its effects. */
let hooks = null;
export const currentHooks = () => hooks;
export const reactShim = {
  name: "component-test-react",
  enforce: "pre",
  resolveId: (source) => (source === "virtual:component-test-react" ? "\0component-test-react" : null),
  transform: (code, id) =>
    id.includes("/src/") ? code.replace(/from\s+["']react["']/g, 'from "virtual:component-test-react"') : null,
  load: (id) =>
    id !== "\0component-test-react"
      ? null
      : `import * as React from "react";
         export * from "react";
         export default React;
         const h = globalThis.__componentTestHooks;
         ${["useState", "useRef", "useMemo", "useCallback", "useEffect", "useContext", "useSyncExternalStore"]
           .map((name) => `export const ${name} = (...args) => h().${name}(...args);`)
           .join("\n")}`,
};

export function mount(Component, props, attach = () => {}, fallback = () => null) {
  const slots = [];
  let at = 0;
  let tree = null;
  let effects = [];
  const same = (a, b) => a && b && a.length === b.length && a.every((v, i) => Object.is(v, b[i]));
  const slot = (init) => (slots[at++] ??= init());
  const runner = {
    useState(init) {
      const s = slot(() => ({ value: typeof init === "function" ? init() : init }));
      return [s.value, (next) => { s.value = typeof next === "function" ? next(s.value) : next; }];
    },
    useRef: (init) => slot(() => ({ current: init })),
    useMemo(fn, deps) {
      const s = slot(() => ({}));
      if (!same(s.deps, deps)) Object.assign(s, { value: fn(), deps });
      return s.value;
    },
    useCallback: (fn, deps) => runner.useMemo(() => fn, deps),
    useEffect(fn, deps) {
      const s = slot(() => ({}));
      if (same(s.deps, deps)) return;
      s.deps = deps;
      effects.push({ cleanup: () => s.cleanup?.(), setup: () => { s.cleanup = fn(); } });
    },
    useContext: (context) => context._currentValue,
    useSyncExternalStore: (_subscribe, snapshot) => snapshot() ?? fallback(),
  };
  const render = (next = props) => {
    props = next;
    at = 0;
    hooks = runner;
    try { tree = Component(props); } finally { hooks = null; }
    attach(tree);
    const run = effects;
    effects = [];
    // Mirror React's two-phase effect order: all cleanups run before any new effect setup.
    run.forEach((effect) => effect.cleanup());
    run.forEach((effect) => effect.setup());
    return tree;
  };
  render();
  return { render, unmount: () => slots.forEach((s) => s.cleanup?.()) };
}

export function find(node, matches) {
  if (Array.isArray(node)) {
    for (const child of node) {
      const found = find(child, matches);
      if (found) return found;
    }
    return null;
  }
  if (!node || typeof node !== "object") return null;
  return matches(node) ? node : find(node.props?.children, matches);
}

export function textOf(node) {
  if (Array.isArray(node)) return node.map(textOf).join("");
  if (node && typeof node === "object") return textOf(node.props?.children);
  return typeof node === "string" || typeof node === "number" ? String(node) : "";
}
