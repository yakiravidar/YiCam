@echo off
rem Stops the YiCam server cleanly (finishes the recording that is being written).
curl -s -X POST http://localhost:8770/api/shutdown >nul 2>&1 && echo YiCam stopped. || echo YiCam was not running.
timeout /t 3 >nul
