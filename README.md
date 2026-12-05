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

## How it works (v0.2: streaming)
- Links: Nearby Connections (P2P_CLUSTER), group ids, no loops, so the group is a tree.
- The file is cut into 28 KB packets and streamed. Every phone passes each packet on to its other
  neighbours the moment it arrives (cut-through relay), so phones far from the sender get it too,
  without waiting for the whole file at each hop.
- Packets are written into one growing file by position, so they always join up in the right order.
- The player (MediaPlayer with a custom data source) reads that growing file. If playback catches up
  with the data, it waits instead of stopping, then carries on.
- First part: min(10% of the file, 1 MB). When a phone and everything behind it have this first part,
  it confirms (ACK) up the tree. When the sender has all confirmations it re-syncs clocks and sets the
  start 10 s ahead. The rest keeps streaming the whole time.
- A phone that has the whole file checks its SHA-256 and shows a warning if it is damaged.
- Clock sync: PING/PONG bursts on every link (smallest round trip wins), START time is converted hop by hop.
- "Start without waiting" skips branches that have not confirmed. They join late if the START reaches them.

## Known limits
- The link must be faster than the audio bitrate (about 16-40 KB/s for MP3), counted across every hop.
- m4a/MP4 files whose index is at the END of the file cannot start until everything has arrived. MP3, OGG, FLAC, WAV and most AAC work.
- Packets are fixed size, not 2-second slices (cutting audio by time needs a decoder for each format).
  They are added to one file, so there are no gaps from the splitting itself.
- If a link drops mid-stream, phones behind it only keep the part that arrived.
- Typical sync error is tens of ms; speaker delay differences (20-200 ms) are not corrected yet.
- One file at a time. Limit 100 MB.
