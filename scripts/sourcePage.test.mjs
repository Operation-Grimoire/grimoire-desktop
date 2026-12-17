import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { sourcePage } from "../src/utils/sourcePage.ts";

const source = { name: "Example", web: { baseUrl: "https://example.com/", site: "example.com", loginUrl: null, loginSuccessUrl: null } };

test("a resolved page opens in the source browser with the source's site", () => {
  assert.deepEqual(sourcePage("https://example.com/novel/shadow", source, "Shadow"), {
    url: "https://example.com/novel/shadow",
    browser: { url: "https://example.com/novel/shadow", title: "Shadow", sites: ["example.com"], purpose: "browse", label: "Example" },
  });
});

test("without an installed source, or its website, a page can still be opened outside and copied", () => {
  const page = { url: "https://example.com/novel/shadow", browser: null };
  assert.deepEqual(sourcePage(page.url, undefined, "Shadow"), page);
  assert.deepEqual(sourcePage(page.url, { name: "Example", web: null }, "Shadow"), page);
});

test("nothing that is not an absolute http(s) address becomes a page", () => {
  for (const url of [null, undefined, "", "/novel/shadow", "novel/shadow", "//example.com/a", "epub:abc", "txt:abc", "javascript:alert(1)", "file:///etc/passwd"]) {
    assert.equal(sourcePage(url, source, "Shadow"), null, String(url));
  }
});

test("the novel page and the reader use the resolved address, never the stored one", () => {
  const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
  const detail = read("src/views/BookDetailView.tsx");
  assert.match(detail, /sourcePage\(book\.webUrl, sourceInfo,/);
  assert.match(detail, /openExternalUrl\(webPage\.url\)/);
  assert.match(detail, /copyNovelUrl\(webPage\.url\)/);
  assert.doesNotMatch(detail, /(?:openExternalUrl|writeText)\(book\.novelUrl\)|url: book\.novelUrl/);
  // One click in the header, and again in the overflow menu.
  assert.match(detail, /\{webWindow && \(\s+<IconButton label=\{t\("detail\.openInBrowserWindow"\)\}/);
  assert.match(detail, /\{webWindow && \(\s+<DropdownMenuItem disabled=\{state\.offline\} onSelect=\{openWebWindow\}/);
  assert.match(read("src/views/ReaderView.tsx"), /sourcePage\(chapter\.webUrl,/);
});
