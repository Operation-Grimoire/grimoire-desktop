import assert from "node:assert/strict";
import { test } from "node:test";
import {
  bookFileAction,
  bookLockerFile,
  cloudReadLabel,
  deleteMessageKey,
  downloadFailureKey,
  bookFileProblemKey,
  bookFileStatus,
  bookFileStatusKey,
  bookLockerFull,
  bookLockerUsage,
  formatBytes,
} from "../src/utils/bookLocker.ts";
import { en } from "../src/i18n/en.ts";

const locker = (over = {}) => ({ enabled: true, bookBytes: 5_000_000, limitBytes: 1_000_000_000, maxFileBytes: 100_000_000, files: {}, ...over });
const file = (over = {}) => ({ local: true, inCloud: false, keptLocal: false, size: 1000, ...over });

test("a book only in the cloud offers Download from cloud", () => {
  const f = file({ local: false, inCloud: true });
  const status = bookFileStatus(locker(), f);
  assert.deepEqual(status, { kind: "cloudOnly" });
  assert.equal(bookFileAction(status, f), "download");
  assert.equal(bookFileStatusKey(status), "bookLocker.cloudOnly");
});

test("a book here and in the cloud is saved and offers nothing on its line", () => {
  const f = file({ inCloud: true });
  const status = bookFileStatus(locker(), f);
  assert.deepEqual(status, { kind: "saved" });
  assert.equal(bookFileAction(status, f), null);
});

test("a transfer in progress wins over everything else", () => {
  for (const transfer of ["uploading", "downloading", "deleting"]) {
    assert.deepEqual(bookFileStatus(locker(), file({ transfer, problem: "failed" })), { kind: transfer });
  }
});

test("a local book waits for the next sync, unless the locker is off, the file is too large or it was kept local", () => {
  assert.deepEqual(bookFileStatus(locker(), file()), { kind: "waiting" });
  assert.deepEqual(bookFileStatus(locker({ enabled: false }), file()), { kind: "notUploaded" });
  // Unknown until the account was read: it waits.
  assert.deepEqual(bookFileStatus(locker({ enabled: undefined }), file()), { kind: "waiting" });
  const large = bookFileStatus(locker(), file({ size: 100_000_001 }));
  assert.deepEqual(large, { kind: "failed", problem: "tooLarge", upload: true });
  assert.equal(bookFileAction(large, file({ size: 100_000_001 })), null);
  const kept = file({ keptLocal: true });
  assert.deepEqual(bookFileStatus(locker(), kept), { kind: "keptLocal" });
  assert.equal(bookFileAction(bookFileStatus(locker(), kept), kept), "uploadAgain");
  assert.equal(en["bookLocker.keptLocal"], "Kept on this device only");
  assert.equal(en["bookLocker.upload"], "Upload to Book Locker");
  // Disabled locker and oversized file take precedence over keptLocal so Upload is not offered when it cannot work.
  assert.deepEqual(bookFileStatus(locker({ enabled: false }), kept), { kind: "notUploaded" });
  assert.equal(bookFileAction(bookFileStatus(locker({ enabled: false }), kept), kept), null);
  const largeKept = bookFileStatus(locker(), file({ keptLocal: true, size: 100_000_001 }));
  assert.deepEqual(largeKept, { kind: "failed", problem: "tooLarge", upload: true });
  assert.equal(bookFileAction(largeKept, file({ keptLocal: true, size: 100_000_001 })), null);
});

test("failures say why and offer only what can help", () => {
  const full = file({ problem: "storageFull", upload: true });
  assert.equal(bookFileAction(bookFileStatus(locker(), full), full), "uploadAgain");
  const blocked = file({ problem: "blocked", upload: true });
  assert.equal(bookFileAction(bookFileStatus(locker(), blocked), blocked), null);
  const damaged = file({ local: false, inCloud: true, problem: "damaged", upload: false });
  assert.equal(bookFileAction(bookFileStatus(locker(), damaged), damaged), "download");
  const unreadable = file({ local: false, inCloud: true, problem: "unreadable", upload: false });
  assert.equal(bookFileAction(bookFileStatus(locker(), unreadable), unreadable), null);
  // A Delete from cloud that failed tries the delete again, never an upload.
  const deleteFailed = file({ inCloud: true, problem: "unavailable", upload: false, delete: true });
  assert.equal(bookFileAction(bookFileStatus(locker(), deleteFailed), deleteFailed), "delete");
  // A download that failed before the file came here another way is never taken for a delete.
  const downloadFailed = file({ inCloud: true, problem: "failed", upload: false });
  assert.equal(bookFileAction(bookFileStatus(locker(), downloadFailed), downloadFailed), "uploadAgain");
  const gone = file({ local: false, inCloud: false, problem: "notFound", upload: false });
  assert.equal(bookFileAction(bookFileStatus(locker(), gone), gone), null);
  for (const problem of ["tooLarge", "storageFull", "blocked", "unavailable", "notFound", "damaged", "unreadable", "failed"]) {
    assert.ok(en[bookFileProblemKey(problem)], problem);
  }
});

test("a book in neither place has no Book Locker line", () => {
  const status = bookFileStatus(locker(), file({ local: false }));
  assert.deepEqual(status, { kind: "missing" });
  assert.equal(bookFileStatusKey(status), null);
});

