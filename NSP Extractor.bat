@echo off
rem Double-click to open the NSP Extractor window. You can also drop an .nsp onto this file.
if "%~1"=="" (
  start "" powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0nsp-extract-gui.ps1"
) else (
  start "" powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "%~dp0nsp-extract-gui.ps1" -Nsp "%~1"
)
