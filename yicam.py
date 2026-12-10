#!/usr/bin/env python3
"""YiCam - a local, cloud-free NVR for a Yi camera running yi-hack-MStar.

Pulls the camera's RTSP stream with ffmpeg, records it to disk, runs its own
motion detection, and serves a web app (PC + phone) on http://<pc-ip>:8770.
Only Python's standard library plus numpy, opencv-python and ffmpeg are used.
"""
import base64
import hashlib
import hmac
import json
import logging
import os
import queue
import re
import secrets
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import canon_link

import cv2
import numpy as np

ROOT = os.path.dirname(os.path.abspath(__file__))
WEB_DIR = os.path.join(ROOT, "web")
CONFIG_PATH = os.path.join(ROOT, "config.json")
NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)

GRID_W, GRID_H = 16, 9  # motion-zone grid
BOOT_TIME = time.time()

DEFAULTS = {
    "port": 8770,
    "ui_password": "",
    "camera": {
        "name": "Yi Home 1080p",
        "host": "192.168.1.103",
        "user": "",
        "password": "",
        "high_path": "/ch0_0.h264",
        "low_path": "/ch0_1.h264",
        "live_stream": "high",
    },
    "test_source": False,
    "storage_dir": os.path.join(os.path.expanduser("~"), "YiCamData"),
    "record_mode": "motion",  # motion | continuous | off
    "segment_seconds": 60,
    "padding_seconds": 10,
    "max_storage_gb": 200,
    "retention_days": 30,
    "live_width": 1280,
    "live_fps": 8,
    "motion": {
        "enabled": True,
        "sensitivity": 60,
        "min_area": 0.6,
        "cooldown": 8,
        "ignore_cells": [],
    },
    "notify": {"ntfy_server": "https://ntfy.sh", "ntfy_topic": "", "min_interval": 60},
    "ffmpeg": "",
}

# yi-hack-MStar camera settings exposed in the UI (key -> allowed values)
CAMERA_SETTINGS = {
    "switch_on": ("yes", "no"),
    "save_video_on_motion": ("yes", "no"),
    "sensitivity": ("low", "medium", "high"),
    "baby_crying_detect": ("yes", "no"),
    "sound_detection": ("yes", "no"),
    "led": ("yes", "no"),
    "ir": ("yes", "no"),
    "rotate": ("yes", "no"),
}

# Camera clock time zones (POSIX TZ strings, as yi-hack stores them)
TIMEZONES = {
    "<-05>5": "Ecuador (UTC-5)",
    "IST-2IDT,M3.4.4/26,M10.5.0": "Israel",
    "UTC0": "UTC",
}

# Simulated camera for testing without hardware: a box crosses the frame for
# 6 seconds out of every 30.
TEST_FILTER = (
    "color=c=0x3a4450:s=1280x720:r=15,drawbox=x=0:y=600:w=1280:h=120:color=0x2a3038:t=fill[bg];"
    "color=c=0xe0a040:s=200x220:r=15[box];"
    "[bg][box]overlay=x='if(lt(mod(t,30),6),80+180*mod(t,30),-400)':y=380:shortest=1"
)

log = logging.getLogger("yicam")


# --------------------------------------------------------------------- config
def deep_merge(base, over):
    out = dict(base)
    for k, v in (over or {}).items():
        if isinstance(v, dict) and isinstance(base.get(k), dict):
            out[k] = deep_merge(base[k], v)
        else:
            out[k] = v
    return out


def load_config():
    data = {}
    if os.path.exists(CONFIG_PATH):
        with open(CONFIG_PATH, "r", encoding="utf-8-sig") as f:
            data = json.load(f)
    return deep_merge(DEFAULTS, data)


def save_config(cfg):
    tmp = CONFIG_PATH + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2, ensure_ascii=False)
    os.replace(tmp, CONFIG_PATH)


def find_ffmpeg(cfg, name="ffmpeg"):
    if cfg.get("ffmpeg"):
        p = cfg["ffmpeg"]
        return p if name == "ffmpeg" else os.path.join(os.path.dirname(p), name + os.path.splitext(p)[1])
    found = shutil.which(name)
    if not found:
        raise SystemExit(f"{name} not found - install it (winget install Gyan.FFmpeg) or set 'ffmpeg' in config.json")
    return found


# ------------------------------------------------------------------- database
class DB:
    def __init__(self, path):
        self.lock = threading.Lock()
        self.c = sqlite3.connect(path, check_same_thread=False)
        self.c.row_factory = sqlite3.Row
        self.c.executescript(
            """
            CREATE TABLE IF NOT EXISTS events(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                kind TEXT NOT NULL DEFAULT 'motion',
                start REAL NOT NULL, end REAL, peak REAL DEFAULT 0,
                bbox TEXT DEFAULT '');
            CREATE INDEX IF NOT EXISTS ev_start ON events(start);
            CREATE TABLE IF NOT EXISTS segments(
                file TEXT PRIMARY KEY, start REAL NOT NULL, end REAL NOT NULL,
                size INTEGER NOT NULL, keep INTEGER NOT NULL DEFAULT 0);
            CREATE INDEX IF NOT EXISTS seg_start ON segments(start);
            """
        )
        self.c.commit()

    def q(self, sql, args=()):
        with self.lock:
            return [dict(r) for r in self.c.execute(sql, args).fetchall()]

    def x(self, sql, args=()):
        with self.lock:
            cur = self.c.execute(sql, args)
            self.c.commit()
            return cur.lastrowid


