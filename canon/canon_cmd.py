import sys, urllib.request, socket
CAM="192.168.1.104"; NS="urn:schemas-canon-com:service:MobileConnectedCameraService:1"
def req(method, path, body=None):
    url=f"http://{CAM}:8615/MobileConnectedCamera/{path}"
    data=body.encode() if body is not None else None
    r=urllib.request.Request(url, data=data, method=method, headers={"Content-Type":"text/xml ; charset=utf-8"} if data else {})
    try:
        with urllib.request.urlopen(r, timeout=10) as f: return f.status, f.read().decode("utf-8","replace")
    except urllib.error.HTTPError as e: return e.code, e.read().decode("utf-8","replace")
    except Exception as e: return None, repr(e)
def usecase(name, status="Run"):
    return req("POST", f"UsecaseStatus?Name={name}&MajorVersion=1&MinorVersion=0",
        f'<?xml version="1.0"?>\n<ParamSet xmlns="{NS}">\n  <Status>{status}</Status>\n</ParamSet>\n')
def port_open(p):
    s=socket.socket(); s.settimeout(2)
    try: return s.connect_ex((CAM,p))==0
    finally: s.close()
if __name__=="__main__":
    for a in sys.argv[1:]:
        if a.startswith("uc:"):
            n,_,st=a[3:].partition("=")
            print(a, usecase(n, st or "Run"))
        elif a.startswith("get:"):
            print(a, req("GET", a[4:]))
        elif a=="ports":
            print("ports", {p:port_open(p) for p in (15740,8615,49152,80)})
