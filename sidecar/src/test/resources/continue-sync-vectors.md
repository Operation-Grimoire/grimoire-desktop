# Continue sync vectors

`continue-sync-vectors.json` holds two-device timelines for Grimoire's shared Continue rule. Every client that syncs
reading places can run them. On Desktop, `ContinueSyncVectorsTest` runs each one against the desktop mirror: two
installs share one fake sync service. It runs each one twice: with a book of a source, and with an imported TXT book,
which syncs under the source number of imported books (-1), not the local source it has on the device. Vectors with
a `share` step run only with the book of a source: an imported book's chapters are named by its file, so their links
are never shared.

`continue-sync-vectors-first.json` holds timelines of the same form for devices that have read before they sign in, or
while signed out. They run the same way, and once more with the two devices in each other's place.

## The rule

If this device has no unsent opening for a book, Continue follows the account's place, whatever the clocks say.
Opening a chapter other than the account's place makes a new claim, and it is sent. Opening the account's own
chapter sends nothing. The exception is a reread: the chapter is finished, and the account's place is older than
the finish.

- **Complete pull only.** A place is adopted only after a complete pull, and only when it points to one local
  chapter without doubt. If the chapter is missing here, or its link is shared, the local place stays.
- **Unsent openings.** An opening is unsent while it:
  - waits in the outbox;
  - was refused or rejected;
  - is held for a chapter link or in a frozen push;
  - is a resume note not yet collected;
  - is the newest local opening, but sync cannot carry it.

  While one exists, the rule for two openings (`ResumeRule`) decides as before.
- **Incognito.** Openings in Incognito count neither way.
- **The reader's view.** Adopting never rewrites the local History lines or their dates, and never moves an open
  reader page. History shows the adopted opening at its own time, under later local ones.
- **Reopening.** A reopening of the account's own chapter waits on this device. Suppose a place arrives that was made
  before the reopening and points to another chapter. `ResumeRule` then weighs the two as openings made without
  knowledge of each other.
  - If the reopening wins, it is sent now with its own time.
  - If it loses, the arriving place is adopted and the reopening is settled for good. A restart, a sign-in or an
    Undo does not bring it back.
- **Sign-in.** At sign-in, only openings made while signed out have a say, with any opening that had not been sent
  when the device signed out. If one is newer than the account's place and in another chapter, `ResumeRule` weighs the
  two as openings made without knowledge of each other. If the opening wins, it is sent with its own time before
  anything is adopted. A chapter that another device finished, and that this device learns of only at sign-in, was not
  known read when it was opened here, so opening it is no reread.
- **What a sign-in says.** Everything goes with the time it was really done, never with the time of the sign-in. The
  service keeps the newest, so the order in which devices sign in makes no difference.
  - An opening has its own time. A place in a chapter has the time of the chapter's last opening; the end of a finished
    chapter, that of its first finish. "Finished" has the time of the first finish. "Unread" has no time and is not said
    at a first sign-in.
  - What has no known time goes as of 1 January 2020, 00:00 UTC: it fills a gap, and everything with a real time beats
    it. That is so for what History does not have, and for what is dated more than two minutes ahead of the clock. For an
    opening of that time History gets no line and "last read" stays; Continue follows it.
  - Signing in to the same account again, a device says only what differs from what it last knew of the account. A mark
    that differs was made after the sign-out, unless it waited to be sent then: that one keeps its time. An opening of the
    account's own chapter is sent too, except when the chapter is finished and this device did not know it. Another account is told all, as at a first sign-in.
  - A book that comes into the library later says what was read of it in the same way.
