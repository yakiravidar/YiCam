"""Canon SX60 HS control daemon.
Pairs (phone emulation), switches to RemoteCapture, opens PTP/IP + session, enables EOS remote/event mode,
polls EOS GetEvent, and exposes a localhost HTTP API on 127.0.0.1:8791:
  GET  /state            -> JSON: connection info, current prop values, recent events
  GET  /lv.jpg           -> one live-view JPEG (enables EVF output to PC on first use)
  GET  /op?code=0x..&p=..&p=..   -> run a PTP op without data (response code, params, data hex/len)
  GET  /setprop?code=0xd055&value=N   -> EOS SetDevicePropValueEx
  GET  /shoot            -> full press + release
"""
import json, socket, struct, sys, threading, time, traceback, uuid
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from urllib.parse import urlparse, parse_qs
import urllib.request
import canon_phone as cp
import canon_cmd as cc
from ptpip import PTPIP

U = uuid.UUID(cp.UUID)
c = None
props = {}        # propcode -> value (int or hex string)
avail = {}        # propcode -> list of allowed values
events = []       # recent decoded event records
status = {"stage": "starting"}
lv_on = False


def log(*a):
    cp.log("[daemon]", *a)


def parse_eos_events(d):
    out = []
    o = 0
    while o + 8 <= len(d):
        size, typ = struct.unpack_from("<II", d, o)
        if size < 8 or o + size > len(d):
            break
        body = d[o + 8:o + size]
        if typ == 0 and size == 8:
            break
        rec = {"type": hex(typ)}
        if typ == 0xC189 and len(body) >= 4:      # PropValueChanged
            pc = struct.unpack_from("<I", body)[0]
            val = body[4:]
            v = struct.unpack_from("<I", val)[0] if len(val) == 4 else (val[:64].hex() if len(val) != 2 else struct.unpack_from("<H", val)[0])
            props[pc] = v
            rec.update(prop=hex(pc), value=v)
        elif typ == 0xC18A and len(body) >= 12:   # AvailListChanged
            pc, dt, n = struct.unpack_from("<III", body)
            vals = []
            w = (len(body) - 12) // n if n else 4
            for i in range(n):
                chunk = body[12 + i * w:12 + (i + 1) * w]
                vals.append(struct.unpack("<I", chunk)[0] if w == 4 else (struct.unpack("<H", chunk)[0] if w == 2 else chunk.hex()))
            avail[pc] = vals
            rec.update(prop=hex(pc), avail=vals)
        else:
            rec["data"] = body[:48].hex()
        out.append(rec)
        o += size
    return out


def get_event():
    rc, rp, d = c.op(0x9116)
    recs = parse_eos_events(d)
    if recs:
        events.extend(recs)
        del events[:-300]
    return rc, recs


def set_prop(code, value, size=4):
    data = struct.pack("<II", 12 if size == 4 else 8 + size, code) + (struct.pack("<I", value) if size == 4 else value)
    return c.op(0x9110, data=data)[0]


def live_view_frame():
    global lv_on
    if not lv_on:
        rc = set_prop(0xD1B0, 2)
        log("EVF output -> PC rc", hex(rc))
        lv_on = True
        time.sleep(0.5)
    rc, rp, d = c.op(0x9153, 0x00200000, 0, 0)
    # blocks: size(4) type(4) payload ; type 1 = JPEG
    o = 0
    while o + 8 <= len(d):
        size, typ = struct.unpack_from("<II", d, o)
        if size < 8:
            break
        if typ == 1:
            return rc, d[o + 8:o + size]
        o += size
    i = d.find(b"\xff\xd8")
    return rc, (d[i:] if i >= 0 else b"")


def poller():
    while True:
        try:
            get_event()
        except Exception as e:
            log("event poll error", repr(e))
            status["stage"] = "error: " + repr(e)
            return
        time.sleep(1.0)


