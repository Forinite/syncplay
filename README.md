# SyncPlay (Android)

One phone in a group sends an audio file. Every phone receives it and confirms. Then the sender
sets a start time at least 10 s away and all phones play the file at that moment.

## Build
Push this folder to GitHub. The workflow in .github/workflows builds the APK
(Actions > latest run > Artifacts). Or open in Android Studio and Run.
Keep app/debug.keystore in the repo so new builds install over old ones.

## Use
1. On every phone: Start session (allow the permissions). Keep the app open, screen on.
2. Search on two phones at the same time to link them. A middle phone needing two links searches twice.
3. On any phone: "Pick audio and send to everyone".
4. Watch progress. When everyone has confirmed, the clocks are re-synced and the start is set 10 s ahead.
   "Stop / cancel playback" stops it on all phones.

## How it works
- Links: Nearby Connections (P2P_CLUSTER), group ids, no loops (same as Multilinked), so the group is a tree.
- File: Payload.fromFile, store-and-forward. Each phone checks the SHA-256 before passing it on.
- Confirmations: each phone sends ACK to its parent after it AND everything below it has the file.
  The sender knows who confirmed (names are listed in the log). If a link drops, that branch is skipped.
  "Start without waiting" skips branches that have not confirmed yet.
- Clock sync: every link runs PING/PONG bursts (NTP style, smallest round trip wins) every 3 s.
  START carries the play time; each hop converts it into the next phone's clock. No shared clock needed.
- Playback: the player is prepared in advance, the app waits until the exact time and starts it.
  A phone that gets START late skips into the song at the right position.

## Known limits (v0.1)
- Typical sync error is tens of ms; different phone speakers add their own delay (20-200 ms) that is not corrected yet.
- Each hop receives the whole file before passing it on, so deep chains take longer.
- Only one file at a time. Not compiled in this environment: first build may need small fixes.
- Large files over P2P_CLUSTER may be slow. Test with a small file first. Limit is 100 MB.
"# syncplay" 
