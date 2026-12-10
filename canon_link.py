"""Canon PowerShot SX60 HS Wi-Fi remote control for the YiCam PC app.

Same flow as the Android app (CanonLink.java), verified on the real camera:
 1. Pretend to be the Canon Camera Connect phone app (UPnP device + IMINK HTTP on :49152 / :8615, SSDP),
    so the camera pairs with us ("YiCam" in the camera's smartphone list).
 2. IMINK UsecaseStatus RemoteCapture=Run, then ONE PTP/IP connection on :15740 (never probe it first).
 3. Canon EOS ops: remote mode 0x15, event mode, EVF output 8, remote mode 0x11 -> 0x15 starts the viewfinder.
All PTP work happens on one worker thread; the web handlers only read state and post requests.
"""
import http.server
import json
import logging
import os
import queue
import socket
import socketserver
import struct
import threading
import time
import urllib.request
import uuid as uuidlib

log = logging.getLogger("canon")

NAME = "YiCam"
SVC = "urn:schemas-canon-com:service:CameraConnectedMobileService:1"
CAM_SVC = "urn:schemas-canon-com:service:MobileConnectedCameraService:1"
GROUP = "239.255.255.250"
P_ZOOM, P_BATTERY, P_SHOTS, P_EVF = 0xD055, 0xD111, 0xD11B, 0xD1B0
OK, BUSY, NOT_READY = 0x2001, 0x2019, 0xA102

NAMES = {0xD101: "צמצם (Av)", 0xD102: "מהירות תריס (Tv)", 0xD103: "ISO", 0xD104: "פיצוי חשיפה",
         0xD105: "מצב צילום", 0xD106: "מצב הפעלה / טיימר", 0xD107: "מדידת אור", 0xD108: "מצב פוקוס",
         0xD109: "איזון לבן", 0xD10A: "טמפרטורת צבע", 0xD10F: "מרחב צבע", 0xD110: "סגנון תמונה",
         0xD11D: "בראקטינג", 0xD120: "איכות תמונה", 0xD055: "זום", 0xD056: "פלאש", 0xD138: "חוגת מצבים"}
_TABLE_FOR = {0xD105: "canon_eos_autoexposuremode", 0xD102: "canon_shutterspeed", 0xD103: "canon_isospeed",
              0xD106: "canon_eos_drive_mode", 0xD107: "canon_meteringmode", 0xD109: "canon_eos_whitebalance",
              0xD104: "canon_expcompensation2", 0xD101: "canon_aperture", 0xD110: "canon_eos_picturestyle",
              0xD11D: "canon_eos_aeb", 0xD10F: "canon_eos_colorspace"}
_FLASH = {0: "כבוי", 1: "אוטומטי", 2: "מופעל", 3: "אוטומטי"}
_HIDDEN = {P_ZOOM, P_BATTERY, P_SHOTS, P_EVF, 0xD116, 0xD112}       # shown elsewhere or internal
try:
    with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "canon_tables.json"), encoding="utf-8") as _f:
        _TABLES = {k: {int(a): b for a, b in v.items()} for k, v in json.load(_f).items()}
except OSError:
    _TABLES = {}


# operations the SX60 HS lists in its DeviceInfo over Wi-Fi; anything else can hang the camera
SUPPORTED_OPS = {0x1014, 0x1015, 0x1016, 0x1017, 0x1001, 0x1002, 0x1003, 0x9013, 0x901F, 0x1004, 0x1005, 0x1006,
                 0x1007, 0x1008, 0x1009, 0x100A, 0x101B, 0x100C, 0x100D, 0x100B, 0x100F, 0x1012, 0x9001, 0x9021,
                 0x901B, 0x901E, 0x9019, 0x9006, 0x901C, 0x9002, 0x904C, 0x9024, 0x9025, 0x9038, 0x9039, 0x903A,
                 0x903B, 0x904B, 0x9060, 0x9062, 0x9801, 0x9802, 0x9803, 0x9804, 0x9805, 0x9063, 0x9064, 0x9065,
                 0x9066, 0x9067, 0x9116, 0x9101, 0x9102, 0x9103, 0x9107, 0x910A, 0x9115, 0x9114, 0x9153, 0x9128,
                 0x9129, 0x9110, 0x9050, 0x9051, 0x905C, 0x905D}


def label(code, value):
    if not isinstance(value, int):
        return str(value)
    if code == 0xD056:
        return _FLASH.get(value, str(value))
    t = _TABLES.get(_TABLE_FOR.get(code, ""), {})
    for v in (value, value & 0xFFFF, value & 0xFF):
        if v in t:
            return t[v]
    return str(value)


