' Starts the YiCam server hidden (if it isn't already running) and opens it
' in its own app window. Uses python.exe because the firewall rule allows it.
Option Explicit
Dim sh, fso, dir, http, running, i
Set sh = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
dir = fso.GetParentFolderName(WScript.ScriptFullName)

Function IsUp()
  On Error Resume Next
  Dim h
  Set h = CreateObject("MSXML2.ServerXMLHTTP")
  h.setTimeouts 1000, 1000, 1000, 1000
  h.open "GET", "http://localhost:8770/api/status", False
  h.send
  IsUp = (Err.Number = 0 And h.status = 200)
End Function

' python.txt (optional, next to this file) holds the full path of python.exe; else "python" from PATH.
Function PythonExe()
  PythonExe = "python"
  If fso.FileExists(dir & "\python.txt") Then
    Dim t: Set t = fso.OpenTextFile(dir & "\python.txt", 1)
    If Not t.AtEndOfStream Then PythonExe = Trim(t.ReadLine)
    t.Close
  End If
End Function

If Not IsUp() Then
  sh.CurrentDirectory = dir
  sh.Run """" & PythonExe() & """ """ & dir & "\yicam.py""", 0, False
  For i = 1 To 30
    WScript.Sleep 500
    If IsUp() Then Exit For
  Next
End If

If WScript.Arguments.Count = 0 Then
  sh.Run """C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"" --app=http://localhost:8770 --window-size=1280,860", 1, False
End If
