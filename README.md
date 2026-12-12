# Spatial Player

Android 14+ media player with hardware HDR10/HLG video, bundled FFmpeg surround audio,
and route-aware Android spatial audio with head tracking on supported headsets.

- Blu-ray M2TS with native HEVC/HDR and DTS-HD; AC3, EAC3, TrueHD, and DTS/DTS-HD decoding.
- Route-aware spatial audio (auto-off on built-in speakers and non-head-tracking Bluetooth, auto-on with head-tracking headsets, plus manual override), stereo-to-5.1 presets, editable 6-channel matrix, and real-time audio pre-gain (`-12` to `+18 dB` with soft limiting).
- Embedded and external sidecar subtitles (loaded in batches), Matroska chapters, decoder policy selection, pinch-to-zoom, scaling controls, and live HDR mapping inspection.
- Poweramp integration, picked folders, and MediaStore files; background playback with separate music/video policies.
- Kyant0 Backdrop Liquid Glass controls, live video backdrops, sensor highlights, progressive scroll-edge blur, and a Liquid Glass buffering indicator.
- Fixed-time swipe seeking with a live time chip, unified system brightness gestures, spring button feedback, and a 120 Hz UI preference.
- Settings → Glass playground offers an adjustable material sandbox.

Build with **JDK 21** and **Android SDK 36**. Media3 and nextlib remain pinned in the version catalog.

Downloads: [GitHub releases](https://github.com/XiaoGanCN/SpatialPlayer/releases).
The app ID is `org.spatialplayer` (`org.spatialplayer.debug` for debug builds).

```sh
./gradlew :app:assembleDebug :app:assembleRelease :app:lintDebug
python3 tools/verify-host.py         # JAVA_HOME=JDK 21; cached Kotlin compiler required
```

Device regression suites live in `tools/verify-*.py` and `tools/verify-*.sh`; `tools/smoke-test.sh` covers basic playback.
Generate fixtures with `tools/make-host-test-media.sh` or `tools/make-test-media.sh`.
The harnesses preserve app data; settings changed during checks must be restored.
See `HANDOFF.md` for device constraints, known issues, and test details.

Enable spatial audio in Android settings and connect a compatible headset. Head tracking and
recentering are controlled by Android and the headset.

App source: MIT ([LICENSE](LICENSE)). Distributed builds bundle GPL-3.0 nextlib and are GPL-3.0.

Inter typeface is distributed under the SIL Open Font License; its license is bundled in the app.

Playback timeline lens renderer adapted from [Liquid-Glass-Android](https://github.com/QWEA0/Liquid-Glass-Android) under MIT; license and revision are bundled.

Production glass and controls use Kyant0 Backdrop and Shapes under Apache-2.0; upstream licenses and revision are bundled.
Native HDR video stays on its own `SurfaceView` with SDR controls.