# ------------------------------------------------------------- camera adapter
class Camera:
    """Thin wrapper around the yi-hack-MStar HTTP API."""

    def __init__(self, app):
        self.app = app

    @property
    def c(self):
        return self.app.cfg["camera"]

    def rtsp(self, which="high"):
        c = self.c
        auth = ""
        if c.get("user"):
            auth = urllib.parse.quote(c["user"], safe="") + ":" + urllib.parse.quote(c.get("password", ""), safe="") + "@"
        path = c["low_path"] if which == "low" else c["high_path"]
        return f"rtsp://{auth}{c['host']}{path}"

    def request(self, path, timeout=6):
        url = f"http://{self.c['host']}/{path.lstrip('/')}"
        req = urllib.request.Request(url)
        if self.c.get("user"):
            tok = base64.b64encode(f"{self.c['user']}:{self.c.get('password', '')}".encode()).decode()
            req.add_header("Authorization", "Basic " + tok)
        return urllib.request.urlopen(req, timeout=timeout)

    def get_bytes(self, path, timeout=6):
        with self.request(path, timeout) as r:
            return r.read()

    def get_json(self, path, timeout=6):
        raw = self.get_bytes(path, timeout).decode("utf-8", "replace")
        try:
            return json.loads(raw)
        except ValueError:
            return {"raw": raw}

    def status(self):
        return self.get_json("cgi-bin/status.json")

    def get_settings(self):
        data = self.get_json("cgi-bin/get_configs.sh?conf=camera")
        out = {}
        if isinstance(data, dict):
            low = {str(k).lower(): v for k, v in data.items()}
            for key in CAMERA_SETTINGS:
                if key in low:
                    out[key] = str(low[key]).lower()
        return {"values": out, "raw": data}

    def set_setting(self, key, value):
        if key not in CAMERA_SETTINGS or value not in CAMERA_SETTINGS[key]:
            raise ValueError("bad setting")
        return self.get_bytes(f"cgi-bin/camera_settings.sh?{key}={value}").decode("utf-8", "replace")

    def get_timezone(self):
        data = self.get_json("cgi-bin/get_configs.sh?conf=system")
        return data.get("TIMEZONE", "") if isinstance(data, dict) else ""

    def set_timezone(self, tz):
        if tz not in TIMEZONES:
            raise ValueError("unknown timezone")
        url = f"http://{self.c['host']}/cgi-bin/set_configs.sh?conf=system"
        req = urllib.request.Request(url, data=(json.dumps({"TIMEZONE": tz}) + "\n").encode(), method="POST")
        if self.c.get("user"):
            tok = base64.b64encode(f"{self.c['user']}:{self.c.get('password', '')}".encode()).decode()
            req.add_header("Authorization", "Basic " + tok)
        with urllib.request.urlopen(req, timeout=10) as r:
            out = r.read().decode("utf-8", "replace")
        self.reboot()  # the camera reads its time zone at boot
        return out

    def privacy(self, on):
        return self.get_bytes(f"cgi-bin/privacy.sh?value={'on' if on else 'off'}").decode("utf-8", "replace")

    def reboot(self):
        return self.get_bytes("cgi-bin/reboot.sh").decode("utf-8", "replace")

    def snapshot(self):
        return self.get_bytes("cgi-bin/snapshot.sh?res=high&watermark=no", timeout=10)

    # The camera's own SD-card motion clips. The JSON shape is not documented,
    # so names are pulled out by pattern rather than by field.
    def sd_dirs(self):
        raw = json.dumps(self.get_json("cgi-bin/eventsdir.sh"))
        return sorted(set(re.findall(r"\d{4}Y\d{2}M\d{2}D\d{2}H", raw)), reverse=True)

    def sd_files(self, dirname):
        if not re.fullmatch(r"\d{4}Y\d{2}M\d{2}D\d{2}H", dirname):
            raise ValueError("bad dir")
        raw = json.dumps(self.get_json(f"cgi-bin/eventsfile.sh?dirname={dirname}"))
        names = sorted(set(re.findall(r"\d{2}M\d{2}S\d{2}\.mp4", raw)))
        return [{"name": n, "path": f"record/{dirname}/{n}"} for n in names]


# --------------------------------------------------------------- ffmpeg base
class FFWorker(threading.Thread):
    """Runs one ffmpeg process and restarts it with backoff when it exits."""

    def __init__(self, app, name):
        super().__init__(daemon=True, name=name)
        self.app = app
        self.stop_evt = threading.Event()
        self.wake = threading.Event()
        self.proc = None
        self.state = "starting"
        self.last_error = ""
        self.started_at = 0

    def build(self):
        raise NotImplementedError

    def consume(self):
        while self.proc.poll() is None and not self.stop_evt.is_set():
            time.sleep(0.5)

    def input_args(self, which):
        if self.app.cfg.get("test_source"):
            return ["-re", "-f", "lavfi", "-i", TEST_FILTER]
        return ["-rtsp_transport", "tcp", "-timeout", "10000000", "-fflags", "+genpts", "-i", self.app.camera.rtsp(which)]

    def _drain_stderr(self, proc):
        lines = []
        for line in iter(proc.stderr.readline, b""):
            text = line.decode("utf-8", "replace").strip()
            if text:
                lines.append(text)
                self.last_error = text
                log.debug("[%s] %s", self.name, text)
        return lines

    def run(self):
        backoff = 2
        while not self.stop_evt.is_set():
            cmd = self.build()
            if not cmd:
                self.state = "off"
                self.stop_evt.wait(2)
                continue
            self.state = "connecting"
            self.started_at = time.time()
            try:
                self.proc = subprocess.Popen(
                    cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    creationflags=NO_WINDOW, bufsize=0)
            except OSError as e:
                self.last_error = str(e)
                self.state = "error"
                self.stop_evt.wait(10)
                continue
            threading.Thread(target=self._drain_stderr, args=(self.proc,), daemon=True).start()
            try:
                self.consume()
            except Exception:  # keep the supervisor alive whatever happens
                log.exception("%s crashed", self.name)
            self._terminate()
            ran = time.time() - self.started_at
            self.state = "retrying"
            if not self.stop_evt.is_set():
                log.warning("%s exited after %.0fs: %s", self.name, ran, self.last_error)
            backoff = 2 if ran > 60 else min(backoff * 2, 60)
            if self.wake.wait(backoff):
                self.wake.clear()
                backoff = 2
        self.state = "stopped"

    def kick(self):
        """Retry now (e.g. the camera got a new address)."""
        self.wake.set()
        self._terminate()

    def _terminate(self):
        p = self.proc
        if not p or p.poll() is not None:
            return
        try:
            p.stdin.write(b"q")  # graceful: lets ffmpeg finish the mp4
            p.stdin.flush()
            p.wait(8)
        except Exception:
            pass
        if p.poll() is None:
            p.kill()
            p.wait(5)

    def stop(self):
        self.stop_evt.set()
        self.wake.set()
        self._terminate()


class Recorder(FFWorker):
    def __init__(self, app):
        super().__init__(app, "recorder")

    def build(self):
        cfg = self.app.cfg
        if cfg["record_mode"] == "off":
            return None
        os.makedirs(self.app.rec_dir, exist_ok=True)
        vcodec = ["-c:v", "libx264", "-preset", "veryfast", "-g", "30"] if cfg.get("test_source") else ["-c:v", "copy"]
        return [self.app.ffmpeg, "-hide_banner", "-loglevel", "error", *self.input_args("high"),
                "-map", "0:v:0", "-map", "0:a?", *vcodec, "-c:a", "aac", "-b:a", "64k",
                "-f", "segment", "-segment_time", str(int(cfg["segment_seconds"])), "-segment_atclocktime", "1",
                "-reset_timestamps", "1", "-strftime", "1", "-segment_format", "mp4",
                "-segment_format_options", "movflags=+faststart",
                os.path.join(self.app.rec_dir, "%Y%m%d-%H%M%S.mp4")]

    def consume(self):
        # "recording" only once ffmpeg is actually writing a segment file
        while self.proc.poll() is None and not self.stop_evt.is_set():
            try:
                newest = max((e.stat().st_mtime for e in os.scandir(self.app.rec_dir) if e.name.endswith(".mp4")), default=0)
            except OSError:
                newest = 0
            if newest >= self.started_at and time.time() - newest < 15:
                if self.state != "recording":
                    self.last_error = ""
                self.state = "recording"
            time.sleep(1)


