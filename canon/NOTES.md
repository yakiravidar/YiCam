# Canon PowerShot SX60 HS — Wi-Fi remote control (verified 2026-12-10)

## Pairing (camera thinks we are the Canon Camera Connect phone app)
1. Run an IMINK UPnP "phone": HTTP on :49152 and :8615 serving MobileDevDesc.xml + desc_iml/CameraConnectedMobile.xml,
   SSDP NOTIFY/M-SEARCH answers (canon_phone.py). Camera: Playback > Wi-Fi > smartphone > Add a Device > YiCam.
2. Keep GETting http://CAM:49152/desc_iml/MobileConnectedCamera.xml?uuid=<our uuid> (801 "Selecting" until user picks us).
3. Camera POSTs CapabilityInfo (RemoteCapture_Operating=TRUE) etc. to :8615.
4. POST http://CAM:8615/MobileConnectedCamera/UsecaseStatus?Name=RemoteCapture&MajorVersion=1&MinorVersion=0  <Status>Run</Status>
   -> PTP/IP port 15740 opens. NEVER probe 15740 first: the camera accepts ONE connection attempt; a probe poisons it.
   Status=Stop ends the Wi-Fi session (camera returns to normal).

## PTP/IP (guid = our uuid bytes, big-endian)
OpenSession(1) -> SetRemoteMode 0x9114(0x15) -> SetEventMode 0x9115(1) -> GetEvent 0x9116 loop.
Camera screen goes dark, buttons lock, lens retracted: NOT a crash, it waits for remote mode.
**What extended the lens / made live view work:** SetRemoteMode(0x11) then SetRemoteMode(0x15)
(after SetEventMode(2) and EVF output D1B0=8). After that 8 props appear and everything works.

## Verified working
- Live view: 0x9153(0x200000,0,0) -> block type 0x0b containing a 480x360 JPEG (~17-30 KB).
- Zoom: SetDevicePropValueEx 0x9110 prop D055 (0..201).
- Shutter: 0x9128(3,0) ... 0x9129(3). Event C181 ObjectAddedEx gives handle + filename (IMG_xxxx.JPG).
- D11B = shots remaining, D111 = battery level, D106 = drive mode (avail 0,16,17), D056 = flash (simple).
- Exposure props (Av/Tv/ISO) were NOT reported in this state.

## Clean exit
D1B0=0, SetRemoteMode(1), CloseSession 0x1003, then UsecaseStatus RemoteCapture Stop.
