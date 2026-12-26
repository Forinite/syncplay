# SyncPlay 2 (Android)

One phone plays music; every joined phone plays it at the same moment, like several speakers
of one system. In testing against simulated phones (different clocks, clock drift, speaker
latency and Wi-Fi jitter), all devices stayed within about 0.5 ms of each other. People start
hearing an echo at around 10–20 ms.

## Requirements
- Android 8.0+ on every phone.
- All phones on the **same Wi-Fi network**, or joined to the **host phone's hotspot** (no internet needed).
  Some public/hotel/office Wi-Fi blocks phones from talking to each other; use a hotspot there.
- Keep the app installed on all phones. It keeps running with the screen off (it shows a notification).

## Use
1. Host phone: open SyncPlay → **Host a session**.
2. Other phones: open SyncPlay → tap the host's name under **Join a host** (or type the address shown on the host).
3. Host: **Pick file** (MP3, M4A/AAC, FLAC, OGG, Opus, WAV, or the sound of a video), then Play / Pause / Stop / drag to seek.
   Phones that join while music is playing start straight away, in sync.
4. Optional fine-tuning: on the host press **Test beeps**, then open **Speaker delay** on the phone to adjust. Stand between two phones: one clean click = in sync,
   a double click = one phone is late. On the late phone press **+1 / +10** (or **-** on the early one) until you hear
   one click. The setting is saved per phone. Phones playing through Bluetooth speakers or headphones usually need
   +100 to +250 ms, because Android does not always report Bluetooth delay.

## Build
Open the folder in Android Studio and press Run, or push to GitHub: `.github/workflows/build.yml` builds the APK
(Actions → latest run → Artifacts → `echo-debug`, which holds `echo-<version>-debug.apk`). `app/debug.keystore` stays in the repo so new builds install
over old ones. No libraries are used besides the Android framework.

## How it works (and what changed from v0.6)
The old version linked phones over Bluetooth (Nearby) in a relay tree, measured clocks once, and started
`MediaPlayer` at a planned moment. That cannot stay in sync: Bluetooth timing is uneven, errors add up at every hop,
`MediaPlayer.start()` takes a different 50–300 ms on each phone, nothing corrects drift during the song, and each
phone's own decoder adds its own delay. v2 replaces all of that:

| Part | v2 |
|---|---|
| Network | Wi-Fi star: every phone talks straight to the host (TCP for audio, UDP for clock pings). No relays. |
| Clock | Each phone pings the host 4×/s **for the whole session**. Only the fastest round trips are trusted, and a line fit gives offset **and drift**. Wi-Fi power saving is switched off by Wi-Fi locks while a session runs. |
| Audio | The **host decodes** the file to PCM once. Every device gets identical samples, so decoder differences between phone models cannot shift timing. |
| Timing | The audio is cut into *segments*. A segment says "frame 0 is heard at host time t0", so frame k is heard at t0 + k/rate. Every block is sent 2.5 s ahead, which is each phone's safety buffer. |
| Playback | `AudioTrack` (not MediaPlayer). `AudioTrack.getTimestamp()` reports when a frame actually left the speaker, so each phone's own output latency is **measured**, not guessed. |
| Staying locked | Every 10 ms, each phone compares the frame it is about to play with the frame the host timeline says should be heard then. Tiny error: nothing. Small error: 1–4 samples per 10 ms are added or dropped by stretching the block slightly (inaudible). Large error (after a freeze): it jumps to the right frame. |
| Host's own speaker | Plays through the exact same engine, so the host is not "special". |
| Late join / dropouts | Late joiners get the last ~3 s plus the live stream and lock in. Missing data plays as silence without moving the timeline. Links reconnect by themselves. |

### Files
- `Proto.kt`: wire format, ports (TCP 50505, UDP 50506 clock, UDP 50507 discovery), timing constants.
- `ClockSync.kt`: host time server, client pinger, and drift-aware estimator.
- `Player.kt`: the synchronized AudioTrack playout engine.
- `PcmSource.kt`: file decoder (MediaExtractor + MediaCodec) and the test-beep generator.
- `Host.kt` / `Client.kt`: the two roles. `Net.kt`: addresses and discovery beacons.
- `SyncService.kt`: foreground service, wake lock, Wi-Fi locks. `Engine.kt`: session state and log. `MainActivity.kt`: the screens. `Ui.kt`: colours and view building blocks.

## Known limits
- Streaming apps (Spotify, YouTube…) cannot be played through it; it plays files on the host phone.
- Audio is sent uncompressed (about 1.5 Mbit/s per phone). Fine for ~10 phones on normal Wi-Fi or a hotspot.
- The old PC app (syncplay-pc) speaks the old protocol and does not work with v2.
- Phones that report no audio timestamps fall back to an estimate. Use the delay correction on those.
