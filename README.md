# ReFreePlay

**Instant replay and delayed video for Android.** ReFreePlay (referee + free play + replay) keeps
recording into memory, so you can look back at what just happened. It works for any sport, for
dancing and for anything else that moves too fast to judge at once:

- **Refereeing**: when a situation was too fast to judge, press **REPLAY**. The last *N* seconds
  play immediately. You can scrub, step frame by frame and slow it down to ½, ¼ or ⅛ speed.
- **Practice**: set a display delay and the screen continuously shows what the camera saw *N*
  seconds ago, like a mirror that runs late. Set up the phone, do your exercise, then walk over
  and watch yourself, like an outside eye on your technique and posture.

Clips can be cut to length and saved, or quick-saved with one tap. Saved videos have sound.

## Install

Download `ReFreePlay.apk` from the [Releases](https://github.com/kilian-m/refreeplay/releases) page and
open it on the phone. Requires Android 10 or newer.

1. Android asks for permission to install from that source (Files, Chrome, Gmail…). Allow it,
   then tap **Install**.
2. **Samsung:** if the install is refused, turn off *Auto Blocker* under Settings → Security and
   privacy while installing.
3. Google Play Protect may warn about an unknown app. Choose *Install anyway*. The warning
   appears because ReFreePlay isn't distributed through the Play Store.

Or with USB debugging: `adb install -r ReFreePlay.apk`

## Using it

**⚙** opens the settings. Two of them decide how ReFreePlay behaves:

- **Replay length**: how much video is kept in memory. **REPLAY** shows all of it.
- **Display delay**: the screen shows the camera picture this many seconds late. **0** shows the
  live picture (for refereeing); for example **5** gives you time to walk over and watch yourself
  (for practice). The delay can't be longer than the replay length.

### Live screen
- **REPLAY** (it shows the replay length) opens the replay screen.
- **Quick save** stores the whole buffer (the last *N* seconds) in `Movies/ReFreePlay`, without asking.
  With camera phones, every camera gets its own video, named after it.
- **Sound**: the microphone is recorded along with the picture and goes into every saved video.
  The replay on the phone itself plays without sound. Android asks for the microphone once; if you
  say no, videos are saved without sound (to change this later: Android Settings → Apps →
  ReFreePlay → Permissions).
- **Volume keys** or a **Bluetooth selfie remote** (it sends Volume Up) also start a replay.
- Pinch to zoom; double-tap resets the zoom.
- With a display delay, the blue **⏱ DELAY** badge shows it (tap it to open the settings).
  Right after starting or changing settings, the buffer fills first: "Delayed view starts in … s".
  With the front camera, the delayed image is mirrored, like a mirror.
- **Without a display delay, the buffer is frozen while a replay is open.** The decision break
  isn't recorded, so the incident stays in memory and can be replayed again after going back.
  With a display delay, recording continues while you watch the replay.

### Replay screen
- **Timeline**: drag for coarse positioning. **Swipe on the video** for fine scrubbing: one
  screen width covers 4 s.
- **Tap the video** to hide the controls and see the whole picture; a thin progress line and the
  time stay at the bottom, and swiping still scrubs. Tap again to show the controls.
  **Double-tap** plays or pauses.
- **◀| / |▶** step exactly one frame.
- The **speed button** cycles 1× → ½× → ¼× → ⅛×.
- The time display counts toward the moment the button was pressed (`0.00 s`).
- **⤓ (save)** opens a two-handle slider to choose the part to keep. The video shows the frame
  under the handle you drag; a white line marks the current position. **▶ Play** plays exactly
  the part that will be saved. Here too, tapping the video hides the cut panel; the thin line at the
  bottom then shows the selected part in red with a white marker at the current position, and the
  time and the length of the cut stay. Double-tapping plays the selected part.
  **Save as…** then opens Android's file dialog, so you can choose any folder or Google Drive
  and a file name.

  The start of a cut snaps to the nearest earlier key frame, at most 0.5 s earlier, because clips
  are cut without re-encoding.
- **LIVE**, Back or Volume Down returns. Volume Up / remote plays or pauses.

### Portrait and landscape
ReFreePlay follows the phone's orientation; if auto-rotate is locked, it stays in that orientation.
Rotating doesn't interrupt recording. Replays are shown upright according to how the phone was
held when the button was pressed. In landscape, REPLAY and Quick save sit at the bottom left, so they
stay reachable on a half-folded foldable phone standing like a camera stand.

Android's navigation buttons (back, home, recent apps) stay visible: at the bottom in portrait, at
the side in landscape. The picture and the app's buttons keep clear of them.

### More cameras: camera phones
A phone normally works on its own: it is the **main phone**, with its camera and the replays.
Other phones can be added as more cameras. Such a **camera phone** only sends its picture over
Wi-Fi; the main phone keeps it in memory next to its own and offers the replay, cutting and saving
as usual. No router or internet is needed: the main phone opens its own hotspot.

1. **Main phone:** ⚙ → **Add a camera phone**. Android asks once for the permission it requires
   for opening a hotspot (*Nearby devices*; *Location* up to Android 12). The phone then shows a
   QR code.
2. **The other phone:** ⚙ → *This phone is* → **Camera phone**. It looks for the QR code with its
   camera right away: point it at the main phone. Android asks whether to connect to the main
   phone's hotspot: confirm.
3. The main phone shows the new camera's picture. The button at the top names the camera on
   screen ("⇄ This phone", "⇄ Camera 1"); tap it to see the next one.

- **REPLAY** takes a clip of every camera. The same button on the replay screen switches to the
  next camera at the same moment, playing or paused. Cutting and saving apply to the camera on
  screen; **Quick save** on the live screen saves all cameras. The phones compare their clocks
  once a second, so the cameras line up to about a frame.
- **Sound comes from the main phone only.** Camera phones record none; the videos of all cameras
  are saved with the main phone's sound.
- **Everything is set on the main phone.** Replay length and display delay apply to all cameras.
  ⚙ lists the camera phones; **Camera settings** next to one chooses its camera, resolution,
  frame rate and quality. A camera phone's own ⚙ only lets it become a main phone again.
- All cameras share the memory (see *Settings* below): with one camera phone the longest possible
  replay is half as long.
- If the connection drops, the camera phone connects again on its own and the video already
  received stays; the part in between is missing. If the hotspot itself is gone (for example the
  main phone's app was closed), the camera phone looks for a QR code again: show a new one with
  **Add a camera phone**.
- The camera phone's status line shows "⚠ connection too slow" when Wi-Fi can't keep up. Move the
  phones closer or choose a lower quality or frame rate for it.
- **More than one camera phone can be added, but this is not tested** and may overload the main
  phone, which receives all pictures and records itself; it says so when the second one connects.
- The hotspot's name and password are new every time; they travel in the QR code together with a
  one-time key, without which the main phone accepts no connection. The video itself is only
  protected by the hotspot's Wi-Fi encryption.

### Settings
Changes are applied when you close the settings dialog.

| Setting | Notes |
|---|---|
| Camera | All cameras and lenses the phone exposes, with field of view. Default: the widest back camera. |
| Resolution | 16:9, from 640×360 up to 4K. Default 1080p. |
| Frame rate | 60 or 30 fps. Default 60. |
| Quality | Bitrate: Standard / High / Maximum. |
| Replay length | 1 to 600 s: how much video is kept in memory. |
| Display delay | 0 (live) up to the replay length. |
| This phone is | **Main phone** (the default) or **Camera phone**; see *More cameras* above. Camera, resolution, frame rate, quality, replay length and delay are only shown on a main phone. |

The buffer always holds exactly the replay length (plus up to half a second, because it's
trimmed at key frames). The dialog shows how much memory the settings need and how much this
phone can safely use: 30 % of its RAM (on an 8 GB phone about 2.2 GB; more made the phone drop
frames in tests). **Settings that need more are not applied**; a short message explains why, and
you can go back and change them. Settings stored earlier that don't fit (for example from an
older version) are never changed automatically: each time the app is opened fresh, a warning
lets you change them or continue anyway. As a
guide, 1080p/60 at "High" needs about 3 MB per second, so
600 s need about 1.8 GB; at "Standard" or 30 fps it's less. If a busy scene needs more than
estimated, the buffer simply uses more memory, up to the safe limit; only if even that is not
enough does the status line show "⚠ memory full" and the buffer gets a little shorter.

## Notes
- Some phones, for example Samsung, don't officially offer 60 fps to third-party apps. ReFreePlay
  then marks 60 fps as "not officially supported" and tries it anyway. The status line shows the
  measured frame rate in brackets; choose 30 fps if it stays low. Small sensors such as
  ultra-wide lenses may also drop below 60 fps in dim light.
- Keep the phone on a charger for long sessions. Running the camera and encoder nonstop uses
  a lot of power and warms the phone.
- Video stays in RAM until you save it. Nothing is written to storage on its own.

## How it works

```
Camera2 ──┬──> SurfaceView (live preview)
          └──> MediaCodec H.264 encoder (key frame every 0.5 s)
                    └──> FrameRingBuffer: compressed frames in native shared memory
                           ├─ REPLAY / REVIEW → virtual MP4 (header generated, frames read from RAM) → ExoPlayer
                           ├─ Display delay → MediaCodec decoder → TextureView, each frame shown N s late
                           └─ Quick save / cut → MediaMuxer (copy, no re-encoding) → Movies/ReFreePlay or "Save as…"
                                                     ↑
Microphone ──> AAC encoder ──> AudioRecorder: the same length of sound in memory, added when saving
```

| File | Purpose |
|---|---|
| `CameraCatalog.kt` | Lists cameras/lenses, resolutions and frame rates; picks defaults |
| `CameraController.kt` | Camera2 session, zoom |
| `VideoEncoder.kt` | Surface-input H.264 encoder that feeds the buffer |
| `AudioRecorder.kt` | Main phone: records the microphone as AAC, keeps as much of it as the video buffers hold, and places it in a saved video by the time each frame was recorded |
| `StreamLink.kt` | Camera phones: sends the encoder's output over a TCP connection into a buffer on the main phone (sender, receiver for several camera phones, wire format, clock comparison, reconnecting) |
| `Pairing.kt` | Camera phones: the main phone's hotspot, joining it from a camera phone, and the QR code that carries the connection data |
| `CameraRemote.kt` | Camera phones: what their cameras can do and which settings the main phone chose for them, as JSON |
| `FrameRingBuffer.kt` | Ring buffer in shared memory segments (freeze, pins for replays and saving), MP4 writer |
| `VirtualMp4.kt` | Serves a replay to ExoPlayer as an MP4 that is never written: opens instantly at any length |
| `DelayedViewer.kt` | Decodes the buffer with a fixed delay for the display delay |
| `ReplayController.kt` | ExoPlayer wrapper: throttled exact scrubbing, frame stepping |
| `Prefs.kt` | Settings and buffer memory sizing |
| `MainActivity.kt` | UI, gestures, keys, saving, settings dialog with memory check |

## Building

Requires JDK 17 and the Android SDK (platform 35). Open the folder in Android Studio, or:

```
gradlew assembleRelease
```

The release APK is signed with the local debug key, so it can be sideloaded:
`app/build/outputs/apk/release/app-release.apk`.

For testing over USB, settings can be passed as launch extras, and the app logs its capabilities,
measured fps and timings under the tag `ReFreePlay`:

```
adb shell am start -n io.github.kilianm.refreeplay/.MainActivity --ef replay 30 --ef delay 3
adb logcat -s ReFreePlay
```

## License

Copyright (C) 2026 kilian-m

ReFreePlay is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE), as published by the Free Software Foundation.
In short: anyone may use, change and share it for any purpose; whoever passes on a changed
version must publish its source under the same license.

ReFreePlay is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
license for details.

Versions up to 0.8 were released under the PolyForm Noncommercial License 1.0.0.

Uses AndroidX, Material Components, Media3 (ExoPlayer) and ZXing, all under the Apache License 2.0.
