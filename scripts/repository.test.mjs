import assert from "node:assert/strict";
import { test } from "node:test";
import { repositoryReview } from "../src/utils/repository.ts";

test("review shows a friendly name and requires both verified status and fingerprint", () => {
  const repo = { name: "  Books ", id: "org.books", fingerprint: "abcd", verified: true };
  assert.deepEqual(repositoryReview(repo), { name: "Books", verified: true });
  assert.deepEqual(repositoryReview({ ...repo, verified: false, name: " " }), { name: "org.books", verified: false });
  assert.equal(repositoryReview({ ...repo, fingerprint: null }).verified, false);
  assert.equal(repositoryReview({ ...repo, verified: undefined }).verified, false);
});