- **Outside the library.** Sync carries no opening of a book that is not in the library. When the book comes in, put
  back with Undo or added later, the openings made while it was out count like openings made while signed out:
  - A book that was never in the library: all of its openings were made outside it. A book that was removed: those
    made after it was removed. A second removal before they are weighed does not move that time.
  - They are weighed once, at the first complete pull after the book comes in, against the account's place as that
    pull leaves it. If the newest of them is newer than the account's place and in another chapter, `ResumeRule`
    weighs the two as openings made without knowledge of each other. If the opening wins, it is sent with its own
    time and both devices follow it. If it loses, or is older, nothing is sent and Continue follows the account.
  - As at sign-in, a chapter that another device finished, and that this device learns of only when the book comes
    in, was not known read when it was opened here, so opening it is no reread.
  - An opening made in the library after the book came in replaces them. One made before the book left, and sent
    only after it came back, does not: once its claim has gone, they are weighed against the place it leaves. History's
    time of an opening says which it is; a note for sync may be dated a little later.
  - The book may leave or come in on another device, by sync, as well as on this one.
- **A waiting reopening** keeps waiting through a restart, a sign-out and sign-in, and a removal undone.
- **Undo.** Putting a book back with Undo, with nothing opened while it was out of the library, sends nothing as a
  Resume claim when the account already has a place.
- **One-time repair.** Each account gets one repair, after the first complete pull. It skips books with an unsent
  opening and books whose place points to a missing or shared chapter.

## Format

| Field | Meaning |
| --- | --- |
| `book` | The one book of every timeline: its link and how many chapters it lists (`/c/1` to `/c/N`, "Chapter n"). |
| `rereadAfterMillis` | `ContinueRule.REREAD_AFTER_MILLIS`. A reread is an opening at least this long after the first finish. |
| `vectors[].chapters` | Optional. How many chapters a device lists, if not the book's number. |
| `vectors[].clocks` | Optional. Seconds a device's clock is ahead of the service's (negative if behind). |
| `vectors[].signedOut` | Optional. Devices that have the book in their library and have never signed in. |
| `vectors[].outside` | Optional. Devices that store the book but have never had it in their library. |
| `vectors[].steps` | The timeline, in order. `at` is seconds after the start; it holds for later steps until changed. |

Both devices add the book to their library and sync once before the first step, except those in `outside`, which
store the book's chapters and sync without adding it, and those in `signedOut`, which add it and do not sync.

| Step | What the device does |
| --- | --- |
| `open` | Opens `chapter`. `incognito`: in Incognito. `unnoted`: as an earlier version did, with no note for sync. `chosenBefore`: the chapter was chosen this many milliseconds before History was written and noted. |
| `read` | Reads `chapters` to their end. `undated`: without the time of it. |
| `unread` | Marks `chapters` unread. |
| `forgetHistory` | Clears History. |
| `scroll` | Reads `chapter` to `fraction`. |
| `list` | Lists chapters 1 to `chapters` on the device, as a refresh of the book that finds new ones. |
| `sync` | A full sync: sends, then pulls. `sendsResume` checks whether a Resume claim went to the service. |
| `fetch` | Pulls without sending. |
| `collect` | Moves noted changes into the outbox without sending them. |
| `reject` | The service refused the waiting Resume claim. |
| `hold` | Holds a Resume claim of `chapter` for a chapter link. `releasable`: as the claim of the opening at `since`, released at the next sync after `verified`. |
| `verified` | The links of the device's held Resume claims check out. |
| `share` | The link of `chapter` is shared with another chapter on this device. |
| `signOut`, `signIn` | Leaves sync; signs in again and syncs (with `sendsResume`, as `sync`). `signIn` with `apart`: it ends before the device sees anything of the others. With `stamped`: as an earlier version did, all it sends carries the time of the sign-in. |
| `remove`, `undo` | Removes the book from the library; puts it back. |
| `add` | Adds the book to the library: for a device in `outside`, for the first time. |
| `restart` | Closes the app and opens it again. |
| `forgetRepair` | As after an update from an earlier version: the one-time repair has not run. |
| `expect` | `account`: the chapter of the account's place. `continue`: Continue on each device. `history`: History on a device, newest first. `held`: held Resume claims on a device. `place`, `finished`: the place in a chapter, and whether it is finished, in the account and on each device, or only on those in `on`. |