WAIT_TEXT = ("ממתין למצלמה…\n\nבמצלמת ה-Canon:\n▶ (צפייה) ← ▲ (Wi-Fi) ← סמל הטלפון\n"
             "← Add a Device ← בחרו YiCam-PC")


# ------------------------------------------------------------------ PTP/IP
def _pkt(t, payload=b""):
    return struct.pack("<II", 8 + len(payload), t) + payload


def _recv_exact(s, n):
    b = bytearray()
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise ConnectionError("camera closed the connection")
        b += c
    return bytes(b)


def _recv_pkt(s):
    ln, t = struct.unpack("<II", _recv_exact(s, 8))
    if ln < 8 or ln > 64 * 1024 * 1024:
        raise ConnectionError(f"bad PTP/IP length {ln}")
    return t, _recv_exact(s, ln - 8)


class Ptp:
    def __init__(self, host, guid, name):
        self.tid = 0
        self.cmd = socket.create_connection((host, 15740), timeout=10)
        self.cmd.settimeout(20)
        self.cmd.sendall(_pkt(1, guid + (name + "\0").encode("utf-16-le") + struct.pack("<HH", 0, 1)))
        t, p = _recv_pkt(self.cmd)
        if t != 2:
            raise ConnectionError(f"PTP/IP init refused ({t})")
        conn = struct.unpack_from("<I", p)[0]
        self.camera_name = p[20:].decode("utf-16-le", "replace").split("\0")[0].strip()
        self.evt = socket.create_connection((host, 15740), timeout=10)
        self.evt.sendall(_pkt(3, struct.pack("<I", conn)))
        if _recv_pkt(self.evt)[0] != 4:
            raise ConnectionError("PTP/IP event channel refused")
        self.evt.settimeout(None)
        threading.Thread(target=self._drain, daemon=True, name="canon-ptp-events").start()

    def _drain(self):
        try:
            while True:
                t, _ = _recv_pkt(self.evt)
                if t == 13:
                    self.evt.sendall(_pkt(14))
        except OSError:
            pass
        except ConnectionError:
            pass

    def op(self, code, *params, data=None):
        self.tid += 1
        tid = self.tid
        self.cmd.sendall(_pkt(6, struct.pack("<IHI", 2 if data is not None else 1, code, tid)
                              + b"".join(struct.pack("<I", x & 0xFFFFFFFF) for x in params)))
        if data is not None:
            self.cmd.sendall(_pkt(9, struct.pack("<IQ", tid, len(data))))
            self.cmd.sendall(_pkt(12, struct.pack("<I", tid) + data))
        buf = bytearray()
        while True:
            t, p = _recv_pkt(self.cmd)
            if t in (10, 12):
                buf += p[4:]
            elif t == 7:
                rc = struct.unpack_from("<H", p)[0]
                n = (len(p) - 6) // 4
                return rc, struct.unpack_from(f"<{n}I", p, 6), bytes(buf)
            elif t == 13:
                self.cmd.sendall(_pkt(14))
            elif t != 9:
                raise ConnectionError(f"unexpected PTP/IP packet {t}")

    def set_prop(self, prop, value):
        return self.op(0x9110, data=struct.pack("<III", 12, prop, value))[0]

    def close(self):
        for s in (self.cmd, self.evt):
            try:
                s.close()
            except OSError:
                pass