class LiveFeed(FFWorker):
    """Decodes the stream to MJPEG frames for the live view and motion detection."""

    def __init__(self, app):
        super().__init__(app, "live")

    def build(self):
        cfg = self.app.cfg
        w = int(cfg["live_width"])
        return [self.app.ffmpeg, "-hide_banner", "-loglevel", "error",
                *self.input_args(cfg["camera"].get("live_stream", "high")),
                "-an", "-vf", f"fps={int(cfg['live_fps'])},scale={w}:-2", "-q:v", "5", "-f", "mjpeg", "pipe:1"]

    def consume(self):
        buf = b""
        out = self.proc.stdout
        while not self.stop_evt.is_set():
            chunk = out.read(65536)
            if not chunk:
                return
            buf += chunk
            while True:
                s = buf.find(b"\xff\xd8")
                if s < 0:
                    buf = b""
                    break
                e = buf.find(b"\xff\xd9", s + 2)
                if e < 0:
                    buf = buf[s:]
                    break
                frame = buf[s:e + 2]
                buf = buf[e + 2:]
                if self.state != "live":
                    self.last_error = ""
                    self.state = "live"
                self.app.on_frame(frame)


# ------------------------------------------------------------ motion detector
class MotionDetector:
    def __init__(self, app):
        self.app = app
        self.bg = None
        self.hits = 0
        self.event_id = None
        self.event_start = 0
        self.last_motion = 0
        self.peak = 0
        self.peak_jpeg = None
        self.peak_box = None
        self.level = 0.0
        self._mask = None
        self._mask_key = None

    def mask(self, shape):
        cells = tuple(sorted(self.app.cfg["motion"].get("ignore_cells", [])))
        key = (shape, cells)
        if key != self._mask_key:
            h, w = shape
            m = np.ones((h, w), dtype=bool)
            for idx in cells:
                cx, cy = idx % GRID_W, idx // GRID_W
                x0, x1 = cx * w // GRID_W, (cx + 1) * w // GRID_W
                y0, y1 = cy * h // GRID_H, (cy + 1) * h // GRID_H
                m[y0:y1, x0:x1] = False
            self._mask, self._mask_key = m, key
        return self._mask

    def process(self, jpeg, ts):
        mc = self.app.cfg["motion"]
        small = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_REDUCED_GRAYSCALE_8)
        if small is None:
            return
        g = cv2.GaussianBlur(small, (5, 5), 0).astype(np.float32)
        if self.bg is None or self.bg.shape != g.shape:
            self.bg = g.copy()
            return
        diff = cv2.absdiff(g, self.bg)
        cv2.accumulateWeighted(g, self.bg, 0.05)
        sens = max(1, min(100, float(mc.get("sensitivity", 60))))
        moving = (diff > (40 - 0.32 * sens)).astype(np.uint8)
        moving = cv2.morphologyEx(moving, cv2.MORPH_OPEN, np.ones((3, 3), np.uint8))
        mask = self.mask(moving.shape)
        moving[~mask] = 0
        frac = 100.0 * moving.sum() / max(1, mask.sum())
        self.level = frac
        if frac > 50:  # whole picture changed: IR switch / lights - not motion
            self.bg = g.copy()
            self.hits = 0
            return
        triggered = mc.get("enabled", True) and frac >= float(mc.get("min_area", 0.6))
        self.hits = self.hits + 1 if triggered else 0
        if triggered:
            x, y, w, h = cv2.boundingRect(moving)
            box = [x / moving.shape[1], y / moving.shape[0], w / moving.shape[1], h / moving.shape[0]]
        if self.event_id is None:
            if self.hits >= 2:
                self.event_start = ts - 0.5
                self.last_motion = ts
                self.peak, self.peak_jpeg, self.peak_box = frac, jpeg, box
                self.event_id = self.app.event_started(self.event_start, jpeg, box)
            return
        if triggered:
            self.last_motion = ts
            if frac > self.peak:
                self.peak, self.peak_jpeg, self.peak_box = frac, jpeg, box
        too_long = ts - self.event_start > 600
        if ts - self.last_motion > float(mc.get("cooldown", 8)) or too_long:
            self.app.event_ended(self.event_id, self.last_motion, self.peak, self.peak_jpeg, self.peak_box)
            self.event_id = None
            self.hits = 0

    def flush(self):
        if self.event_id is not None:
            self.app.event_ended(self.event_id, self.last_motion, self.peak, self.peak_jpeg, self.peak_box)
            self.event_id = None



# ------------------------------------------------------------- cast (HLS)
def cast_key(camera_password):
    """Shared secret for /cast/ URLs. The phone derives the same key from the camera password,
    so a Chromecast / Google TV can fetch the stream without the PC login."""
    return hashlib.pbkdf2_hmac("sha256", camera_password.encode(), b"yicam-cast", 20000).hex()[:32]


class HlsCast:
    """On-demand HLS copy of the camera stream for Google Cast receivers. Stops when nobody watches."""

    def __init__(self, app):
        self.app = app
        self.dir = os.path.join(app.storage, "hls")
        self.proc = None
        self.last = 0
        self.lock = threading.Lock()
        threading.Thread(target=self._reaper, daemon=True, name="hls-reaper").start()

    def touch(self):
        self.last = time.time()
        with self.lock:
            if self.proc and self.proc.poll() is None:
                return
            os.makedirs(self.dir, exist_ok=True)
            for f in os.listdir(self.dir):
                try:
                    os.remove(os.path.join(self.dir, f))
                except OSError:
                    pass
            cmd = [self.app.ffmpeg, "-hide_banner", "-loglevel", "error",
                   "-rtsp_transport", "tcp", "-timeout", "10000000", "-i", self.app.camera.rtsp("high"),
                   "-map", "0:v", "-map", "0:a?", "-c", "copy",
                   "-f", "hls", "-hls_time", "2", "-hls_list_size", "6",
                   "-hls_flags", "delete_segments+independent_segments+omit_endlist",
                   "-hls_segment_filename", os.path.join(self.dir, "seg%05d.ts"),
                   os.path.join(self.dir, "live.m3u8")]
            self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                                         stderr=subprocess.DEVNULL, creationflags=NO_WINDOW)
            log.info("cast: HLS started")

    def stop(self):
        with self.lock:
            p, self.proc = self.proc, None
        if p and p.poll() is None:
            try:
                p.stdin.write(b"q")
                p.stdin.flush()
                p.wait(5)
            except Exception:
                p.kill()
            log.info("cast: HLS stopped")

    def _reaper(self):
        while True:
            time.sleep(10)
            if self.proc and time.time() - self.last > 60:
                self.stop()

    def playlist(self, wait=20):
        """The playlist once it has at least two segments (receivers stall on a one-segment list)."""
        self.touch()
        path = os.path.join(self.dir, "live.m3u8")
        end = time.time() + wait
        while time.time() < end:
            try:
                with open(path, "rb") as f:
                    data = f.read()
                if data.count(b"#EXTINF") >= 2:
                    return data
            except OSError:
                pass
            time.sleep(0.3)
        return None

