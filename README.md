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

## Video (v0.6)
"Play a video (its sound goes to everyone)": the video plays only on this phone. Its sound track is copied out
without re-encoding and sent to the others with the same steps as an audio file, and the video starts at the same
moment. Works when the video's sound is MP3 or AAC (most phone/web videos). Other sound formats (AC3, Opus, ...)
must be sent from the PC app, which converts them. If the other phones stay silent on an AAC video, tell me: AAC is
sent as a raw ADTS stream so it can start before it is fully received.
"Start this phone earlier by (ms)" tunes this phone: if it is heard late (video start is often slower than
audio), enter a positive number such as 60.

## PC link (v0.5)
The tick box "Also link to PCs on the same Wi-Fi network" lets the phone link to the PC app (see the
syncplay-pc folder). PCs cannot use Nearby, so this link goes over the local network (no internet needed,
a hotspot works). The screen shows "PC link: ip:port" if you ever need to type it into the PC app.
Phone to phone is still Bluetooth only.

## Bluetooth-only search (v0.4)
The tick box "Bluetooth-only search and connect" (on by default) tells Nearby to advertise and scan with
Bluetooth only, so phones find each other and connect with no shared Wi-Fi network. Bluetooth AND Location
must be switched on (Android needs Location for Bluetooth scanning; the app does not use your position).
The app checks this when you press Start session. Untick the box to let Nearby also use Wi-Fi to search.
The audio itself may still be moved over a faster direct link that Nearby sets up between the two phones
after connecting (this needs no router).

## How it works (v0.3: paused streaming + quiet sync)
1. Links: Nearby Connections (P2P_CLUSTER), group ids, no loops, so the group is a tree.
2. First part: the sender streams only the first part of the file: 10% or 1 MB (whichever is smaller),
   but never less than about 20 s of audio, because the player reads ahead while streaming is paused.
   Every phone relays packets to its other neighbours the moment they arrive.
3. Pause: the sender stops sending audio. Each phone confirms (ACK) up the tree when it and everything
   behind it has the first part.
4. Quiet sync: when all have confirmed, the sender floods SYNC. Every phone measures its clock offset to
   every neighbour (10 pings, nothing else on the links), then reports SYNCED up the tree.
5. Start: when all are SYNCED, the sender sets the start time 10 s ahead and floods START. Each hop converts
   the time into the next phone's clock.
6. Play: the player was prepared in advance; each phone starts it at the exact moment.
   Streaming stays paused until 5 s after playback has started, then the rest flows. Packets are written
   into one growing file, and the player waits (never stops) if it catches up with the data.
7. The log shows "PLAY started X ms after the planned time" and, 2 s later, "CHECK 2 s in: player position
   vs expected". Compare those lines across phones to see any remaining offset.

## Known limits
- The link must be faster than the audio bitrate after streaming resumes.
- m4a/MP4 files whose index is at the END cannot start until everything has arrived.
- Fixed-size packets, not 2-second slices; they join into one file, so no gaps from the splitting.
- If a link drops mid-stream, phones behind it only keep the part that arrived.
- Speaker delay differences between phone models (20-200 ms) are not corrected yet.
- One file at a time. Limit 100 MB.
