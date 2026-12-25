"""Build script to package AnyLink into a standalone Windows desktop app and installer .exe."""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
DESKTOP_DIR = ROOT_DIR / "desktop"
BACKEND_DIR = ROOT_DIR / "backend"
FRONTEND_DIST = ROOT_DIR / "frontend" / "dist"
EXTENSION_DIR = ROOT_DIR / "extension"
ASSETS_DIR = DESKTOP_DIR / "assets"
ICON_PATH = ASSETS_DIR / "anylink.ico"
ISS_SCRIPT = DESKTOP_DIR / "AnyLinkInstaller.iss"
GRADLE_FILE = ROOT_DIR / "android" / "app" / "build.gradle.kts"


def read_app_version() -> str:
    if GRADLE_FILE.is_file():
        m = re.search(r'versionName\s*=\s*"([^"]+)"', GRADLE_FILE.read_text(encoding="utf-8"))
        if m:
            return m.group(1)
    return "1.0.3"


def ensure_frontend_built() -> None:
    if (FRONTEND_DIST / "index.html").is_file():
        return
    npm_bin = shutil.which("npm.cmd") or shutil.which("npm")
    if not npm_bin:
        raise RuntimeError("frontend/dist missing and npm not found to build UI.")
    subprocess.run([npm_bin, "run", "build"], cwd=str(ROOT_DIR / "frontend"), check=True)


def find_iscc() -> Path | None:
    found = shutil.which("iscc") or shutil.which("ISCC.exe")
    if found:
        return Path(found)
    candidates = [
        Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Inno Setup 6" / "ISCC.exe",
        Path(r"C:\Program Files (x86)\Inno Setup 6\ISCC.exe"),
        Path(r"C:\Program Files\Inno Setup 6\ISCC.exe"),
    ]
    for cand in candidates:
        if cand.is_file():
            return cand
    return None


def main() -> None:
    version = read_app_version()
    ensure_frontend_built()

    add_data: list[tuple[Path, str]] = [
        (FRONTEND_DIST, "frontend/dist"),
        (ASSETS_DIR, "desktop/assets"),
    ]
    if EXTENSION_DIR.is_dir():
        add_data.append((EXTENSION_DIR, "extension"))

    add_binaries: list[tuple[Path, str]] = []
    # Python 3.15 ABI3T compat DLLs (required by curl_cffi/_wrapper.pyd inside frozen PyInstaller builds)
    py_dir = Path(sys.base_prefix)
    for dll_path in (py_dir / "python3.dll", py_dir / "abi3t-compat" / "python3t.dll"):
        if dll_path.is_file():
            add_binaries.append((dll_path, "."))
            print(f"[info] Bundling runtime DLL: {dll_path}")
    for exe_name in ("ffmpeg", "ffprobe"):
        found = shutil.which(exe_name)
        if found:
            add_binaries.append((Path(found), "ffmpeg"))
        else:
            print(f"[warn] {exe_name} not found on PATH; skipping binary bundle")

    work_dir = Path(tempfile.gettempdir()) / "AnyLink_pyinstaller_build"
    cmd: list[str] = [
        sys.executable,
        "-m",
        "PyInstaller",
        "--noconfirm",
        "--clean",
        "--onedir",
        "--windowed",
        "--noupx",
        "--name",
        "AnyLink",
        "--paths",
        str(BACKEND_DIR),
        "--distpath",
        str(ROOT_DIR / "dist"),
        "--workpath",
        str(work_dir),
        "--specpath",
        str(DESKTOP_DIR),
    ]

    if ICON_PATH.is_file():
        cmd.extend(["--icon", str(ICON_PATH)])

    for src, dest in add_data:
        cmd.extend(["--add-data", f"{src};{dest}"])

    for src, dest in add_binaries:
        cmd.extend(["--add-binary", f"{src};{dest}"])

    hidden_imports = [
        "app",
        "cloud_hosts",
        "downloader",
        "hosts",
        "logic",
        "models",
        "resolver",
        "scanner",
        "utils",
        "uvicorn.logging",
        "uvicorn.loops",
        "uvicorn.loops.auto",
        "uvicorn.protocols",
        "uvicorn.protocols.http",
        "uvicorn.protocols.http.auto",
        "uvicorn.protocols.websockets",
        "uvicorn.protocols.websockets.auto",
        "uvicorn.lifespan",
        "uvicorn.lifespan.on",
        "webview",
        "pystray._win32",
        "cffi",
        "_cffi_backend",
        "certifi",
        "curl_cffi",
        "curl_cffi.requests",
        "curl_cffi.const",
        "curl_cffi.curl",
        "mutagen",
        "yt_dlp",
        "yt_dlp.dependencies",
        "yt_dlp.networking._curlcffi",
        "yt_dlp.networking._requests",
        "yt_dlp.networking._websockets",
        "yt_dlp.extractor.instagram",
        "gallery_dl",
        "streamlink",
    ]
    for mod in hidden_imports:
        cmd.extend(["--hidden-import", mod])

    # Use --collect-all for native/plugin-heavy packages so Python modules, DLLs, and data files are all bundled
    for pkg in ("curl_cffi", "cffi", "certifi", "yt_dlp", "gallery_dl", "streamlink", "webview", "pythonnet", "clr_loader"):
        cmd.extend(["--collect-all", pkg])

    cmd.append(str(DESKTOP_DIR / "desktop_app.py"))

    print(f"Running PyInstaller build for AnyLink v{version}...")
    try:
        subprocess.run(cmd, cwd=str(ROOT_DIR), check=True)
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)

    exe_out = ROOT_DIR / "dist" / "AnyLink" / "AnyLink.exe"
    if not exe_out.is_file():
        raise RuntimeError(f"Expected built executable missing: {exe_out}")
    print(f"\nPyInstaller bundle ready at:\n  {exe_out}")

    if "--skip-installer" in sys.argv:
        return

    iscc = find_iscc()
    if iscc and ISS_SCRIPT.is_file():
        print(f"\nCompiling Windows Installer via Inno Setup ({iscc})...")
        installer_cmd = [
            str(iscc),
            f"/DAppVersion={version}",
            str(ISS_SCRIPT),
        ]
        subprocess.run(installer_cmd, cwd=str(ROOT_DIR), check=True)
        setup_exe = ROOT_DIR / "dist" / f"AnyLink-Setup-v{version}.exe"
        print(f"\nInstaller ready at:\n  {setup_exe}")
    else:
        print("[warn] Inno Setup (ISCC.exe) not found — skipped single-file installer build.")


if __name__ == "__main__":
    main()