# ------------------------------------------------------------------ the app
class App:
    def __init__(self):
        self.cfg = load_config()
        self.ffmpeg = find_ffmpeg(self.cfg)
        self.ffprobe = find_ffmpeg(self.cfg, "ffprobe")
        self.storage = os.path.abspath(self.cfg["storage_dir"])
        self.rec_dir = os.path.join(self.storage, "recordings")
        self.thumb_dir = os.path.join(self.storage, "thumbs")
        os.makedirs(self.rec_dir, exist_ok=True)
        os.makedirs(self.thumb_dir, exist_ok=True)
        self.db = DB(os.path.join(self.storage, "yicam.db"))
        self.camera = Camera(self)
        self.secret = self._secret()
        self.frame = None
        self.frame_ts = 0
        self.frame_cond = threading.Condition()
        self.motion = MotionDetector(self)
        self.subs = set()
        self.subs_lock = threading.Lock()
        self.last_notify = 0
        self.restart_needed = False
        self.workers = []
        self.start_workers()
        threading.Thread(target=self.housekeeping, daemon=True, name="housekeeping").start()
        self.canon = canon_link.CanonLink(os.path.join(os.path.expanduser("~"), "Pictures", "Canon"),
                                          self._canon_uuid(), lan_hint=self.cfg["camera"]["host"],
                                          name="YiCam-PC")
        if self.cfg.get("canon_autoconnect", True):
            threading.Thread(target=self._canon_keepalive, daemon=True, name="canon-keepalive").start()
        self.cast = HlsCast(self)
        threading.Thread(target=self._camera_watch, daemon=True, name="camera-watch").start()

    # ---- find the Yi camera again when the router hands it a new address
    @staticmethod
    def _tcp_ok(host, port, timeout=2.0):
        try:
            with socket.create_connection((host, port), timeout):
                return True
        except OSError:
            return False

    def _learn_camera_id(self):
        """Remember the camera's MAC (from its own status page) so a scan can recognise it."""
        c = self.cfg["camera"]
        if c.get("mac") or self.cfg.get("test_source"):
            return
        try:
            st = self.camera.get_json("cgi-bin/status.json")
            mac = (st.get("mac_addr") or "").lower()
            if mac:
                c["mac"] = mac
                save_config(self.cfg)
                log.info("camera MAC learned: %s", mac)
        except Exception:
            pass

    def _scan_for_camera(self):
        """Find the camera on the /24. Known MAC: match it in the ARP table (no credentials sent).
        Unknown MAC (first run): fingerprint without credentials, then confirm with our login."""
        c = self.cfg["camera"]
        mac = (c.get("mac") or "").lower().replace(":", "-")
        base = c["host"].rsplit(".", 1)[0]
        import concurrent.futures as cf
        with cf.ThreadPoolExecutor(64) as ex:
            hits = [ip for ip, ok in ex.map(lambda i: (f"{base}.{i}", self._tcp_ok(f"{base}.{i}", 554, 0.5)),
                                              range(1, 255)) if ok]
        if mac:
            try:
                out = subprocess.run(["arp", "-a"], capture_output=True, text=True, timeout=10,
                                     creationflags=NO_WINDOW).stdout
            except Exception:
                out = ""
            for line in out.splitlines():
                parts = line.split()
                if len(parts) >= 2 and parts[1].lower() == mac and parts[0].startswith(base + "."):
                    return parts[0]
            return None
        for ip in hits:
            try:
                urllib.request.urlopen(f"http://{ip}/", timeout=3)
                continue  # no login page -> not a yi-hack camera
            except urllib.error.HTTPError as e:
                if e.code != 401 or "Web Server Authentication" not in (e.headers.get("WWW-Authenticate") or ""):
                    continue
            except Exception:
                continue
            try:
                req = urllib.request.Request(f"http://{ip}/cgi-bin/status.json")
                tok = base64.b64encode(f"{c['user']}:{c.get('password', '')}".encode()).decode()
                req.add_header("Authorization", "Basic " + tok)
                st = json.loads(urllib.request.urlopen(req, timeout=5).read().decode("utf-8", "replace"))
                if st.get("hostname") == "yi-hack" and st.get("mac_addr"):
                    c["mac"] = st["mac_addr"].lower()
                    return ip
            except Exception:
                continue
        return None

    def _camera_watch(self):
        time.sleep(15)
        last_scan = 0
        while not getattr(self, "stopping", False):
            try:
                c = self.cfg["camera"]
                if not self.cfg.get("test_source"):
                    if self._tcp_ok(c["host"], 554):
                        self._learn_camera_id()
                    elif time.time() - last_scan > 60:
                        last_scan = time.time()
                        ip = self._scan_for_camera()
                        if ip and ip != c["host"]:
                            log.warning("camera moved %s -> %s", c["host"], ip)
                            c["host"] = ip
                            save_config(self.cfg)
                            for w in self.workers:  # rebuild the ffmpeg command now, not after the backoff
                                w.kick()
                        elif not ip:
                            log.info("camera not found on the network")
            except Exception:
                log.exception("camera watch")
            time.sleep(20)

    def _canon_keepalive(self):
        """Always be ready for the Canon: its phone button (or the Wi-Fi menu) then connects straight to YiCam-PC."""
        time.sleep(3)
        while not getattr(self, "stopping", False):
            if self.cfg.get("canon_autoconnect", True) and not self.canon.running:
                self.canon.start(self.cfg.get("canon_ip"))
            time.sleep(8)

    def _canon_uuid(self):
        p = os.path.join(self.storage, ".canon_uuid")
        if not os.path.exists(p):
            import uuid as _uuid
            with open(p, "w") as f:
                f.write(str(_uuid.uuid4()).upper())
        with open(p) as f:
            return f.read().strip()

    def _secret(self):
        p = os.path.join(self.storage, ".secret")
        if not os.path.exists(p):
            with open(p, "w") as f:
                f.write(secrets.token_hex(32))
        with open(p) as f:
            return f.read().strip().encode()

    # ---- workers
    def start_workers(self):
        self.workers = [LiveFeed(self), Recorder(self)]
        for w in self.workers:
            w.start()

    def restart_workers(self):
        old = self.workers
        for w in old:
            w.stop()
        self.motion.flush()
        self.motion.bg = None
        self.start_workers()

    def stop(self):
        self.stopping = True
        if getattr(self, 'cast', None):
            self.cast.stop()
        if self.canon.running:                     # hand the Canon back (otherwise it stays locked in remote mode)
            self.canon.stop()
            if self.canon.thread:
                self.canon.thread.join(timeout=10)
        for w in self.workers:
            w.stop()
        self.motion.flush()

    # ---- frames & events
    def on_frame(self, jpeg):
        ts = time.time()
        with self.frame_cond:
            self.frame, self.frame_ts = jpeg, ts
            self.frame_cond.notify_all()
        try:
            self.motion.process(jpeg, ts)
        except Exception:
            log.exception("motion")

    def online(self):
        return time.time() - self.frame_ts < 6

    def broadcast(self, msg):
        data = json.dumps(msg)
        with self.subs_lock:
            for q in list(self.subs):
                try:
                    q.put_nowait(data)
                except queue.Full:
                    pass

    def save_thumb(self, event_id, jpeg, box):
        img = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_COLOR)
        if img is None:
            return
        if box:
            h, w = img.shape[:2]
            x, y, bw, bh = box
            cv2.rectangle(img, (int(x * w), int(y * h)), (int((x + bw) * w), int((y + bh) * h)), (60, 60, 255), 3)
        th = cv2.resize(img, (480, int(480 * img.shape[0] / img.shape[1])))
        cv2.imwrite(os.path.join(self.thumb_dir, f"{event_id}.jpg"), th, [cv2.IMWRITE_JPEG_QUALITY, 80])

    def event_started(self, start, jpeg, box):
        eid = self.db.x("INSERT INTO events(kind,start,end,peak,bbox) VALUES('motion',?,NULL,0,?)", (start, json.dumps(box)))
        self.save_thumb(eid, jpeg, box)
        log.info("motion started (event %s)", eid)
        self.broadcast({"type": "motion_start", "id": eid, "start": start})
        self.notify(eid, start, jpeg)
        return eid

    def event_ended(self, eid, end, peak, jpeg, box):
        self.db.x("UPDATE events SET end=?, peak=?, bbox=? WHERE id=?", (end, peak, json.dumps(box), eid))
        if jpeg:
            self.save_thumb(eid, jpeg, box)
        self.broadcast({"type": "motion_end", "id": eid, "end": end})

    def notify(self, eid, start, jpeg):
        n = self.cfg["notify"]
        if not n.get("ntfy_topic") or time.time() - self.last_notify < float(n.get("min_interval", 60)):
            return
        self.last_notify = time.time()

        def send():
            try:
                url = n["ntfy_server"].rstrip("/") + "/" + urllib.parse.quote(n["ntfy_topic"])
                req = urllib.request.Request(url, data=jpeg, method="PUT")
                req.add_header("Filename", "motion.jpg")
                req.add_header("Title", self.cfg["camera"]["name"])
                req.add_header("Message", "Motion detected " + time.strftime("%H:%M:%S", time.localtime(start)))
                req.add_header("Tags", "rotating_light")
                urllib.request.urlopen(req, timeout=15).read()
            except Exception as e:
                log.warning("ntfy failed: %s", e)

        threading.Thread(target=send, daemon=True).start()

    # ---- recordings
    def probe_duration(self, path):
        try:
            out = subprocess.run([self.ffprobe, "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", path],
                                 capture_output=True, timeout=20, creationflags=NO_WINDOW)
            return float(out.stdout.decode().strip())
        except Exception:
            return None

    def delete_segment(self, name):
        try:
            os.remove(os.path.join(self.rec_dir, name))
        except FileNotFoundError:
            pass
        self.db.x("DELETE FROM segments WHERE file=?", (name,))

    def housekeeping(self):
        while True:
            try:
                self.index_segments()
                self.apply_retention()
            except Exception:
                log.exception("housekeeping")
            time.sleep(10)

    def index_segments(self):
        files = sorted(f for f in os.listdir(self.rec_dir) if re.fullmatch(r"\d{8}-\d{6}\.mp4", f))
        known = {r["file"] for r in self.db.q("SELECT file FROM segments")}
        rec = self.workers[1] if len(self.workers) > 1 else None
        recording = rec is not None and rec.state == "recording"
        now = time.time()
        for i, f in enumerate(files):
            if f in known:
                continue
            path = os.path.join(self.rec_dir, f)
            if recording and i == len(files) - 1:
                continue  # still being written
            if now - os.path.getmtime(path) < 3:
                continue
            start = time.mktime(time.strptime(f[:15], "%Y%m%d-%H%M%S"))
            dur = self.probe_duration(path)
            if dur is None or dur <= 0:
                if now - os.path.getmtime(path) > 120:
                    log.warning("removing unreadable segment %s", f)
                    os.remove(path)
                continue
            self.db.x("INSERT OR REPLACE INTO segments(file,start,end,size,keep) VALUES(?,?,?,?,0)",
                      (f, start, start + dur, os.path.getsize(path)))

    def apply_retention(self):
        cfg = self.cfg
        now = time.time()
        pad = float(cfg["padding_seconds"])
        if cfg["record_mode"] == "motion":
            for s in self.db.q("SELECT * FROM segments WHERE keep=0 AND end < ?", (now - pad - 15,)):
                hit = self.db.q("SELECT 1 FROM events WHERE start - ? < ? AND COALESCE(end, ?) + ? > ? LIMIT 1",
                                (pad, s["end"], now, pad, s["start"]))
                if hit:
                    self.db.x("UPDATE segments SET keep=1 WHERE file=?", (s["file"],))
                else:
                    self.delete_segment(s["file"])
        else:
            self.db.x("UPDATE segments SET keep=1 WHERE keep=0")
        cutoff = now - float(cfg["retention_days"]) * 86400
        for s in self.db.q("SELECT file FROM segments WHERE start < ?", (cutoff,)):
            self.delete_segment(s["file"])
        for e in self.db.q("SELECT id FROM events WHERE start < ?", (cutoff,)):
            self.delete_event(e["id"])
        limit = float(cfg["max_storage_gb"]) * 1024 ** 3
        total = self.db.q("SELECT COALESCE(SUM(size),0) AS t FROM segments")[0]["t"]
        if total > limit:
            for s in self.db.q("SELECT file, size FROM segments ORDER BY start"):
                self.delete_segment(s["file"])
                total -= s["size"]
                if total <= limit * 0.95:
                    break

    def delete_event(self, eid):
        self.db.x("DELETE FROM events WHERE id=?", (eid,))
        try:
            os.remove(os.path.join(self.thumb_dir, f"{int(eid)}.jpg"))
        except FileNotFoundError:
            pass

    def export_clip(self, start, end):
        segs = self.db.q("SELECT * FROM segments WHERE end > ? AND start < ? ORDER BY start", (start, end))
        if not segs:
            return None
        tmpdir = tempfile.mkdtemp(prefix="yicam_")
        lst = os.path.join(tmpdir, "list.txt")
        with open(lst, "w", encoding="utf-8") as f:
            for s in segs:
                p = os.path.join(self.rec_dir, s["file"]).replace("\\", "/").replace("'", "'\\''")
                f.write(f"file '{p}'\n")
        out = os.path.join(tmpdir, time.strftime("yicam_%Y%m%d_%H%M%S.mp4", time.localtime(start)))
        offset = max(0.0, start - segs[0]["start"])
        subprocess.run([self.ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "concat", "-safe", "0", "-i", lst,
                        "-ss", f"{offset:.2f}", "-t", f"{end - start:.2f}", "-c", "copy", "-movflags", "+faststart",
                        "-y", out], timeout=300, creationflags=NO_WINDOW)
        return out if os.path.exists(out) else None

    def storage_info(self):
        used = self.db.q("SELECT COALESCE(SUM(size),0) AS t, COUNT(*) AS n FROM segments")[0]
        try:
            du = shutil.disk_usage(self.storage)
            free = du.free
        except OSError:
            free = 0
        return {"used": used["t"], "segments": used["n"], "free": free, "dir": self.storage}

    def status(self):
        return {
            "name": self.cfg["camera"]["name"],
            "online": self.online(),
            "last_frame": self.frame_ts,
            "test_source": bool(self.cfg.get("test_source")),
            "workers": {w.name: {"state": w.state, "error": w.last_error[-200:]} for w in self.workers},
            "motion": {"active": self.motion.event_id is not None, "level": round(self.motion.level, 2)},
            "record_mode": self.cfg["record_mode"],
            "storage": self.storage_info(),
            "restart_needed": self.restart_needed,
            "boot": BOOT_TIME,
            "now": time.time(),
        }

    # ---- auth
    def token(self):
        pw = self.cfg.get("ui_password", "")
        return hmac.new(self.secret, pw.encode(), hashlib.sha256).hexdigest()