class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, body, ctype="application/json"):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        try:
            if u.path == "/state":
                self.send(200, json.dumps({"status": status,
                                           "props": {hex(k): v for k, v in sorted(props.items())},
                                           "avail": {hex(k): v for k, v in sorted(avail.items())},
                                           "events": events[-40:]}, indent=1))
            elif u.path == "/lv.jpg":
                rc, jpg = live_view_frame()
                if jpg:
                    self.send(200, jpg, "image/jpeg")
                else:
                    self.send(500, json.dumps({"rc": hex(rc)}))
            elif u.path == "/op":
                code = int(q["code"][0], 0)
                if code in (0x100B, 0x100F, 0x9105, 0x9106, 0x1010, 0x1011):   # delete / format / reset: never
                    self.send(403, json.dumps({"error": "destructive op blocked"})); return
                ps = [int(x, 0) for x in q.get("p", [])]
                rc, rp, d = c.op(code, *ps)
                self.send(200, json.dumps({"rc": hex(rc), "params": [hex(x) for x in rp], "len": len(d), "data": d[:512].hex()}))
            elif u.path == "/setprop":
                rc = set_prop(int(q["code"][0], 0), int(q["value"][0], 0))
                self.send(200, json.dumps({"rc": hex(rc)}))
            elif u.path == "/shoot":
                self.send(200, json.dumps({"rc": shoot()}))
            else:
                self.send(404, "{}")
        except Exception as e:
            self.send(500, json.dumps({"error": traceback.format_exc()}))



def shoot():
    """EOS M / PowerShot SX style full press + release."""
    r1 = c.op(0x9128, 3, 0)[0]
    t0 = time.time()
    while time.time() - t0 < 3:
        get_event(); time.sleep(0.2)
    r2 = c.op(0x9129, 3)[0]
    return hex(r1), hex(r2)


def connect():
    global c
    from ptpip import parse_devinfo
    try:
        status["stage"] = "ptp/ip connecting"
        c = PTPIP(guid=U.bytes, verbose=False)
        log("PTP/IP connected to", c.cam_name)
        log("OpenSession", hex(c.op(0x1002, 1)[0]))
        rc = c.op(0x9114, 0x15)[0]
        log("SetRemoteMode 0x15", hex(rc))
        if rc != 0x2001:
            log("SetRemoteMode 1", hex(c.op(0x9114, 1)[0]))
        rc, rp, d = c.op(0x1001)
        open("devinfo2.bin", "wb").write(d)
        info = parse_devinfo(d)
        status["ops"] = " ".join("%04x" % x for x in info["ops"])
        status["props_declared"] = " ".join("%04x" % x for x in info["props"])
        log("GetDeviceInfo after remote mode:", len(info["ops"]), "ops")
        log("SetEventMode", hex(c.op(0x9115, 1)[0]))
        rc, recs = get_event()
        log("first GetEvent", hex(rc), len(recs), "records")
        status["stage"] = "connected"
        status["camera"] = c.cam_name
        threading.Thread(target=poller, daemon=True).start()
        return True
    except Exception:
        status["stage"] = "connect failed"
        status["error"] = traceback.format_exc()
        log("connect failed:", traceback.format_exc())
        return False


def main(direct=False):
    for p in (49152, 8615):
        threading.Thread(target=cp.serve, args=(p,), daemon=True).start()
    threading.Thread(target=cp.ssdp, args=(49152,), daemon=True).start()
    srv = ThreadingHTTPServer(("127.0.0.1", 8791), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        if direct:
            log("direct mode: RemoteCapture", cc.usecase("RemoteCapture"))
        else:
            status["stage"] = "waiting for camera to pair"
            log("waiting for the camera to pair with", cp.NAME)
            # keep asking the camera for our action list until it pushes CapabilityInfo
            while not cp.cap_seen.is_set():
                try:
                    urllib.request.urlopen(f"http://{cp.CAM}:49152/desc_iml/MobileConnectedCamera.xml?uuid={cp.UUID}", timeout=6).read()
                except Exception:
                    pass
                cp.cap_seen.wait(3)
            time.sleep(3)
            log("RemoteCapture:", cc.usecase("RemoteCapture"))
        time.sleep(3)   # never probe 15740: the camera accepts a single connection attempt
        connect()
    except Exception:
        status["stage"] = "main error"
        status["error"] = traceback.format_exc()
        log("main error", traceback.format_exc())
    while True:
        time.sleep(1)


if __name__ == "__main__":
    main(direct="--direct" in sys.argv)
