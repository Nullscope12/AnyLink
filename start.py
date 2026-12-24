"""One-click launcher for AnyLink Universal Downloader."""
from __future__ import annotations

import os
import socket
import sys
import threading
import time
import urllib.request
import webbrowser
from pathlib import Path

import uvicorn

ROOT_DIR = Path(__file__).resolve().parent
BACKEND_DIR = ROOT_DIR / "backend"
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))


def find_free_port(preferred: int = 8765) -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        if sock.connect_ex(("127.0.0.1", preferred)) != 0:
            return preferred
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def open_browser_when_ready(url: str) -> None:
    for _ in range(40):
        try:
            with urllib.request.urlopen(f"{url}/api/health", timeout=1) as resp:
                if resp.status == 200:
                    webbrowser.open(url)
                    return
        except Exception:
            time.sleep(0.25)


def main() -> None:
    port = int(os.environ.get("ANYLINK_PORT") or find_free_port(8765))
    url = f"http://127.0.0.1:{port}"
    print(f"\n  AnyLink Universal Downloader running at: {url}\n")
    if os.environ.get("ANYLINK_NO_BROWSER") != "1":
        threading.Thread(target=open_browser_when_ready, args=(url,), daemon=True).start()

    uvicorn.run(
        "app:app",
        host="127.0.0.1",
        port=port,
        app_dir=str(BACKEND_DIR),
        log_level="info",
    )


if __name__ == "__main__":
    main()