# ------------------------------------------------------------------ HTTP API
CLIENT_GONE = (BrokenPipeError, ConnectionResetError, ConnectionAbortedError)


class Handler(BaseHTTPRequestHandler):
    server_version = "YiCam/1.0"
    app: App = None

    def log_message(self, fmt, *args):
        log.debug("%s %s", self.address_string(), fmt % args)

    # ---- helpers
    def send_json(self, obj, code=200):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def send_bytes(self, data, ctype, code=200, extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def body_json(self):
        n = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(n) or b"{}") if n else {}

    def authed(self):
        pw = self.app.cfg.get("ui_password")
        if not pw:
            return True
        c = self.headers.get("Cookie", "")
        m = re.search(r"yicam=([0-9a-f]+)", c)
        return bool(m and hmac.compare_digest(m.group(1), self.app.token()))

    def send_file(self, path, ctype=None, download_name=None):
        size = os.path.getsize(path)
        ctype = ctype or {"mp4": "video/mp4", "jpg": "image/jpeg", "html": "text/html; charset=utf-8",
                          "js": "text/javascript; charset=utf-8", "css": "text/css; charset=utf-8",
                          "png": "image/png", "svg": "image/svg+xml",
                          "webmanifest": "application/manifest+json"}.get(path.rsplit(".", 1)[-1], "application/octet-stream")
        start, end = 0, size - 1
        rng = self.headers.get("Range")
        m = re.match(r"bytes=(\d*)-(\d*)", rng or "")
        if m and (m.group(1) or m.group(2)):
            if m.group(1):
                start = int(m.group(1))
                end = int(m.group(2)) if m.group(2) else size - 1
            else:
                start = max(0, size - int(m.group(2)))
            end = min(end, size - 1)
            if start > end:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.end_headers()
                return
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        else:
            self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1))
        if download_name:
            self.send_header("Content-Disposition", f'attachment; filename="{download_name}"')
        if ctype.startswith(("text/", "application/manifest")):
            self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        with open(path, "rb") as f:
            f.seek(start)
            left = end - start + 1
            while left > 0:
                chunk = f.read(min(262144, left))
                if not chunk:
                    break
                self.wfile.write(chunk)
                left -= len(chunk)

    # ---- dispatch
    def do_GET(self):
        self.dispatch("GET")

    def do_POST(self):
        self.dispatch("POST")

    def do_DELETE(self):
        self.dispatch("DELETE")

    def dispatch(self, method):
        u = urllib.parse.urlparse(self.path)
        path, qs = u.path, urllib.parse.parse_qs(u.query)
        q = {k: v[0] for k, v in qs.items()}
        try:
            if path == "/login":
                return self.login(method)
            if path.startswith("/cast/"):
                return self.cast(path)
            public = path in ("/manifest.webmanifest", "/icon-192.png", "/icon-512.png", "/app.css")
            if not public and not self.authed():
                if path.startswith("/api/") or path.startswith("/media/"):
                    return self.send_json({"error": "login required"}, 401)
                return self.send_file(os.path.join(WEB_DIR, "login.html"))
            route = getattr(self, "r_" + method.lower() + path.replace("/", "_").replace(".", "_").replace("-", "_"), None)
            if route:
                return route(q)
            if method == "GET" and path.startswith("/media/"):
                return self.media(path[7:], q)
            if method == "GET" and path.startswith("/thumb/"):
                return self.thumb(path[7:])
            if method == "GET":
                return self.static(path)
            self.send_json({"error": "not found"}, 404)
        except CLIENT_GONE:
            pass
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            try:
                self.send_json({"error": f"camera unreachable: {e}"}, 502)
            except CLIENT_GONE:
                pass
        except ValueError as e:
            self.send_json({"error": str(e)}, 400)
        except Exception as e:
            log.exception("request %s", self.path)
            try:
                self.send_json({"error": str(e)}, 500)
            except CLIENT_GONE:
                pass

    def cast(self, path):
        """/cast/<key>/ping | live.m3u8 | segNNNNN.ts -- for Chromecast / Google TV (no cookie there)."""
        parts = path.split("/")
        key = cast_key(self.app.cfg["camera"].get("password", ""))
        if len(parts) != 4 or not hmac.compare_digest(parts[2], key):
            return self.send_json({"error": "not found"}, 404)
        name = parts[3]
        cors = {"Access-Control-Allow-Origin": "*", "Cache-Control": "no-store"}
        if name == "ping":
            return self.send_bytes(b"yicam", "text/plain", extra=cors)
        if name == "live.m3u8":
            data = self.app.cast.playlist()
            if data is None:
                return self.send_json({"error": "camera stream not ready"}, 503)
            return self.send_bytes(data, "application/vnd.apple.mpegurl", extra=cors)
        if re.fullmatch(r"seg\d{5}\.ts", name):
            self.app.cast.last = time.time()
            p = os.path.join(self.app.cast.dir, name)
            try:
                with open(p, "rb") as f:
                    data = f.read()
            except OSError:
                return self.send_json({"error": "gone"}, 404)
            return self.send_bytes(data, "video/mp2t", extra=cors)
        return self.send_json({"error": "not found"}, 404)

    def login(self, method):
        if method == "POST":
            n = int(self.headers.get("Content-Length") or 0)
            form = urllib.parse.parse_qs(self.rfile.read(n).decode())
            pw = form.get("password", [""])[0]
            if hmac.compare_digest(pw, self.app.cfg.get("ui_password", "")):
                self.send_response(303)
                self.send_header("Set-Cookie", f"yicam={self.app.token()}; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax")
                self.send_header("Location", "/")
                self.end_headers()
                return
        self.send_file(os.path.join(WEB_DIR, "login.html"))

    def static(self, path):
        if path in ("/", ""):
            path = "/index.html"
        full = os.path.normpath(os.path.join(WEB_DIR, path.lstrip("/")))
        if not full.startswith(WEB_DIR) or not os.path.isfile(full):
            return self.send_json({"error": "not found"}, 404)
        self.send_file(full)

    def media(self, name, q):
        if not re.fullmatch(r"\d{8}-\d{6}\.mp4", name):
            return self.send_json({"error": "bad name"}, 400)
        full = os.path.join(self.app.rec_dir, name)
        if not os.path.isfile(full):
            return self.send_json({"error": "not found"}, 404)
        self.send_file(full, download_name=name if q.get("dl") else None)

    def thumb(self, name):
        m = re.fullmatch(r"(\d+)\.jpg", name)
        full = os.path.join(self.app.thumb_dir, name) if m else ""
        if not m or not os.path.isfile(full):
            return self.send_json({"error": "not found"}, 404)
        self.send_file(full)

    # ---- live
    # ---- Canon PowerShot (Wi-Fi remote control)
    def r_post_api_canon_start(self, q):
        self.app.canon.start(self.app.cfg.get("canon_ip"))
        self.send_json({"ok": True})

    def r_post_api_canon_stop(self, q):
        self.app.canon.stop()
        self.send_json({"ok": True})

    def r_get_api_canon_status(self, q):
        c = self.app.canon
        st = c.status()
        if st.get("stage") == "live" and getattr(c, "cam_ip", None) and self.app.cfg.get("canon_ip") != c.cam_ip:
            self.app.cfg["canon_ip"] = c.cam_ip
            save_config(self.app.cfg)
        self.send_json(st)

    def r_post_api_canon_shoot(self, q):
        self.app.canon.shoot()
        self.send_json({"ok": True})

    def r_post_api_canon_focus(self, q):
        self.app.canon.focus()
        self.send_json({"ok": True})

    def r_post_api_canon_zoom(self, q):
        self.app.canon.zoom_to(int(self.body_json().get("value", 0)))
        self.send_json({"ok": True})

    def r_post_api_canon_set(self, q):
        b = self.body_json()
        self.app.canon.set_setting(int(b["code"]), int(b["value"]))
        self.send_json({"ok": True})

    def r_post_api_canon_save(self, q):
        self.app.canon.save_to_pc = bool(self.body_json().get("on", True))
        self.send_json({"ok": True})

    def r_post_api_canon_zoom_smooth(self, q):
        b = self.body_json()
        self.app.canon.zoom_smooth(int(b.get("value", 0)), b.get("speed", "medium"))
        self.send_json({"ok": True})

    def r_post_api_canon_zoom_hold(self, q):
        b = self.body_json()
        self.app.canon.zoom_hold(int(b.get("dir", 1)), int(b.get("ms", 60)))
        self.send_json({"ok": True})

    def r_post_api_canon_zoom_release(self, q):
        self.app.canon.zoom_release()
        self.send_json({"ok": True})

    def r_post_api_canon_raw(self, q):
        """Debug channel: run one PTP operation on the connected Canon (used to probe its features)."""
        b = self.body_json()
        c = self.app.canon
        if "focus_params" in b:
            c.focus_params = [int(x) for x in b["focus_params"]][:3]
            return self.send_json({"focus_params": c.focus_params})
        code, params = int(b["code"]), [int(x) for x in b.get("params", [])]
        if code not in canon_link.SUPPORTED_OPS:
            raise ValueError(f"op 0x{code:04X} is not supported by this camera")
        data = bytes.fromhex(b["data"]) if b.get("data") else None
        rc, rp, d = c.call(lambda p: p.op(code, *params, data=data))
        self.send_json({"rc": f"0x{rc:04X}", "params": list(rp), "len": len(d), "hex": d[:512].hex()})

    def r_get_api_canon_folders(self, q):
        self.send_json(self.app.canon.folders())

    def r_get_api_canon_files(self, q):
        self.send_json(self.app.canon.files(int(q["folder"]), int(q.get("offset", 0)), int(q.get("limit", 60))))

    def r_get_api_canon_thumb(self, q):
        d = self.app.canon.thumb(int(q["h"]))
        if not d:
            return self.send_json({"error": "no thumbnail"}, 404)
        self.send_bytes(d, "image/jpeg", extra={"Cache-Control": "max-age=3600"})

    def r_get_api_canon_object(self, q):
        d = self.app.canon.get_object(int(q["h"]))
        if not d:
            return self.send_json({"error": "read failed"}, 502)
        self.send_bytes(d, "image/jpeg", extra={"Cache-Control": "max-age=3600"})

    def r_post_api_canon_download(self, q):
        for h in self.body_json().get("handles", []):
            self.app.canon.download(int(h))
        self.send_json({"ok": True})

    def r_get_api_canon_file(self, q):
        name = os.path.basename(q.get("name", ""))
        path = os.path.join(self.app.canon.save_dir, name)
        if not name or not os.path.isfile(path):
            return self.send_json({"error": "not found"}, 404)
        ext = name.rsplit(".", 1)[-1].lower()
        ctype = {"jpg": "image/jpeg", "mp4": "video/mp4", "mov": "video/quicktime"}.get(ext)
        self.send_file(path, ctype, download_name=name if q.get("dl") else None)

    def r_get_api_canon_live_mjpg(self, q):
        c = self.app.canon
        self.send_response(200)
        self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        last = 0
        while c.running:
            with c.frame_cond:
                c.frame_cond.wait_for(lambda: c.frame_ts != last or not c.running, timeout=5)
                frame, last = c.frame, c.frame_ts
            if frame is None:
                continue
            self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                             + str(len(frame)).encode() + b"\r\n\r\n" + frame + b"\r\n")

    def r_get_api_live_mjpg(self, q):
        app = self.app
        self.send_response(200)
        self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        last = 0
        while True:
            with app.frame_cond:
                app.frame_cond.wait_for(lambda: app.frame_ts != last, timeout=10)
                frame, last = app.frame, app.frame_ts
            if frame is None:
                continue
            self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                             + str(len(frame)).encode() + b"\r\n\r\n" + frame + b"\r\n")

    def r_get_api_frame_jpg(self, q):
        if self.app.frame is None:
            return self.send_json({"error": "no frame yet"}, 503)
        self.send_bytes(self.app.frame, "image/jpeg", extra={"Cache-Control": "no-store"})

    def r_get_api_snapshot_jpg(self, q):
        if self.app.cfg.get("test_source"):
            data = self.app.frame or b""
        else:
            data = self.app.camera.snapshot()
        name = time.strftime("snapshot_%Y%m%d_%H%M%S.jpg")
        self.send_bytes(data, "image/jpeg", extra={"Content-Disposition": f'attachment; filename="{name}"'})

    def r_get_api_stream(self, q):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        qu = queue.Queue(maxsize=100)
        with self.app.subs_lock:
            self.app.subs.add(qu)
        try:
            while True:
                try:
                    msg = qu.get(timeout=15)
                    self.wfile.write(f"data: {msg}\n\n".encode())
                except queue.Empty:
                    self.wfile.write(b": ping\n\n")
                self.wfile.flush()
        finally:
            with self.app.subs_lock:
                self.app.subs.discard(qu)

    # ---- status / history
    def r_get_api_status(self, q):
        self.send_json(self.app.status())

    def r_get_api_history(self, q):
        start, end = float(q["start"]), float(q["end"])
        db = self.app.db
        segs = db.q("SELECT file,start,end,size FROM segments WHERE end > ? AND start < ? ORDER BY start", (start, end))
        evs = db.q("SELECT * FROM events WHERE COALESCE(end, start) > ? AND start < ? ORDER BY start DESC", (start, end))
        self.send_json({"segments": segs, "events": evs, "now": time.time()})

    def r_get_api_events(self, q):
        limit = min(200, int(q.get("limit", 20)))
        self.send_json(self.app.db.q("SELECT * FROM events ORDER BY start DESC LIMIT ?", (limit,)))

    def r_delete_api_event(self, q):
        self.app.delete_event(int(q["id"]))
        self.send_json({"ok": True})

    def r_post_api_record(self, q):
        secs = max(10, min(3600, int(self.body_json().get("seconds", 60))))
        now = time.time()
        eid = self.app.db.x("INSERT INTO events(kind,start,end,peak,bbox) VALUES('manual',?,?,0,'')", (now, now + secs))
        if self.app.frame:
            self.app.save_thumb(eid, self.app.frame, None)
        self.app.broadcast({"type": "manual", "id": eid})
        self.send_json({"ok": True, "id": eid, "until": now + secs})

    def r_get_api_clip(self, q):
        start, end = float(q["start"]), float(q["end"])
        if end <= start or end - start > 3 * 3600:
            raise ValueError("bad range")
        out = self.app.export_clip(start, end)
        if not out:
            return self.send_json({"error": "no recording in that range"}, 404)
        try:
            self.send_file(out, download_name=os.path.basename(out))
        finally:
            shutil.rmtree(os.path.dirname(out), ignore_errors=True)

    # ---- app config
    def r_get_api_config(self, q):
        cfg = json.loads(json.dumps(self.app.cfg))
        cfg["ui_password"] = "********" if cfg.get("ui_password") else ""
        if cfg["camera"].get("password"):
            cfg["camera"]["password"] = "********"
        cfg["grid"] = [GRID_W, GRID_H]
        self.send_json(cfg)

    def r_post_api_config(self, q):
        new = self.body_json()
        app = self.app
        old = json.loads(json.dumps(app.cfg))
        new.pop("grid", None)
        if new.get("ui_password") == "********":
            new.pop("ui_password")
        if new.get("camera", {}).get("password") == "********":
            new["camera"].pop("password")
        merged = deep_merge(app.cfg, new)
        for k in ("segment_seconds", "padding_seconds", "max_storage_gb", "retention_days", "live_width", "live_fps", "port"):
            merged[k] = float(merged[k]) if k in ("max_storage_gb", "retention_days") else int(merged[k])
        if merged["record_mode"] not in ("motion", "continuous", "off"):
            raise ValueError("bad record_mode")
        app.cfg = merged
        save_config(merged)
        pipeline_keys = ("camera", "test_source", "record_mode", "segment_seconds", "live_width", "live_fps")
        if any(json.dumps(old.get(k)) != json.dumps(merged.get(k)) for k in pipeline_keys):
            app.restart_workers()
        if old["storage_dir"] != merged["storage_dir"] or old["port"] != merged["port"]:
            app.restart_needed = True
        resp = {"ok": True, "restart_needed": app.restart_needed}
        if old.get("ui_password") != merged.get("ui_password") and merged.get("ui_password"):
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Set-Cookie", f"yicam={app.token()}; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax")
            body = json.dumps(resp).encode()
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_json(resp)

    def r_post_api_shutdown(self, q):
        if self.client_address[0] not in ("127.0.0.1", "::1"):
            return self.send_json({"error": "only from this PC"}, 403)
        self.send_json({"ok": True})
        threading.Thread(target=shutdown, daemon=True).start()

    # ---- camera (yi-hack) proxy
    def r_get_api_camera_info(self, q):
        self.send_json(self.app.camera.status())

    def r_get_api_camera_settings(self, q):
        self.send_json(self.app.camera.get_settings())

    def r_post_api_camera_settings(self, q):
        b = self.body_json()
        res = {k: self.app.camera.set_setting(k, str(v)) for k, v in b.items()}
        self.send_json({"ok": True, "result": res})

    def r_get_api_camera_timezone(self, q):
        self.send_json({"current": self.app.camera.get_timezone(), "options": TIMEZONES})

    def r_post_api_camera_timezone(self, q):
        out = self.app.camera.set_timezone(str(self.body_json().get("tz", "")))
        self.send_json({"ok": True, "result": out})

    def r_post_api_camera_action(self, q):
        act = self.body_json().get("action")
        cam = self.app.camera
        if act == "reboot":
            out = cam.reboot()
        elif act in ("privacy_on", "privacy_off"):
            out = cam.privacy(act == "privacy_on")
        else:
            raise ValueError("unknown action")
        self.send_json({"ok": True, "result": out})

    def r_get_api_sd_dirs(self, q):
        self.send_json(self.app.camera.sd_dirs())

    def r_get_api_sd_files(self, q):
        self.send_json(self.app.camera.sd_files(q.get("dir", "")))

    def r_get_api_sd_file(self, q):
        p = q.get("path", "")
        if not re.fullmatch(r"record/\d{4}Y\d{2}M\d{2}D\d{2}H/\d{2}M\d{2}S\d{2}\.(mp4|jpg)", p):
            raise ValueError("bad path")
        with self.app.camera.request(p, timeout=20) as r:
            self.send_response(200)
            self.send_header("Content-Type", r.headers.get("Content-Type", "video/mp4"))
            if r.headers.get("Content-Length"):
                self.send_header("Content-Length", r.headers["Content-Length"])
            if q.get("dl"):
                self.send_header("Content-Disposition", f'attachment; filename="{p.replace("/", "_")}"')
            self.end_headers()
            shutil.copyfileobj(r, self.wfile, 262144)


