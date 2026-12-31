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
| **Name** | A title (shown in the web UI header and browser tab, and as the RTSP stream name) so several cameras are easy to tell apart. |
| **HTTPS** | Optional HTTPS with a Let's Encrypt certificate that the app requests itself via the DNS challenge, using the All-Inkl KAS API (see below). "HTTPS only" can switch plain HTTP off. |
| **Timelapse** | Start/stop independent of the stream; own interval, images and/or MP4, own overlays (custom text and date/time, each with position, font, color, size). Sessions are listed, downloaded (MP4, ZIP of images), renamed and deleted in the web UI, with free-space info. |
| **Motion detection** | Optional, **per camera**: SMS, URL call (GET/POST), saved video clip (with seconds before the motion) and/or a short timelapse. SMS and URL calls are limited to N per M minutes. A text log can be read and cleared in the web UI. A second camera can watch in the background (if the phone can run both cameras at once). |
| **Overlay API** | `GET /api/overlay?text=Hello` sets the overlay text of the stream and the timelapse (or `stream=` / `timelapse=` separately). |
| **Battery** | Battery level and a charging icon in the web UI. |
| **Web server independent of the stream** | The web interface (HTTP/HTTPS, API, timelapse and clip downloads, settings) always runs while the service runs. Video/audio streaming can be switched off in the web UI or the app to save battery. The camera, microphone and encoders are then released completely, unless a running timelapse or motion detection needs the camera (a timelapse alone needs neither microphone nor encoder). |
| **Always on** | Foreground service with CPU + Wi-Fi wake locks: keeps streaming in the background and on the lock screen. |
| **Self-healing** | Camera is re-opened after disconnects/errors/stalls; the service is restarted after a crash (alarm-based watchdog, `START_STICKY`), and after a reboot or app update. |
| **Optional password** | HTTP and RTSP Basic authentication (set in the app). |

Controls the camera does not support are hidden automatically. Frame rates are limited to what the sensor can deliver at the selected resolution.

## Getting the APK

CI builds a debug APK on every push: GitHub -> *Actions* -> *Build APK* -> artifact `AndroidCamStream-debug`. Install it on the phone (allow "unknown sources").

Every build is signed with the same key (`app/camstream.keystore`, public on purpose: this is a personal sideloaded app), so a new APK installs over the previous one and keeps your settings. If Android says "app not installed", the installed version was signed with a different key (builds before this change used a random one per build): uninstall it once, then install.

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

## HTTPS with Let's Encrypt (All-Inkl KAS)

Android does not let normal apps listen on ports below 1024, so HTTP stays on 8080 and HTTPS uses 8443 (both configurable).

1. Create a DNS name for the phone (e.g. `cam1.example.com`) in your All-Inkl account and point it at the phone's **LAN** address. The phone does not have to be reachable from the internet.
2. Enter the domain, your KAS login and password (the account needs KAS API access and DNS permissions) and optionally an e-mail address, either in the app (*HTTPS* section) or in the web interface (*HTTPS* card) -> **Save**, then **Request / renew certificate**. It takes about two minutes (the DNS wait is adjustable). Try *staging* first to avoid Let's Encrypt rate limits.
3. Open `https://cam1.example.com:8443/`.

How it works: the app contains a small ACME client (certbot itself is Python and cannot run on Android) and a Java port of the KAS client from [mobilandi/certbot-dns-kas](https://github.com/mobilandi/certbot-dns-kas) (MIT, (c) 2025 Andreas Biesel). It creates and removes the `_acme-challenge` TXT record through the KAS API. Certificates are renewed automatically 30 days before they expire.

**The KAS password**
* It is stored **encrypted** with a non-exportable key in the Android Keystore (AES-GCM, hardware-backed on most phones), never in clear text. It cannot be read from a backup, a copied settings file or `adb pull`, and it is never shown again or sent back to the web interface (only "saved" is).
* In the web interface the password can only be entered once a **web password** is set in the app, because it travels to the phone. The page warns when it is loaded over plain HTTP: for the first setup prefer the app, afterwards open the page over HTTPS.
* *Delete the KAS password after the certificate was issued* removes it after the first successful request. Nothing sensitive is then left on the phone, but renewals (every ~60 days) need the password again; the web interface and the app point this out when a renewal is due. *Forget KAS password* removes it at any time.
* Limits: someone with root access to a running phone can still use the app's key. Use a dedicated KAS login if you can, and note that KAS accounts with two-factor authentication cannot be used for unattended requests. After a reboot the Keystore may not be usable until the phone is unlocked once; renewals simply wait until it is.

**HTTPS only** turns the plain HTTP server off while a usable certificate is installed and the HTTPS server is running. If the certificate is missing, expired or HTTPS fails to start, plain HTTP comes back automatically so you cannot lock yourself out.

## Motion detection

Settings are per camera (web UI: *Motion detection*, app: *Motion detection*). Detection compares the picture with a slowly adapting background (5 times a second), ignores sudden lighting changes and objects that just stay put, and needs two detections in a row.

* **SMS**: needs the SMS permission (the app asks when you press *Send test SMS*) and a SIM card.
* **URL**: GET or POST (JSON). Placeholders `{title} {camera} {time} {date} {datetime} {timestamp} {percent}`.
* **Limits**: SMS and URL calls each have "max N per M minutes" (0 = unlimited), on top of the pause between events.
* **Clips**: remuxed from the H.264/AAC streams the phone already encodes, including N seconds *before* the motion; they can extend while motion continues; the newest N clips are kept.
* **Timelapse after motion**: interval and duration; saved like normal timelapses (sessions starting with `motion_`).
* **Log**: every event, SMS, URL call and clip is written to a text log that can be viewed and cleared in the web UI.

### Second camera

*Second camera (motion only)* runs the other camera in the background next to the streamed one, with its own motion settings, clips and timelapses (no stream). Whether a phone can open both cameras at the same time depends on its hardware: Android 11+ reports it, but on Android 9 the app can only try. If the phone refuses (many do), the second camera is switched off and the reason is shown; *Try again* repeats the attempt. While it is probing, the main stream may glitch for a few seconds.

Clips and timelapses are stored in the app's folder on the phone (`Android/data/com.digitalzombie.camstream/files/`), where they can also be copied over USB.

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
GET  /api/status         fps, resolution, viewer counts, battery, errors
GET  /api/overlay?text=  set the overlay text (stream + timelapse); also stream=, timelapse=
GET/POST /api/timelapse  timelapse status, settings, sessions (start | stop | config | delete | rename)
GET/POST /api/motion     motion status, per-camera settings, clips (config | secondary | simulate | testsms | testurl | delete | clearlog)
GET  /api/motion/log     the motion log as plain text
GET/POST /api/https      HTTPS / certificate settings and status (config | request | forgetpassword); the KAS password is write-only
```

## Limitations

* RTSP has no TLS. HTTPS is optional (see above); the overlay API is a plain GET so it can be called from a browser - set a password if others can reach the phone.
* A timelapse MP4 is only playable once the timelapse has been stopped (until then it is a `.part` file; the JPEGs are always safe). The same goes for motion clips, which are short.
* Newer Android versions (12+) restrict starting camera services from the background, so auto-start after a crash/reboot is most reliable on the targeted Android 9-11 phones.
* Resolutions that the phone's H.264 encoder does not support are marked "(no H.264)" in the web UI; MJPEG still works there.
