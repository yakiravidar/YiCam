"""Pretend to be a Canon CameraWindow/Camera Connect phone so the SX60 HS pairs with us.
Logs every request the camera makes (to learn the IMINK protocol)."""
import http.server, socket, socketserver, struct, sys, threading, time, urllib.request, datetime

MY_IP = "192.168.1.101"
CAM = "192.168.1.104"
UUID = "7A1F3C20-5B6D-4E8F-9A0B-1C2D3E4F5A6B"
NAME = "YiCam"
SVC = "urn:schemas-canon-com:service:CameraConnectedMobileService:1"
LOG = open(sys.argv[1] if len(sys.argv) > 1 else "canon_log.txt", "a", encoding="utf-8")


def log(*a):
    s = datetime.datetime.now().strftime("%H:%M:%S ") + " ".join(str(x) for x in a)
    print(s, flush=True)
    LOG.write(s + "\n")
    LOG.flush()


def dev_desc(port):
    return f"""<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
<specVersion><major>1</major><minor>0</minor></specVersion>
<URLBase>http://{MY_IP}:{port}/</URLBase>
<device>
<deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
<friendlyName>{NAME}</friendlyName>
<manufacturer>YiCam</manufacturer>
<manufacturerURL>http://www.canon.com/</manufacturerURL>
<modelDescription>Canon Mobile Device</modelDescription>
<modelName>YiCam</modelName>
<UDN>uuid:{UUID}</UDN>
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


ACTIONS = [("GetObjRecvCapability", "Get", "ObjRecvCapability"),
           ("SetUsecaseStatus", "Set", "UsecaseStatus"),
           ("SetSendObjInfo", "Set", "SendObjInfo"),
           ("SetObjData", "Set", "ObjData"),
           ("SetMovieExtProperty", "Set", "MovieExtProperty")]
SCPD_IML = ('<?xml version="1.0"?>\n<scpd xmlns="urn:schemas-upnp-org:service-1-0" '
            'xmlns:ns="urn:schemas-canon-com:schema-imink">\n<specVersion><major>1</major><minor>0</minor></specVersion>\n<actionList>\n'
            + "".join(f"<action><name>{n}</name><ns:X_actKind>{k}</ns:X_actKind><ns:X_resourceName>{r}</ns:X_resourceName></action>\n"
                      for n, k, r in ACTIONS)
            + "</actionList>\n</scpd>\n")
SCPD = ('<?xml version="1.0"?>\n<scpd xmlns="urn:schemas-upnp-org:service-1-0">\n<specVersion><major>1</major><minor>0</minor></specVersion>\n'
        '<serviceStateTable><stateVariable sendEvents="no"><name>Dummy</name><dataType>string</dataType></stateVariable></serviceStateTable>\n</scpd>\n')
RS = 'urn:schemas-canon-com:service:CameraConnectedMobileService:1'
camera_responded = threading.Event()
cap_seen = threading.Event()


class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def _send(self, code, body=b"", ctype="text/xml; charset=utf-8"):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def handle_any(self):
        body = self._body()
        port = self.server.server_address[1]
        log(f"<<< CAMERA {self.client_address[0]} -> :{port} {self.command} {self.path}")
        for k, v in self.headers.items():
            log(f"      {k}: {v}")
        if body:
            log("      BODY:", body[:3000].decode("utf-8", "replace").replace("\n", "\\n"))
        p = self.path.split("?")[0].replace("//", "/")
        if p.endswith("/MobileDevDesc.xml") or p == "/":
            return self._send(200, dev_desc(port))
        if p.endswith("desc_iml/CameraConnectedMobile.xml"):
            camera_responded.set()
            return self._send(200, SCPD_IML)
        if p.endswith("desc/CameraConnectedMobile.xml"):
            return self._send(200, SCPD)
        if p.endswith("/CapabilityInfo"):
            cap_seen.set()
            return self._send(200, "")
        if p.endswith("/UsecaseStatus"):
            st = "Run" if b"<Status>Run</Status>" in body else "Stop"
            return self._send(200, f'<?xml version="1.0"?>\n<ResultSet xmlns="{RS}"><Status>{st}</Status>'
                                   f'<MajorVersion>0</MajorVersion><MinorVersion>1</MinorVersion></ResultSet>')
        if p.endswith("/ObjRecvCapability"):
            return self._send(200, f'<?xml version="1.0"?>\n<ResultSet xmlns="{RS}"><TotalBufferSize>9223372036854775807'
                                   f'</TotalBufferSize><MaxDataSize>2147483647</MaxDataSize></ResultSet>')
        if p.endswith("/SendObjInfo") or p.endswith("/ObjData") or p.endswith("/MovieExtProperty"):
            return self._send(200, "")
        return self._send(404, "<html><body>Not Found.</body></html>", "text/html")

    do_GET = do_POST = do_PUT = do_HEAD = do_DELETE = handle_any

    def log_message(self, *a):
        pass


class TS(socketserver.ThreadingMixIn, http.server.HTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def serve(port):
    TS(("0.0.0.0", port), H).serve_forever()


def ssdp_lines(nt, usn, port):
    return (f"NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nCACHE-CONTROL: max-age=1800\r\n"
            f"LOCATION: http://{MY_IP}:{port}/MobileDevDesc.xml\r\nNT: {nt}\r\nNTS: ssdp:alive\r\n"
            f"SERVER: Android/4.4 UPnP/1.0 {NAME}/1.0\r\nUSN: {usn}\r\n\r\n").encode()


def targets():
    root = f"uuid:{UUID}"
    return [("upnp:rootdevice", root + "::upnp:rootdevice"), (root, root),
            ("urn:schemas-upnp-org:device:Basic:1", root + "::urn:schemas-upnp-org:device:Basic:1"),
            (SVC, root + "::" + SVC)]


def ssdp(port):
    tx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    tx.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(MY_IP))
    tx.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 4)
    rx = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    rx.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    rx.bind(("", 1900))
    rx.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, struct.pack("4s4s", socket.inet_aton("239.255.255.250"), socket.inet_aton(MY_IP)))
    rx.settimeout(0.5)
    last = 0
    while True:
        if time.time() - last > 3:
            for nt, usn in targets():
                tx.sendto(ssdp_lines(nt, usn, port), ("239.255.255.250", 1900))
            last = time.time()
        try:
            d, a = rx.recvfrom(4096)
        except socket.timeout:
            continue
        t = d.decode("utf-8", "replace")
        if a[0] != CAM:
            continue
        first = t.split("\r\n")[0]
        log(f"SSDP from camera: {first} | " + " | ".join(l for l in t.split("\r\n")[1:] if l))
        if first.startswith("M-SEARCH"):
            st = next((l.split(":", 1)[1].strip() for l in t.split("\r\n") if l.upper().startswith("ST:")), "ssdp:all")
            for nt, usn in targets():
                if st in ("ssdp:all", nt):
                    r = (f"HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nEXT:\r\nLOCATION: http://{MY_IP}:{port}/MobileDevDesc.xml\r\n"
                         f"SERVER: Android/4.4 UPnP/1.0 {NAME}/1.0\r\nST: {nt}\r\nUSN: {usn}\r\n\r\n").encode()
                    tx.sendto(r, a)
            log(f"  answered M-SEARCH ST={st}")


def ping():
    while True:
        try:
            with urllib.request.urlopen(f"http://{CAM}:49152/desc_iml/MobileConnectedCamera.xml?uuid={UUID}", timeout=8) as r:
                body = r.read().decode("utf-8", "replace")
            if "<errorCode>801" in body:
                pass
            else:
                log(">>> desc_iml answer:", body.replace("\n", "\\n")[:6000])
                if "actionList" in body:
                    open("cam_actions.xml", "w", encoding="utf-8").write(body)
                    return
        except Exception as e:
            log("ping error", e)
        time.sleep(4)


if __name__ == "__main__":
    for p in (49152, 8615):
        threading.Thread(target=serve, args=(p,), daemon=True).start()
    threading.Thread(target=ssdp, args=(49152,), daemon=True).start()
    threading.Thread(target=ping, daemon=True).start()
    log("phone emulator running as", NAME, UUID)
    while True:
        time.sleep(1)
