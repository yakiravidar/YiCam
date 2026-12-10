"""Minimal PTP/IP client for the Canon SX60 HS (after IMINK UsecaseStatus RemoteCapture=Run)."""
import socket, struct, threading, time, uuid as uuidlib

CAM = "192.168.1.104"
GUID = uuidlib.UUID("7A1F3C20-5B6D-4E8F-9A0B-1C2D3E4F5A6B").bytes
NAME = "YiCam"


def pkt(t, payload=b""):
    return struct.pack("<II", 8 + len(payload), t) + payload


def recv_exact(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise ConnectionError("closed")
        b += c
    return b


def recv_pkt(s):
    ln, t = struct.unpack("<II", recv_exact(s, 8))
    return t, recv_exact(s, ln - 8)


class PTPIP:
    def __init__(self, host=CAM, guid=GUID, name=NAME, verbose=True):
        self.v = verbose
        self.tid = 0
        self.lock = threading.Lock()
        self.cmd = socket.create_connection((host, 15740), timeout=10)
        nm = (name + "\0").encode("utf-16-le")
        self.cmd.sendall(pkt(1, guid + nm + struct.pack("<HH", 0, 1)))
        t, p = recv_pkt(self.cmd)
        if t != 2:
            raise RuntimeError(f"init failed: type {t} {p.hex()}")
        self.conn_no = struct.unpack("<I", p[:4])[0]
        self.cam_guid = p[4:20]
        self.cam_name = p[20:].decode("utf-16-le", "replace").split("\0")[0]
        if self.v:
            print("init ack: conn", self.conn_no, "cam", self.cam_name)
        self.evt = socket.create_connection((host, 15740), timeout=10)
        self.evt.sendall(pkt(3, struct.pack("<I", self.conn_no)))
        t, p = recv_pkt(self.evt)
        if t != 4:
            raise RuntimeError(f"event init failed: {t}")
        self.events = []
        threading.Thread(target=self._evloop, daemon=True).start()

    def _evloop(self):
        self.evt.settimeout(None)
        try:
            while True:
                t, p = recv_pkt(self.evt)
                if t == 8:
                    code, tid = struct.unpack("<HI", p[:6])
                    params = struct.unpack(f"<{(len(p) - 6) // 4}I", p[6:6 + 4 * ((len(p) - 6) // 4)])
                    self.events.append((code, params))
                    if self.v:
                        print(f"  EVENT 0x{code:04x} {[hex(x) for x in params]}")
                elif t == 13:
                    self.evt.sendall(pkt(14))
        except Exception as e:
            if self.v:
                print("  event loop ended:", e)

    def op(self, code, *params, data=None, timeout=20):
        """Returns (response_code, response_params, data_in)."""
        with self.lock:
            self.tid += 1
            tid = self.tid
            phase = 2 if data is not None else 1
            self.cmd.settimeout(timeout)
            self.cmd.sendall(pkt(6, struct.pack("<IHI", phase, code, tid) + b"".join(struct.pack("<I", x) for x in params)))
            if data is not None:
                self.cmd.sendall(pkt(9, struct.pack("<IQ", tid, len(data))))
                self.cmd.sendall(pkt(12, struct.pack("<I", tid) + data))
            buf = b""
            while True:
                t, p = recv_pkt(self.cmd)
                if t == 9:
                    pass
                elif t in (10, 12):
                    buf += p[4:]
                elif t == 7:
                    rc, rtid = struct.unpack("<HI", p[:6])
                    rp = struct.unpack(f"<{(len(p) - 6) // 4}I", p[6:6 + 4 * ((len(p) - 6) // 4)])
                    return rc, rp, buf
                elif t == 13:
                    self.cmd.sendall(pkt(14))
                else:
                    raise RuntimeError(f"unexpected packet {t}")


def parse_devinfo(d):
    o = 0

    def u16():
        nonlocal o
        v = struct.unpack_from("<H", d, o)[0]; o += 2; return v

    def u32():
        nonlocal o
        v = struct.unpack_from("<I", d, o)[0]; o += 4; return v

    def s():
        nonlocal o
        n = d[o]; o += 1
        r = d[o:o + 2 * n].decode("utf-16-le", "replace").rstrip("\0"); o += 2 * n
        return r

    def arr16():
        n = u32(); return [u16() for _ in range(n)]

    info = {"std": u16(), "vendor": u32(), "vver": u16(), "vext": s(), "mode": u16(),
            "ops": arr16(), "events": arr16(), "props": arr16(), "capfmt": arr16(), "imgfmt": arr16(),
            "manufacturer": s(), "model": s(), "version": s(), "serial": s()}
    return info
