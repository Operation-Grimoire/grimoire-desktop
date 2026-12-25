import assert from "node:assert/strict";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";

test("CoverImage offline-retry helper retries failed http(s) URLs only when retry signal increases", async (t) => {
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null } });
  t.after(() => server.close());
  const { CoverImage, CoverRetryProvider, isRemoteCoverUrl, shouldRetryCoverLoad } =
    await server.ssrLoadModule("/src/components/CoverImage.tsx");

  assert.equal(isRemoteCoverUrl("https://cdn.example/cover.jpg"), true);
  assert.equal(isRemoteCoverUrl("http://127.0.0.1:41234/cover?url=https%3A%2F%2Fcdn.example%2Fc.jpg"), true);
  assert.equal(isRemoteCoverUrl("data:image/png;base64,AAAA"), false);
  assert.equal(isRemoteCoverUrl(null), false);

  assert.equal(shouldRetryCoverLoad("https://cdn.example/c.jpg", true, 0, 1), true);
  assert.equal(shouldRetryCoverLoad("http://127.0.0.1:41234/cover?u=1", true, 2, 3), true);
  // Not failed, unchanged signal, or non-http URL does not trigger a reload.
  assert.equal(shouldRetryCoverLoad("https://cdn.example/c.jpg", false, 0, 1), false);
  assert.equal(shouldRetryCoverLoad("https://cdn.example/c.jpg", true, 1, 1), false);
  assert.equal(shouldRetryCoverLoad("data:image/png;base64,AAAA", true, 0, 1), false);
  assert.equal(shouldRetryCoverLoad(null, true, 0, 1), false);

  const html = renderToStaticMarkup(
    h(CoverRetryProvider, { offline: false }, h(CoverImage, { src: "https://cdn.example/c.jpg", alt: "Cover" })),
  );
  assert.match(html, /<img[^>]*src="https:\/\/cdn\.example\/c\.jpg"/);
});
