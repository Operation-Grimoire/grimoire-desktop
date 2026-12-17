import assert from "node:assert/strict";
import { test } from "node:test";
import { repositoryReview } from "../src/utils/repository.ts";

test("review shows a friendly name and requires both verified status and fingerprint", () => {
  const repo = { indexUrl: "https://example.org/index.json", name: "  Books ", id: "org.books", fingerprint: "abcd", verified: true };
  assert.deepEqual(repositoryReview(repo), { name: "Books", verified: true, plaintext: false });
  assert.deepEqual(repositoryReview({ ...repo, verified: false, name: " " }), { name: "org.books", verified: false, plaintext: false });
  assert.equal(repositoryReview({ ...repo, fingerprint: null }).verified, false);
  assert.equal(repositoryReview({ ...repo, verified: undefined }).verified, false);
});

test("unsigned HTTP review also warns about network substitution", () => {
  const repo = { name: null, id: "books", indexUrl: "HTTP://example.org/index.json", verified: false, fingerprint: null };
  assert.equal(repositoryReview(repo).plaintext, true);
  assert.equal(repositoryReview({ ...repo, verified: true, fingerprint: "abcd" }).plaintext, false);
});