test("usage shows only when the locker is on and both numbers are known", () => {
  assert.deepEqual(bookLockerUsage(locker()), { used: 5_000_000, limit: 1_000_000_000 });
  assert.equal(bookLockerUsage(locker({ enabled: false })), null);
  assert.equal(bookLockerUsage(locker({ limitBytes: undefined })), null);
  assert.equal(bookLockerUsage(null), null);
});

test("the locker is full when the numbers say so or an upload was refused for space", () => {
  assert.equal(bookLockerFull(locker()), false);
  assert.equal(bookLockerFull(locker({ bookBytes: 1_000_000_000 })), true);
  assert.equal(bookLockerFull(locker({ files: { "epub:sha256:a": file({ problem: "storageFull", upload: true }) } })), true);
  assert.equal(bookLockerFull(locker({ enabled: false, bookBytes: 2e9 })), false);
  // A limit of zero is a plan or trial that ended. Nothing is full, and nothing says so.
  assert.equal(bookLockerFull(locker({ bookBytes: 0, limitBytes: 0 })), false);
  assert.equal(bookLockerFull(locker({ limitBytes: 0, files: { "epub:sha256:a": file({ problem: "storageFull", upload: true }) } })), false);
});

test("sizes use decimal units", () => {
  assert.equal(formatBytes(0, "en"), "0 B");
  assert.equal(formatBytes(999, "en"), "999 B");
  assert.equal(formatBytes(12_400_000, "en"), "12.4 MB");
  assert.equal(formatBytes(100_000_000, "en"), "100 MB");
  assert.equal(formatBytes(1_000_000_000, "en"), "1 GB");
  assert.equal(formatBytes(999_990_000, "en"), "1 GB");
  assert.equal(formatBytes(999_499, "en"), "999 KB");
  assert.equal(formatBytes(999_500, "en"), "1 MB");
  assert.equal(formatBytes(1_500_000, "de"), "1,5 MB");
});

test("a refused upload on an ended plan is no full Book Locker and offers nothing to retry", () => {
  const ended = file({ problem: "planEnded", upload: true });
  const status = bookFileStatus(locker({ limitBytes: 0 }), ended);
  assert.deepEqual(status, { kind: "failed", problem: "planEnded", upload: true });
  assert.equal(bookFileAction(status, ended), null);
  assert.equal(bookFileProblemKey("planEnded"), "cloud.pausedTitle");
  assert.notEqual(bookFileStatusKey(status), "bookLocker.full");
  assert.equal(en[bookFileStatusKey(status)], "Sync is paused");
});

test("source identities are separate and Download works without opening the book", () => {
  const local = file({ keptLocal: true });
  const remote = file({ inCloud: true, local: false });
  const account = locker({ files: { "17:/book": local, "18:/book": remote } });
  assert.equal(bookLockerFile(account, "/book", "17"), local);
  assert.equal(bookLockerFile(account, "/book", "18"), remote);
  const action = (f, limit = 500) => bookFileAction(bookFileStatus(account, f), f, true, limit);
  assert.equal(action(remote), "download");
  assert.equal(action({ ...remote, problem: "failed" }), "download");
  assert.equal(action(local), "uploadAgain");
  assert.equal(action(local, 0), null);
  assert.equal(action({ ...local, canUpload: false }), null);
  assert.equal(action({ ...local, inCloud: true }, 0), "delete");
});

test("an isolated mark does not predict the next chapter", () => {
  assert.equal(cloudReadLabel(file({ read: 1 }), false), "detail.continueReading");
  assert.equal(cloudReadLabel(file({ read: 0 }), false), "detail.startReading");
  assert.equal(cloudReadLabel(file({ read: 14, chapter: 15 }), true), "detail.continueChapter");
});

test("the copy on this device is deleted with the warning that fits what the Book Locker holds", () => {
  assert.equal(deleteMessageKey("only"), "bookLocker.deleteOnly");
  assert.equal(deleteMessageKey("other"), "bookLocker.deleteOther");
  assert.equal(deleteMessageKey("unknown"), "bookLocker.deleteUnknown");
  // Signed out nobody looked: the general warning.
  assert.equal(deleteMessageKey("local"), "detail.deleteDownloadsMessage");
});

test("a failed download says what the sidecar recorded, else the general reason", () => {
  const file = { local: false, inCloud: true, keptLocal: false };
  assert.equal(downloadFailureKey(null), "bookLocker.failed");
  assert.equal(downloadFailureKey(file), "bookLocker.failed");
  assert.equal(downloadFailureKey({ ...file, problem: "notFound" }), "bookLocker.notFound");
  assert.equal(downloadFailureKey({ ...file, problem: "damaged" }), "bookLocker.damaged");
  assert.equal(downloadFailureKey({ ...file, problem: "unreadable" }), "bookLocker.unreadable");
  assert.equal(downloadFailureKey({ ...file, problem: "planEnded" }), "cloud.pausedTitle");
  // A problem of an upload or a delete is not why this download did not happen.
  assert.equal(downloadFailureKey({ ...file, problem: "storageFull", upload: true }), "bookLocker.failed");
  assert.equal(downloadFailureKey({ ...file, problem: "unavailable", delete: true }), "bookLocker.failed");
});
