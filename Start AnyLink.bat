@echo off
title AnyLink Universal Downloader
cd /d "%~dp0"
if exist "dist\AnyLink\AnyLink.exe" (
    start "" "dist\AnyLink\AnyLink.exe"
) else (
    python desktop\desktop_app.py
)
