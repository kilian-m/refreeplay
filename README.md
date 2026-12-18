# ReFreePlay

**Instant replay and delayed video for Android.** ReFreePlay (referee + free play + replay) keeps
recording into memory, so you can look back at what just happened. It works for any sport, for
dancing and for anything else that moves too fast to judge at once:

- **Refereeing**: when a situation was too fast to judge, press **REPLAY**. The last *N* seconds
  play immediately. You can scrub, step frame by frame and slow it down to ⅛ speed.
- **Practice**: set a display delay and the screen shows what the camera saw *N* seconds ago,
  like a mirror that runs late. Do your exercise, then walk over and watch yourself.
- **Catching the moment**: leave ReFreePlay running while you try something again and again.
  When it finally works, press **Quick save** and keep just those seconds, instead of filming
  for half an hour and filling the phone with one huge video.

Clips can be cut and saved, with sound. Video stays in memory until you save it.

## Install

Download `ReFreePlay.apk` from the [Releases](https://github.com/kilian-m/refreeplay/releases) page
and open it on the phone (Android 10 or newer). Android asks for permission to install from that
source, and Google Play Protect may warn about an unknown app, because ReFreePlay isn't in the
Play Store. On a Samsung phone that refuses the install, turn off *Auto Blocker* under Settings →
Security and privacy while installing.

## Using it

**⚙** opens the settings. Two of them decide how ReFreePlay behaves:

- **Replay length**: how much video is kept in memory (1 to 600 s).
- **Display delay**: **0** shows the live picture, for refereeing. A value such as **5** shows the
  picture that many seconds late, for practice.

### Live screen
- **REPLAY** opens the replay. The volume keys and a Bluetooth selfie remote do the same.
- **Quick save** stores everything in memory as a video in `Movies/ReFreePlay`.
- Pinch to zoom; double-tap resets the zoom.
- Recording continues while a replay is open. What the replay shows stays available until you
  close it, however long that takes.
- The microphone's sound goes into every saved video; the replay on the phone itself is silent.
  If you deny the microphone permission, videos are saved without sound.

### Replay screen
- Drag the **timeline** for coarse positioning; **swipe on the video** for fine scrubbing.
- **◀| / |▶** step one frame. The **speed button** cycles 1× → ½× → ¼× → ⅛×.
- **Tap the video** to hide the controls; **double-tap** plays or pauses.
- The time counts toward the moment REPLAY was pressed (`0.00 s`).
- **⤓** opens the cut view: two handles choose the part to keep, **▶ Play** previews it, and
  **Save as…** opens Android's file dialog. A cut starts up to 0.5 s earlier than chosen, because
  clips are saved without re-encoding.
- **LIVE**, Back or Volume Down returns to the live screen.

ReFreePlay follows the phone's orientation; rotating doesn't interrupt recording.

### More cameras (experimental)

> **This feature is experimental.** It was tested with few phones and only one camera phone at a
> time. How well it works depends on both phones and on the Wi-Fi between them: some combinations
> drop frames or lose the connection.

Other phones can serve as extra cameras. Such a **camera phone** sends its picture over Wi-Fi to
the **main phone**, which keeps it in memory next to its own. No router or internet is needed:
the main phone opens its own hotspot.

1. **Main phone:** ⚙ → **Add a camera phone**. Android asks once for the permission it requires
   for opening a hotspot; then the phone shows a QR code.
2. **Other phone:** ⚙ → *This phone is* → **Camera phone**. Point it at the QR code and confirm
   joining the hotspot.
3. The button at the top of the main phone ("⇄ This phone", "⇄ Camera 1") switches between the
   cameras, on the live screen and in a replay.

- **REPLAY** takes a clip of every camera, and **Quick save** saves all of them. Cutting applies to
  the camera on screen. The sound always comes from the main phone.
- Everything is set on the main phone, including each camera phone's camera, resolution, frame
  rate and quality (⚙ → **Camera settings**).
- All cameras share the memory: with one camera phone, the longest possible replay is half as long.
- After a lost connection the camera phone connects again on its own; the part in between is
  missing. "⚠ connection too slow" on the camera phone means Wi-Fi can't keep up: move the phones
  closer or lower its quality or frame rate.
- The video is protected only by the hotspot's Wi-Fi encryption. The hotspot's name and password
  are new every time and travel in the QR code, together with a one-time key.

### Settings

| Setting | Notes |
|---|---|
| Camera | All cameras and lenses the phone exposes. Default: the widest back camera. |
| Resolution | 16:9, from 640×360 up to 4K. Default 1080p. |
| Frame rate | 60 or 30 fps. Default 60. |
| Quality | Bitrate: Standard / High / Maximum. |
| Replay length | 1 to 600 s. |
| Display delay | 0 (live) up to the replay length. |
| This phone is | **Main phone** (the default) or **Camera phone**. |

The buffer may use up to 30 % of the phone's RAM, about 2.2 GB on an 8 GB phone. The dialog shows
how much the chosen settings need, and settings that need more are not applied. As a guide,
1080p at 60 fps and "High" needs about 3 MB per second, so 600 s need about 1.8 GB.

## Notes
- Some phones, for example Samsung, don't officially offer 60 fps to other apps. ReFreePlay tries
  it anyway and shows the measured frame rate in the status line; choose 30 fps if it stays low.
- Keep the phone on a charger for long sessions: camera and encoder use a lot of power.

## How it works

```
Camera2 ──┬──> SurfaceView (live preview)
          └──> MediaCodec H.264 encoder (key frame every 0.5 s)
                    └──> FrameRingBuffer: compressed frames in native shared memory
                           ├─ Replay → virtual MP4 (frames read straight from RAM) → ExoPlayer
                           ├─ Display delay → MediaCodec decoder → TextureView, N s late
                           └─ Saving → MediaMuxer (copy, no re-encoding), with the sound
Microphone ──> AAC encoder ──> AudioRecorder: the same length of sound in memory
```

## Building

Requires JDK 17 and the Android SDK (platform 35). Open the folder in Android Studio, or run
`gradlew assembleRelease`. The APK is signed with the local debug key, so it can be sideloaded:
`app/build/outputs/apk/release/app-release.apk`.

`gradlew testDebugUnitTest lintDebug` runs the unit tests and Android lint. Lint errors stop the
build, and so does text shown to the user that is not in `res/values/strings.xml`.

For testing over USB, settings can be passed as launch extras; the app logs under the tag
`ReFreePlay`:

```
adb shell am start -n io.github.kilian_m.refreeplay/.MainActivity --ef replay 30 --ef delay 3
adb logcat -s ReFreePlay
```

## License

[GNU General Public License v3.0](LICENSE). Uses AndroidX, Material Components, Media3 (ExoPlayer)
and ZXing, all under the Apache License 2.0.