# ------------------------------------------------------------------- startup
APP = None
SERVER = None


def shutdown():
    time.sleep(0.3)
    if SERVER:
        SERVER.shutdown()  # main() then stops the workers


def local_ips():
    import socket
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.168.1.1", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    return sorted(ips)


def main():
    global APP, SERVER
    cfg = load_config()
    os.makedirs(os.path.abspath(cfg["storage_dir"]), exist_ok=True)
    logging.basicConfig(
        level=logging.DEBUG if "-v" in sys.argv else logging.INFO,
        format="%(asctime)s %(levelname)s %(message)s",
        handlers=[logging.StreamHandler(sys.stdout) if sys.stdout else logging.NullHandler(),
                  logging.FileHandler(os.path.join(os.path.abspath(cfg["storage_dir"]), "yicam.log"), encoding="utf-8")])
    if not os.path.exists(CONFIG_PATH):
        save_config(cfg)
    APP = App()
    Handler.app = APP
    ThreadingHTTPServer.daemon_threads = True
    SERVER = ThreadingHTTPServer(("0.0.0.0", int(cfg["port"])), Handler)
    log.info("YiCam running: http://localhost:%s  (phone: %s)", cfg["port"],
             ", ".join(f"http://{ip}:{cfg['port']}" for ip in local_ips()))
    try:
        SERVER.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        APP.stop()


if __name__ == "__main__":
    main()
