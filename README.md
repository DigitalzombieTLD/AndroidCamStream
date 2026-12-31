# AndroidCamStream

Turn an old Android phone (Android 9+) into a network camera, similar to DroidCam. Video **and** audio are streamed over Wi-Fi, in the background and with the screen off, and the stream comes back by itself after a crash or reboot.

## Features

| | |
|---|---|
| **Web interface** | `http://<phone-ip>:8080/` shows the live video and camera controls that are auto-detected from what the phone's camera supports (zoom, exposure, focus, white balance, effects, torch, ...). |
| **MJPEG** | `http://<phone-ip>:8080/stream.mjpg` for browsers, VLC, ffplay, motion, Home Assistant, ... |
| **RTSP** (H.264 + AAC) | `rtsp://<phone-ip>:8554/live` for VLC, ffplay, Frigate, Blue Iris, ... (UDP and TCP). |
| **Snapshot / audio** | `/snapshot.jpg`, `/audio.wav` (16-bit 44.1 kHz mono PCM, playable in browsers and VLC). |
| **Camera, resolution, fps** | Front/back switch, every resolution the camera offers (up to 1920x1080) and the frame rates it can deliver at that resolution. Settable in the web UI and in the app. |
| **Text overlay** | Burned into the video (MJPEG *and* RTSP): any text, 9 positions (4 corners, 4 edge centers, center), font, bold/italic, color, size. Settable in the web UI and in the app. Handy to tell several phones apart. |
| **Always on** | Foreground service with CPU + Wi-Fi wake locks: keeps streaming in the background and on the lock screen. |
| **Self-healing** | Camera is re-opened after disconnects/errors/stalls; the service is restarted after a crash (alarm-based watchdog, `START_STICKY`), and after a reboot or app update. |
| **Optional password** | HTTP and RTSP Basic authentication (set in the app). |

Controls the camera does not support are hidden automatically. Frame rates are limited to what the sensor can deliver at the selected resolution.

## Getting the APK

CI builds a debug APK on every push: GitHub -> *Actions* -> *Build APK* -> artifact `AndroidCamStream-debug`. Install it on the phone (allow "unknown sources").

Local build (JDK 17 + Android SDK):

```
./gradlew assembleDebug        # app/build/outputs/apk/debug/
./gradlew testDebugUnitTest
```

## First-time setup on each phone

1. Open the app, tap **Start streaming**, grant camera, microphone and notification permissions.
2. Tap **Disable battery optimization** (some vendors also have their own "autostart" / "protected apps" list - allow the app there).
3. Optionally set a password and ports under *Server*, and an overlay text.
4. Open the shown URL in a browser or VLC (*Media > Open Network Stream*).

For phones that must come back **without anyone touching them after a reboot**: remove the screen lock (PIN/pattern). Settings are kept in device-protected storage and the receivers are direct-boot aware, but camera/microphone access before the first unlock depends on the phone's firmware; without a lock screen it is not an issue.

## Notes on performance

* Frames are converted once, then JPEG compression and the H.264 hardware encoder run on separate threads; slow consumers drop frames instead of adding lag.
* JPEG and H.264 work is only done while somebody is watching that stream.
* Defaults: 1280x720 @ 30 fps, H.264 at 5 Mbit/s (CBR, 1 s key-frame interval), JPEG quality 80, AAC-LC 128 kbit/s. Raise the bitrate in the web UI for more quality; lower the resolution/fps if the phone gets hot or drops frames (see `droppedJpeg` / `droppedVideo` in `/api/status`).
* Changing camera, resolution, fps, rotation or audio restarts the capture (about a second); connected RTSP clients have to reconnect. Everything else (zoom, focus, overlay, bitrate, ...) applies live.
* Rotation is applied in software (0/90/180/270). The raw sensor image is landscape, so use 90 or 270 if the phone stands upright.

## HTTP API

```
GET  /api/capabilities   detected cameras, sizes, fps, modes + current settings
GET  /api/settings       current settings
POST /api/settings       JSON (partial) settings, Content-Type: application/json
GET  /api/status         fps, resolution, viewer counts, errors
```

## Limitations

* The server is plain HTTP/RTSP without TLS - keep it on a trusted LAN.
* Newer Android versions (12+) restrict starting camera services from the background, so auto-start after a crash/reboot is most reliable on the targeted Android 9-11 phones.
* Resolutions that the phone's H.264 encoder does not support are marked "(no H.264)" in the web UI; MJPEG still works there.
