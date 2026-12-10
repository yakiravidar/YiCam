# YiCam

**A free, cloud-free app for the Yi Home 1080p camera, plus Wi-Fi remote control for a Canon PowerShot SX60 HS. It runs on a Windows PC, an Android phone and an Android / Google TV.**

> אפליקציה חינמית בלי ענן ובלי מנוי למצלמת Yi Home 1080p, עם שליטה אלחוטית במצלמת Canon PowerShot SX60 HS. עובדת במחשב, בטלפון ובטלוויזיה.

The stock Yi Home app depends on Yi's cloud and a subscription. YiCam replaces it.

- The camera runs the open [yi-hack-MStar](https://github.com/roleoroleo/yi-hack-MStar) firmware, which exposes RTSP and a local web API.
- YiCam talks to the camera directly on your home network. Away from home, it works through [Tailscale](https://tailscale.com).

---

## Features

### PC app (`yicam.py` + `web/`)

A small Python server with a web UI. It opens as its own app window and also works in a phone browser.

- **Live view**
  - Full-resolution snapshot and "record one minute".
  - Privacy mode, fullscreen and recent events.
- **Recording**
  - Modes: on motion, 24/7, or off.
  - Retention by days and by size.
- **Motion detection**
  - Adjustable sensitivity and minimum area.
  - Zones to ignore.
- **History**
  - 24-hour timeline with zoom, and an event list with thumbnails and motion boxes.
  - Player with ±30 s skip and speeds from x1 to x8.
  - Export clips as MP4.
- **SD card browser**: the clips the camera saves on its own card.
- **Camera settings**
  - IR night vision, LED, rotation, motion sensitivity, baby-crying detection.
  - On/off, reboot and time zone.
- **Notifications**: push to your phone through [ntfy](https://ntfy.sh).
- **Finds the camera by itself**
  - If the router gives the camera a new address, YiCam scans the local network.
  - It recognises the camera by its MAC address, without sending credentials to other devices.
- **Cast stream**: an on-demand HLS copy of the live stream, so the phone app can cast to a TV.

### Android app (`android/`) – one APK for phone and TV

- **Live view**
  - Full-screen live RTSP (ExoPlayer, TCP).
  - Works upright or sideways on the phone, and with the remote on the TV.
- **Cast button**
  - Sends the live stream to any Chromecast / Google TV, like YouTube's button.
  - Uses Google's Default Media Receiver. The PC app supplies the HLS stream.
- **Basic controls**
  - Snapshot to the gallery and sound on/off.
  - The camera's own recordings, listed by hour.
- **Camera settings** from the app.
- **Finds the camera by itself** after an address change, the same way as the PC app.

### Canon PowerShot SX60 HS over Wi-Fi

YiCam pretends to be Canon's phone app (UPnP/SSDP, then PTP/IP), so it works with no cable and no hack on the camera. Each device appears in the camera under its own name: *YiCam* (phone), *YiCam-PC* or *YiCam-TV*.

- Live view and remote shutter.
- Self-timer (2 s / 10 s), flash and interval shooting.
- **Smooth "cinematic" zoom**: hold a key to move a target marker; on release, the lens makes one continuous move.
- Battery level and shots left.
- **Gallery** of the camera's card: thumbnails, full-screen viewer, and download of photos and videos.

> **Limits of the camera's Wi-Fi mode:** Canon does not allow aperture, shutter speed, ISO, shooting mode, separate focus or movie recording over Wi-Fi. The camera rejects these requests. The protocol notes are in [`canon/NOTES.md`](canon/NOTES.md).

---

## Setup

### 1. The Yi camera

1. Install [yi-hack-MStar](https://github.com/roleoroleo/yi-hack-MStar) by following its instructions.
   - The camera in this project is the 9FUS model with firmware 4.5.0, which uses the `y203c` build.
2. In the yi-hack web page, enable RTSP and set a user name and password.
3. Recommended: give the camera a fixed IP address.
   - In yi-hack, set `STATIC_IP`, `STATIC_MASK` and `STATIC_GW`.
   - Choose an address outside your router's DHCP range.

### 2. PC app (Windows)

You need Python 3.10 or newer and ffmpeg.

```powershell
pip install opencv-python numpy
copy config.example.json config.json   # then fill in the camera address, user and password
python yicam.py                        # then open http://localhost:8770
```

- To start it hidden and open it as an app window, use `YiCam.vbs`.
  - Optional: put the full path of `python.exe` in `python.txt` next to it.
- To stop it, use `Stop YiCam.bat`.
- `config.json` holds your password, so it is git-ignored. Never commit it.

### 3. Android app

Build with Android Studio, or with Gradle from the command line:

```powershell
cd android
gradle assembleDebug        # output: app/build/outputs/apk/debug/app-debug.apk
```

On the first run, enter the camera's address, user and password. They are stored only inside the app.

### 4. Away from home (optional)

1. Install Tailscale on an always-on device at home (for example the Google TV).
2. On that device, advertise a subnet route to the camera only: `192.168.1.50/32`.
3. Approve the route in the Tailscale admin console.
4. Install Tailscale on the phone.

---

## Project layout

| Path | What it is |
|---|---|
| `yicam.py` | PC server: recording, motion detection, history, API, cast stream, camera auto-find |
| `web/` | PC / browser user interface |
| `canon_link.py` | Canon Wi-Fi pairing and PTP/IP client used by the PC app |
| `canon/` | Protocol notes and research tools for the Canon |
| `android/` | Android app for phone and TV (Java, Media3, Google Cast) |
| `config.example.json` | Example settings; copy it to `config.json` |

## Thanks

- [yi-hack-MStar](https://github.com/roleoroleo/yi-hack-MStar) by roleoroleo, which makes the Yi camera usable without the cloud.
- [ffmpeg](https://ffmpeg.org), [OpenCV](https://opencv.org) and [AndroidX Media3](https://developer.android.com/media/media3).

YiCam is an independent project. It is not affiliated with Yi, Kami or Canon. Licensed under the [MIT License](LICENSE).

<br>

<sub>Made by Yakir Avidar</sub>