# ------------------------------------------------------------------ controller
class CanonLink:
    def __init__(self, save_dir, uuid, lan_hint="192.168.1.1", name=NAME):
        self.name = name
        self.save_dir = save_dir
        self.uuid = uuid.upper()
        self.guid = uuidlib.UUID(self.uuid).bytes
        self.lan_hint = lan_hint
        self.lock = threading.Lock()
        self.running = False
        self.thread = None
        self.frame, self.frame_ts = None, 0.0
        self.frame_cond = threading.Condition()
        self.state = {"stage": "idle", "text": ""}
        self.want_zoom = -1
        self.want_shot = False
        self.want_focus = False
        self.want_props = []
        self.props, self.avail = {}, {}
        self.save_to_pc = True
        self._closers = []
        self.jobs = queue.Queue()
        self.zoom_target, self.zoom_cmd, self.zoom_from, self.zoom_last = None, 0, 0, 0.0
        self.zoom_step_s = 0.35
        self.focus_params = [1, 0, 1]            # RemoteReleaseOn(p1, p2) ... RemoteReleaseOff(p3)
        self.info_cache, self.thumb_cache, self.folder_handles = {}, {}, {}
        self.downloads = {}

    # ---- public API (any thread)
    def start(self, last_cam_ip=None):
        with self.lock:
            if self.running:
                return
            old = self.thread
            if old and old.is_alive():
                old.join(timeout=8)             # previous session still releasing its ports
            self._closers = []
            self.running = True
            self.cam_ip = last_cam_ip
            self.cap_seen = False
            self.ptp = None
            self.props, self.avail, self.want_props = {}, {}, []
            self.zoom_target = None
            self.info_cache, self.thumb_cache, self.folder_handles = {}, {}, {}
            self.state = {"stage": "waiting", "text": WAIT_TEXT, "battery": -1, "shots": -1,
                          "zoom": 0, "zoom_max": 201, "last_shot": None, "shot_seq": 0, "busy": False}
            self.thread = threading.Thread(target=self._run, daemon=True, name="canon")
            self.thread.start()

    def stop(self):
        self.running = False

    def zoom_to(self, z):
        self.zoom_target = None
        self.want_zoom = max(0, min(int(self.state.get("zoom_max", 201)), int(z)))

    SPEEDS = {"slow": 0.6, "medium": 0.35, "fast": 0.15}

    def zoom_smooth(self, z, speed="medium"):
        """Cinematic zoom: walk one lens step at a time toward z, easing in and out."""
        self.want_zoom = -1
        self.zoom_step_s = speed / 1000.0 if isinstance(speed, (int, float)) else self.SPEEDS.get(speed, 0.35)
        self.zoom_ease = not isinstance(speed, (int, float))
        if self.zoom_target is None:
            self.zoom_cmd = int(self.state.get("zoom", 0))
            self.zoom_from = self.zoom_cmd
        self.zoom_target = max(0, min(int(self.state.get("zoom_max", 201)), int(z)))

    def zoom_hold(self, direction, step_ms=60):
        """Zoom rocker held: one lens step every step_ms until zoom_release()."""
        self.want_zoom = -1
        self.zoom_step_s = max(0.02, step_ms / 1000.0)
        self.zoom_ease = False
        if self.zoom_target is None:
            self.zoom_cmd = int(self.state.get("zoom", 0))
            self.zoom_from = self.zoom_cmd
        self.zoom_target = int(self.state.get("zoom_max", 201)) if direction > 0 else 0

    def zoom_release(self):
        t = self.zoom_target
        if t is None or getattr(self, "zoom_ease", True):
            return
        c = self.zoom_cmd
        self.zoom_target = max(0, min(int(self.state.get("zoom_max", 201)), c + (1 if t > c else -1 if t < c else 0)))

    def zoom_pos(self):
        return self.zoom_cmd if self.zoom_target is not None else int(self.state.get("zoom", 0))

    def call(self, fn, timeout=60):
        """Run fn(ptp) on the camera thread (between live-view frames) and return its result."""
        if not self.running or self.state.get("stage") != "live":
            raise ValueError("המצלמה לא מחוברת")
        box, ev = {}, threading.Event()
        self.jobs.put((fn, box, ev))
        if not ev.wait(timeout):
            raise TimeoutError("camera busy")
        if "err" in box:
            raise box["err"]
        return box["res"]

    # ---- camera storage (photos & videos on the SD card)
    def folders(self):
        def job(p):
            rc, _, d = p.op(0x1004)
            sids = list(struct.unpack_from(f"<{struct.unpack_from('<I', d)[0]}I", d, 4)) if rc == OK and len(d) >= 4 else []
            out = []
            for sid in sids:
                for h in self._handles(p, sid, 0xFFFFFFFF):
                    i = self._info(p, h)
                    if not i or not i["is_dir"]:
                        continue
                    for h2 in self._handles(p, sid, h):
                        i2 = self._info(p, h2)
                        if i2 and i2["is_dir"]:
                            out.append({"handle": h2, "name": i2["name"], "sid": sid})
            out.sort(key=lambda f: f["name"], reverse=True)
            return out
        return self.call(job)

    def files(self, folder, offset=0, limit=60):
        def job(p):
            hs = self.folder_handles.get(folder)
            if hs is None:
                sid = self.info_cache.get(folder, {}).get("sid", 0xFFFFFFFF)
                hs = self.folder_handles[folder] = list(reversed(self._handles(p, sid, folder)))
            items = []
            for h in hs[offset:offset + limit]:
                i = self._info(p, h)
                if i and not i["is_dir"]:
                    items.append(dict(i, local=self._local(i)))
            return {"total": len(hs), "items": items}
        return self.call(job)

    def thumb(self, h):
        if h in self.thumb_cache:
            return self.thumb_cache[h]
        def job(p):
            rc, _, d = p.op(0x100A, h)
            return d if rc == OK else None
        d = self.call(job)
        if d:
            if len(self.thumb_cache) > 800:
                self.thumb_cache.clear()
            self.thumb_cache[h] = d
        return d

    def get_object(self, h):
        def job(p):
            rc, _, d = p.op(0x1009, h)
            return d if rc == OK else None
        return self.call(job, timeout=120)

    def _local(self, i):
        path = os.path.join(self.save_dir, i["name"])
        return os.path.basename(path) if os.path.exists(path) and os.path.getsize(path) == i["size"] else None

    def download(self, h):
        """Copy one file from the camera to save_dir in chunks, interleaved with live view."""
        if h in self.downloads and self.downloads[h]["state"] == "running":
            return
        i = self.call(lambda p: self._info(p, h))
        if not i or i["is_dir"]:
            raise ValueError("קובץ לא נמצא")
        d = self.downloads[h] = {"name": i["name"], "size": i["size"], "done": 0, "state": "running", "error": ""}
        if self._local(i):
            d.update(done=i["size"], state="done")
            return

        def worker():
            os.makedirs(self.save_dir, exist_ok=True)
            final = os.path.join(self.save_dir, i["name"])
            part = final + ".part"
            try:
                with open(part, "wb") as f:
                    while d["done"] < i["size"]:
                        off = d["done"]
                        n = min(1 << 20, i["size"] - off)
                        rc, chunk = self.call(lambda p: (lambda r: (r[0], r[2]))(p.op(0x101B, h, off, n)), timeout=120)
                        if rc != OK or not chunk:
                            raise ConnectionError(f"read 0x{rc:04x}")
                        f.write(chunk)
                        d["done"] += len(chunk)
                os.replace(part, final)
                d["state"] = "done"
            except Exception as e:            # noqa: BLE001
                d.update(state="error", error=str(e))
                try:
                    os.remove(part)
                except OSError:
                    pass
        threading.Thread(target=worker, daemon=True, name=f"canon-dl-{h}").start()

    @staticmethod
    def _handles(p, sid, parent):
        rc, _, d = p.op(0x1007, sid, 0, parent)
        if rc != OK or len(d) < 4:
            return []
        n = struct.unpack_from("<I", d)[0]
        return list(struct.unpack_from(f"<{n}I", d, 4))

    def _info(self, p, h):
        if h in self.info_cache:
            return self.info_cache[h]
        rc, _, d = p.op(0x1008, h)
        if rc != OK or len(d) < 53:
            return None

        def pstr(o):
            n = d[o]
            return d[o + 1:o + 1 + 2 * n].decode("utf-16-le", "replace").rstrip("\0"), o + 1 + 2 * n
        sid, fmt = struct.unpack_from("<IH", d, 0)
        size = struct.unpack_from("<I", d, 8)[0]
        w, hh = struct.unpack_from("<II", d, 26)
        name, o = pstr(52)
        date, o = pstr(o)
        nm = name.upper()
        i = {"handle": h, "sid": sid, "name": name, "size": size, "format": fmt, "is_dir": fmt == 0x3001,
             "width": w, "height": hh, "date": date,
             "video": nm.endswith((".MP4", ".MOV", ".AVI", ".MTS")), "raw": nm.endswith((".CR2", ".CR3", ".DNG"))}
        self.info_cache[h] = i
        return i

    def shoot(self):
        if self.state.get("stage") == "live":
            self.state["busy"] = True
            self.want_shot = True

    def set_setting(self, code, value):
        self.want_props.append((int(code), int(value)))

    def focus(self):
        if self.state.get("stage") == "live":
            self.want_focus = True

    def settings(self):
        """Every setting the camera currently reports, with its allowed values (what the UI shows)."""
        out = []
        for code in sorted(set(self.props) | set(self.avail)):
            if code in _HIDDEN:
                continue
            val = self.props.get(code)
            opts = [{"value": v, "label": label(code, v)} for v in self.avail.get(code, []) if isinstance(v, int)]
            out.append({"code": code, "hex": f"0x{code:04X}", "name": NAMES.get(code, f"0x{code:04X}"),
                        "value": val, "label": label(code, val) if val is not None else "",
                        "options": opts, "settable": len(opts) > 1})
        return out

    def status(self):
        return dict(self.state, running=self.running, save_to_pc=self.save_to_pc, settings=self.settings(),
                    zoom_target=self.zoom_target, zoom_pos=self.zoom_pos(),
                    downloads=[dict(v, handle=k) for k, v in self.downloads.items()])

    # ---- worker
    def _set(self, **kw):
        self.state.update(kw)

    def _run(self):
        why = ""
        try:
            self.my_ip = self._lan_ip()
            for port in (49152, 8615):
                self._serve(port)
            threading.Thread(target=self._ssdp, daemon=True, name="canon-ssdp").start()
            announced = False
            while self.running and not self.cap_seen:
                cam = self.cam_ip
                if cam:
                    try:
                        with urllib.request.urlopen(f"http://{cam}:49152/desc_iml/MobileConnectedCamera.xml?uuid={self.uuid}",
                                                    timeout=5) as r:
                            body = r.read().decode("utf-8", "replace")
                    except urllib.error.HTTPError as e:
                        body = e.read().decode("utf-8", "replace")
                    except OSError:
                        body = ""
                    if "<errorCode>801" in body and not announced:
                        self._set(stage="found", text="המצלמה נמצאה.\nבחרו YiCam-PC במסך המצלמה…")
                        announced = True
                time.sleep(2.5)
            if not self.running:
                return
            log.info("canon paired at %s", self.cam_ip)
            self._set(stage="connecting", text="מתחבר לשליטה מרחוק…")
            time.sleep(3)
            self._usecase("Run")
            time.sleep(3)                         # one PTP/IP attempt only; a probe would poison the listener
            self.ptp = p = Ptp(self.cam_ip, self.guid, self.name)
            if p.op(0x1002, 1)[0] != OK:
                raise ConnectionError("OpenSession failed")
            p.op(0x9114, 0x15)
            p.op(0x9115, 1)
            self._events()
            p.op(0x9101)
            p.op(0x9115, 2)
            p.set_prop(P_EVF, 8)
            self._wake()
            self._set(text="מפעיל תצוגה חיה…")
            self._loop()
        except Exception as e:                    # noqa: BLE001 - any failure ends the session cleanly
            log.warning("canon session ended: %r", e)
            why = "החיבור למצלמה נותק"
            if isinstance(e, OSError) and getattr(e, "winerror", None) == 10048:
                why = "הפורטים של Canon תפוסים (תוכנה אחרת משתמשת בהם)"
        finally:
            self._release()
            for c in self._closers:
                try:
                    c()
                except Exception:                 # noqa: BLE001
                    pass
            self._closers = []
            self.running = False
            while True:
                try:
                    _, box, ev = self.jobs.get_nowait()
                except queue.Empty:
                    break
                box["err"] = ValueError("המצלמה התנתקה")
                ev.set()
            self._set(stage="closed", text=why or "החיבור הסתיים", busy=False)

    def _wake(self):
        self.ptp.op(0x9114, 0x11)
        time.sleep(1.5)
        self.ptp.op(0x9114, 0x15)
        time.sleep(1.5)
        self._events()

    def _loop(self):
        p = self.ptp
        last_events, not_ready, kicks = 0.0, 0, 0
        while self.running:
            if self.want_zoom >= 0:
                z, self.want_zoom = self.want_zoom, -1
                p.set_prop(P_ZOOM, z)
            if self.zoom_target is not None:
                self._zoom_step()
            self._run_jobs(p)
            while self.want_props:
                code, val = self.want_props.pop(0)
                rc = p.set_prop(code, val)
                log.info("canon set 0x%04X=%d -> 0x%04X", code, val, rc)
                self._events()
            if self.want_focus:
                self.want_focus = False
                a, b, c = self.focus_params
                log.info("canon focus: on(%d,%d) off(%d)", a, b, c)
                p.op(0x9128, a, b)
                t0 = time.time()
                while time.time() - t0 < 1.2:
                    self._events()
                    time.sleep(0.2)
                p.op(0x9129, c)
            if self.want_shot:
                self.want_shot = False
                self._shot()
            rc, _, d = p.op(0x9153, 0x00200000, 0, 0)
            if rc == OK:
                not_ready = 0
                jpg = self._jpeg(d)
                if jpg:
                    if self.state["stage"] != "live":
                        self._set(stage="live", text="")
                    with self.frame_cond:
                        self.frame, self.frame_ts = jpg, time.time()
                        self.frame_cond.notify_all()
            elif rc in (NOT_READY, BUSY):
                time.sleep(0.15)
                not_ready += 1
                if not_ready > 40:
                    not_ready = 0
                    kicks += 1
                    if kicks > 3:
                        raise ConnectionError("no live view")
                    p.op(0x9114, 1)
                    time.sleep(0.8)
                    self._wake()
            else:
                raise ConnectionError(f"live view 0x{rc:04x}")
            if time.time() - last_events > 0.7:
                last_events = time.time()
                self._events()

    def _run_jobs(self, p):
        t_end = time.time() + 1.0
        while time.time() < t_end:
            try:
                fn, box, ev = self.jobs.get_nowait()
            except queue.Empty:
                return
            try:
                box["res"] = fn(p)
            except (ConnectionError, OSError) as e:
                box["err"] = e
                ev.set()
                raise
            except Exception as e:                # noqa: BLE001
                box["err"] = e
            ev.set()

    def _zoom_step(self):
        t, tgt, cur = time.time(), self.zoom_target, self.zoom_cmd
        if cur == tgt:
            self.zoom_target = None
            return
        done, left = abs(cur - self.zoom_from), abs(tgt - cur)
        ease = 1 + 1.5 * max(0.0, 1 - min(done, left) / 8) if getattr(self, "zoom_ease", True) else 1
        if t - self.zoom_last < self.zoom_step_s * ease:
            return
        self.zoom_cmd = cur + (1 if tgt > cur else -1)
        self.zoom_last = t
        self.ptp.set_prop(P_ZOOM, self.zoom_cmd)

    def _shot(self):
        p = self.ptp
        p.op(0x9128, 3, 0)
        name, handle, t0 = None, 0, time.time()
        while time.time() - t0 < 4:
            r = self._events()
            if r:
                name, handle = r
            if name and time.time() - t0 > 0.8:
                break
            time.sleep(0.2)
        p.op(0x9129, 3)
        saved = None
        if name and self.save_to_pc:
            rc, _, data = p.op(0x1009, handle)
            if rc == OK and data:
                os.makedirs(self.save_dir, exist_ok=True)
                path = os.path.join(self.save_dir, name)
                if os.path.exists(path):
                    path = os.path.join(self.save_dir, time.strftime("%Y%m%d-%H%M%S-") + name)
                with open(path, "wb") as f:
                    f.write(data)
                saved = path
        self.folder_handles.clear()
        self._set(last_shot={"name": name, "saved": saved}, shot_seq=self.state["shot_seq"] + 1, busy=False)

    def _events(self):
        """Poll EOS GetEvent; update props. Returns (name, handle) when a new image appeared."""
        rc, _, d = self.ptp.op(0x9116)
        added = None
        o = 0
        while o + 8 <= len(d):
            size, typ = struct.unpack_from("<II", d, o)
            if size < 8 or o + size > len(d) or (typ == 0 and size == 8):
                break
            body, blen = o + 8, size - 8
            if typ == 0xC189 and blen >= 8:
                prop = struct.unpack_from("<I", d, body)[0]
                val = struct.unpack_from("<I", d, body + 4)[0] if blen == 8 else d[body + 4:o + size][:64].hex()
                self.props[prop] = val
                if prop == P_ZOOM:
                    self.state["zoom"] = val
                elif prop == P_BATTERY:
                    self.state["battery"] = val
                elif prop == P_SHOTS:
                    self.state["shots"] = val
            elif typ == 0xC18A and blen >= 12:
                prop, _, n = struct.unpack_from("<III", d, body)
                w = (blen - 12) // n if n else 4
                if w == 4:
                    self.avail[prop] = list(struct.unpack_from(f"<{n}I", d, body + 12))
                elif w == 2:
                    self.avail[prop] = list(struct.unpack_from(f"<{n}H", d, body + 12))
                if prop == P_ZOOM and n >= 1 and w == 4:
                    self.state["zoom_max"] = struct.unpack_from("<I", d, body + 12 + 4 * (n - 1))[0]
            elif typ == 0xC181 and blen > 33:
                handle = struct.unpack_from("<I", d, body)[0]
                end = d.find(b"\0", body + 32, o + size)
                added = (d[body + 32:end if end > 0 else o + size].decode("ascii", "replace"), handle)
            o += size
        return added

    @staticmethod
    def _jpeg(d):
        if len(d) > 10:
            size = struct.unpack_from("<I", d)[0]
            if 8 < size <= len(d) and d[8:10] == b"\xff\xd8":
                return d[8:size]
        i = d.find(b"\xff\xd8")
        return d[i:] if i >= 0 else None

    def _release(self):
        p = self.ptp
        if p:
            try:
                p.set_prop(P_EVF, 0)
                p.op(0x9114, 1)
                p.op(0x1003)
            except Exception:                     # noqa: BLE001
                pass
            p.close()
            self.ptp = None
        if self.cap_seen and self.cam_ip:
            try:
                self._usecase("Stop")
            except OSError:
                pass

    def _usecase(self, status):
        body = (f'<?xml version="1.0"?>\n<ParamSet xmlns="{CAM_SVC}">\n  <Status>{status}</Status>\n</ParamSet>\n').encode()
        req = urllib.request.Request(
            f"http://{self.cam_ip}:8615/MobileConnectedCamera/UsecaseStatus?Name=RemoteCapture&MajorVersion=1&MinorVersion=0",
            data=body, method="POST", headers={"Content-Type": "text/xml ; charset=utf-8"})
        with urllib.request.urlopen(req, timeout=10) as r:
            r.read()

    def _lan_ip(self):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect((self.lan_hint, 9))
            return s.getsockname()[0]
        finally:
            s.close()

    # ---- fake phone: UPnP device description + IMINK service
    def _dev_desc(self, port):
        return f"""<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
<specVersion><major>1</major><minor>0</minor></specVersion>
<URLBase>http://{self.my_ip}:{port}/</URLBase>
<device>
<deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
<friendlyName>{self.name}</friendlyName>
<manufacturer>YiCam</manufacturer>
<manufacturerURL>http://www.canon.com/</manufacturerURL>
<modelDescription>Canon Mobile Device</modelDescription>
<modelName>{self.name}</modelName>
<UDN>uuid:{self.uuid}</UDN>
<serviceList>
<service>
<serviceType>{SVC}</serviceType>
<serviceId>urn:schemas-canon-com:serviceId:CameraConnectedMobile</serviceId>
<SCPDURL>desc/CameraConnectedMobile.xml</SCPDURL>
<controlURL>CameraConnectedMobile/</controlURL>
<eventSubURL> </eventSubURL>
<ns:X_SCPDURL xmlns:ns="urn:schemas-canon-com:schema-imink">desc_iml/CameraConnectedMobile.xml</ns:X_SCPDURL>
<ns:X_ExtActionVer xmlns:ns="urn:schemas-canon-com:schema-imink">1.0</ns:X_ExtActionVer>
<ns:X_VendorExtVer xmlns:ns="urn:schemas-canon-com:schema-imink">1-1402.0.0.0</ns:X_VendorExtVer>
</service>
</serviceList>
<presentationURL>/</presentationURL>
</device>
</root>
"""

    _ACTIONS = [("GetObjRecvCapability", "Get", "ObjRecvCapability"), ("SetUsecaseStatus", "Set", "UsecaseStatus"),
                ("SetSendObjInfo", "Set", "SendObjInfo"), ("SetObjData", "Set", "ObjData"),
                ("SetMovieExtProperty", "Set", "MovieExtProperty")]
    SCPD_IML = ('<?xml version="1.0"?>\n<scpd xmlns="urn:schemas-upnp-org:service-1-0" '
                'xmlns:ns="urn:schemas-canon-com:schema-imink">\n<specVersion><major>1</major><minor>0</minor></specVersion>\n<actionList>\n'
                + "".join(f"<action><name>{n}</name><ns:X_actKind>{k}</ns:X_actKind><ns:X_resourceName>{r}</ns:X_resourceName></action>\n"
                          for n, k, r in _ACTIONS)
                + "</actionList>\n</scpd>\n")
    SCPD = ('<?xml version="1.0"?>\n<scpd xmlns="urn:schemas-upnp-org:service-1-0">\n<specVersion><major>1</major><minor>0</minor></specVersion>\n'
            '<serviceStateTable><stateVariable sendEvents="no"><name>Dummy</name><dataType>string</dataType></stateVariable></serviceStateTable>\n</scpd>\n')

    def _serve(self, port):
        link = self

        class H(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *a):
                pass

            def handle_any(self):
                n = int(self.headers.get("Content-Length") or 0)
                body = self.rfile.read(n) if n else b""
                path = self.path.split("?")[0].replace("//", "/")
                log.info("canon camera %s -> :%d %s %s", self.client_address[0], port, self.command, path)
                if not link.cam_ip:
                    link.cam_ip = self.client_address[0]
                code, ctype, resp = 200, "text/xml; charset=utf-8", ""
                if path.endswith("/MobileDevDesc.xml") or path == "/":
                    resp = link._dev_desc(port)
                elif path.endswith("desc_iml/CameraConnectedMobile.xml"):
                    resp = link.SCPD_IML
                elif path.endswith("desc/CameraConnectedMobile.xml"):
                    resp = link.SCPD
                elif path.endswith("/CapabilityInfo"):
                    link.cap_seen = True
                elif path.endswith("/UsecaseStatus"):
                    st = "Run" if b"<Status>Run</Status>" in body else "Stop"
                    resp = (f'<?xml version="1.0"?>\n<ResultSet xmlns="{SVC}"><Status>{st}</Status>'
                            f'<MajorVersion>0</MajorVersion><MinorVersion>1</MinorVersion></ResultSet>')
                elif path.endswith("/ObjRecvCapability"):
                    resp = (f'<?xml version="1.0"?>\n<ResultSet xmlns="{SVC}"><TotalBufferSize>9223372036854775807'
                            f'</TotalBufferSize><MaxDataSize>2147483647</MaxDataSize></ResultSet>')
                elif not (path.endswith("/SendObjInfo") or path.endswith("/ObjData") or path.endswith("/MovieExtProperty")):
                    code, ctype, resp = 404, "text/html", "<html><body>Not Found.</body></html>"
                b = resp.encode()
                self.send_response(code)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Length", str(len(b)))
                self.end_headers()
                self.wfile.write(b)

            do_GET = do_POST = do_PUT = do_HEAD = do_DELETE = handle_any

        class S(socketserver.ThreadingMixIn, http.server.HTTPServer):
            allow_reuse_address = False
            daemon_threads = True

        srv = S(("0.0.0.0", port), H)
        threading.Thread(target=srv.serve_forever, daemon=True, name=f"canon-http-{port}").start()
        self._closers.append(lambda: (srv.shutdown(), srv.server_close()))

    def _targets(self):
        root = f"uuid:{self.uuid}"
        return [("upnp:rootdevice", root + "::upnp:rootdevice"), (root, root),
                ("urn:schemas-upnp-org:device:Basic:1", root + "::urn:schemas-upnp-org:device:Basic:1"),
                (SVC, root + "::" + SVC)]

    def _ssdp(self):
        try:
            tx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
            tx.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(self.my_ip))
            tx.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 4)
            rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
            rx.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            rx.bind(("", 1900))
            rx.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP,
                          struct.pack("4s4s", socket.inet_aton(GROUP), socket.inet_aton(self.my_ip)))
            rx.settimeout(0.5)
            self._closers.append(tx.close)
            self._closers.append(rx.close)
        except OSError as e:
            log.warning("canon ssdp: %r", e)
            return
        last = 0.0
        while self.running:
            try:
                if time.time() - last > 3:
                    for nt, usn in self._targets():
                        tx.sendto((f"NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nCACHE-CONTROL: max-age=1800\r\n"
                                   f"LOCATION: http://{self.my_ip}:49152/MobileDevDesc.xml\r\nNT: {nt}\r\nNTS: ssdp:alive\r\n"
                                   f"SERVER: Android/4.4 UPnP/1.0 {self.name}/1.0\r\nUSN: {usn}\r\n\r\n").encode(), (GROUP, 1900))
                    last = time.time()
                try:
                    d, a = rx.recvfrom(4096)
                except socket.timeout:
                    continue
            except OSError:
                return
            if a[0] == self.my_ip:
                continue
            t = d.decode("utf-8", "replace")
            if "CameraDevDesc.xml" in t or CAM_SVC in t:
                self.cam_ip = a[0]
            if t.startswith("M-SEARCH"):
                st = next((l.split(":", 1)[1].strip() for l in t.split("\r\n") if l.upper().startswith("ST:")), "ssdp:all")
                for nt, usn in self._targets():
                    if st in ("ssdp:all", nt):
                        try:
                            tx.sendto((f"HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: http://{self.my_ip}:49152/"
                                       f"MobileDevDesc.xml\r\nSERVER: Android/4.4 UPnP/1.0 {self.name}/1.0\r\nST: {nt}\r\nUSN: {usn}\r\n\r\n").encode(), a)
                        except OSError:
                            pass
