"""Build & publish AnyLink Android OTA updates to GitHub Releases."""
from __future__ import annotations

import argparse
import base64
import datetime as dt
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any

import requests

ROOT_DIR = Path(__file__).resolve().parent
ANDROID_DIR = ROOT_DIR / "android"
GRADLE_FILE = ANDROID_DIR / "app" / "build.gradle.kts"
APK_DIR = ANDROID_DIR / "app" / "build" / "outputs" / "apk" / "debug"
APK_BUILT = APK_DIR / "app-debug.apk"
SPLIT_TARGETS = (
    ("arm64-v8a", "app-arm64-v8a-debug.apk", "AnyLink-Android-arm64.apk"),
    ("armeabi-v7a", "app-armeabi-v7a-debug.apk", "AnyLink-Android-armv7.apk"),
)
DIST_DIR = ROOT_DIR / "dist"
APK_DIST = DIST_DIR / "AnyLink-Android.apk"
MANIFEST_DIST = DIST_DIR / "update.json"
DEFAULT_REPO = "Nullscope12/AnyLink"


def _load_release_env() -> dict[str, str]:
    values: dict[str, str] = {}
    env_file = ROOT_DIR / ".release.env"
    if env_file.is_file():
        for raw_line in env_file.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            if "=" in line:
                k, v = line.split("=", 1)
                values[k.strip()] = v.strip().strip('"').strip("'")
            elif "GITHUB_TOKEN" not in values and (
                line.startswith(("ghp_", "github_pat_", "gho_")) or len(line) >= 20
            ):
                values["GITHUB_TOKEN"] = line
    for k in ("GITHUB_TOKEN", "GH_TOKEN", "GITHUB_REPO", "CDN_MIRROR_BASE"):
        if os.environ.get(k):
            values[k] = os.environ[k].strip()
    return values


def _read_gradle_version() -> tuple[int, str]:
    txt = GRADLE_FILE.read_text(encoding="utf-8")
    cm = re.search(r"versionCode\s*=\s*(\d+)", txt)
    nm = re.search(r'versionName\s*=\s*"([^"]+)"', txt)
    if not cm or not nm:
        raise RuntimeError(f"Could not find versionCode/versionName in {GRADLE_FILE}")
    return int(cm.group(1)), nm.group(1)


def _write_gradle_version(version_code: int, version_name: str) -> None:
    txt = GRADLE_FILE.read_text(encoding="utf-8")
    txt = re.sub(r"versionCode\s*=\s*\d+", f"versionCode = {version_code}", txt, count=1)
    txt = re.sub(r'versionName\s*=\s*"[^"]+"', f'versionName = "{version_name}"', txt, count=1)
    GRADLE_FILE.write_text(txt, encoding="utf-8")


def _bump_patch(version_name: str) -> str:
    parts = version_name.split(".")
    if len(parts) >= 3 and parts[-1].isdigit():
        parts[-1] = str(int(parts[-1]) + 1)
        return ".".join(parts)
    if len(parts) == 2 and parts[1].isdigit():
        return f"{parts[0]}.{parts[1]}.1"
    return f"{version_name}.1"


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fp:
        for chunk in iter(lambda: fp.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _github_headers(token: str) -> dict[str, str]:
    return {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "AnyLink-Release-Publisher",
    }


def _ensure_repo_not_empty(repo: str, headers: dict[str, str]) -> str:
    br_resp = requests.get(f"https://api.github.com/repos/{repo}/branches", headers=headers, timeout=20)
    if br_resp.status_code == 200:
        branches = br_resp.json()
        if isinstance(branches, list) and branches:
            return branches[0].get("name") or "main"

    # Bootstrap an empty repo with a minimal README so GitHub Releases can create tags
    readme_body = (
        "# AnyLink\n\n"
        "Official release distribution repository for AnyLink Universal Downloader OTA updates.\n"
    ).encode("utf-8")
    put_resp = requests.put(
        f"https://api.github.com/repos/{repo}/contents/README.md",
        headers=headers,
        json={
            "message": "Initialize release distribution repository",
            "content": base64.b64encode(readme_body).decode("ascii"),
        },
        timeout=25,
    )
    if put_resp.status_code not in (200, 201):
        raise RuntimeError(f"Could not initialize empty GitHub repo ({put_resp.status_code}): {put_resp.text[:300]}")
    repo_resp = requests.get(f"https://api.github.com/repos/{repo}", headers=headers, timeout=20)
    if repo_resp.status_code == 200:
        return repo_resp.json().get("default_branch") or "main"
    return "main"


def _get_or_create_release(
    repo: str, tag: str, version_name: str, notes: str, headers: dict[str, str]
) -> dict[str, Any]:
    target_branch = _ensure_repo_not_empty(repo, headers)
    get_resp = requests.get(
        f"https://api.github.com/repos/{repo}/releases/tags/{tag}",
        headers=headers,
        timeout=20,
    )
    if get_resp.status_code == 200:
        rel = get_resp.json()
        upd = requests.patch(
            f"https://api.github.com/repos/{repo}/releases/{rel['id']}",
            headers=headers,
            json={"name": f"AnyLink v{version_name}", "body": notes, "draft": False, "prerelease": False},
            timeout=20,
        )
        return upd.json() if upd.status_code < 300 else rel

    create_resp = requests.post(
        f"https://api.github.com/repos/{repo}/releases",
        headers=headers,
        json={
            "tag_name": tag,
            "target_commitish": target_branch,
            "name": f"AnyLink v{version_name}",
            "body": notes,
            "draft": False,
            "prerelease": False,
        },
        timeout=25,
    )
    if create_resp.status_code not in (200, 201):
        raise RuntimeError(
            f"Failed creating GitHub release ({create_resp.status_code}): {create_resp.text[:300]}"
        )
    return create_resp.json()


def _upload_asset(release: dict[str, Any], file_path: Path, content_type: str, repo: str, headers: dict[str, str]) -> str:
    name = file_path.name
    for asset in release.get("assets") or []:
        if asset.get("name") == name:
            requests.delete(
                f"https://api.github.com/repos/{repo}/releases/assets/{asset['id']}",
                headers=headers,
                timeout=20,
            )

    upload_url_tmpl = release.get("upload_url") or f"https://uploads.github.com/repos/{repo}/releases/{release['id']}/assets{{?name,label}}"
    upload_url = upload_url_tmpl.split("{", 1)[0] + f"?name={name}"
    size = file_path.stat().st_size
    up_headers = {
        **headers,
        "Content-Type": content_type,
        "Content-Length": str(size),
    }
    print(f"Uploading {name} ({size:,} bytes)...")
    with open(file_path, "rb") as fp:
        resp = requests.post(upload_url, headers=up_headers, data=fp, timeout=600)
    if resp.status_code not in (200, 201):
        raise RuntimeError(f"Asset upload failed for {name} ({resp.status_code}): {resp.text[:300]}")
    return resp.json().get("browser_download_url", "")


def main() -> int:
    parser = argparse.ArgumentParser(description="Build & push AnyLink OTA Android release to GitHub")
    parser.add_argument("--bump", action="store_true", help="Increment versionCode and patch versionName before building")
    parser.add_argument("--version-code", type=int, help="Explicit versionCode override")
    parser.add_argument("--version-name", type=str, help="Explicit versionName override")
    parser.add_argument("--notes", type=str, default="Bug fixes, streaming improvements, and extractor updates.", help="Release notes shown to users")
    parser.add_argument("--skip-build", action="store_true", help="Use existing dist/AnyLink-Android.apk without rebuilding")
    parser.add_argument("--extra-asset", action="append", default=[], help="Additional release asset file path to upload (e.g., Windows installer .exe)")
    parser.add_argument("--mirror-base", type=str, default="", help="Optional fast CDN base URL hosting release copies (e.g., Cloudflare R2 public URL)")
    parser.add_argument("--dry-run", action="store_true", help="Build and generate update.json without uploading")
    args = parser.parse_args()

    vcode, vname = _read_gradle_version()
    if args.bump:
        vcode += 1
        vname = _bump_patch(vname)
    if args.version_code is not None:
        vcode = args.version_code
    if args.version_name:
        vname = args.version_name.strip()

    if args.bump or args.version_code is not None or args.version_name:
        _write_gradle_version(vcode, vname)
        print(f"Updated version: v{vname} (versionCode={vcode})")
    else:
        print(f"Target version: v{vname} (versionCode={vcode})")

    if not args.skip_build:
        gradlew = ANDROID_DIR / ("gradlew.bat" if os.name == "nt" else "gradlew")
        cmd = [str(gradlew), "assembleDebug", "testDebugUnitTest", "--no-daemon", "--console=plain"]
        print("Running Gradle build & unit tests...")
        res = subprocess.run(cmd, cwd=str(ANDROID_DIR))
        if res.returncode != 0:
            return res.returncode

    DIST_DIR.mkdir(parents=True, exist_ok=True)
    env_vals = _load_release_env()
    repo = env_vals.get("GITHUB_REPO") or DEFAULT_REPO

    upload_apks: list[tuple[str, Path, str]] = []
    for abi, src_name, dist_name in SPLIT_TARGETS:
        src_path = APK_DIR / src_name
        dst_path = DIST_DIR / dist_name
        if src_path.is_file() and not args.skip_build:
            shutil.copy2(src_path, dst_path)
        if dst_path.is_file():
            sha = _sha256_file(dst_path)
            upload_apks.append((abi, dst_path, sha))

    if not upload_apks:
        if APK_BUILT.is_file() and not args.skip_build:
            shutil.copy2(APK_BUILT, APK_DIST)
        if not APK_DIST.is_file():
            raise FileNotFoundError(f"No built APKs found in {APK_DIR} or {DIST_DIR}")
        sha = _sha256_file(APK_DIST)
        upload_apks.append(("universal", APK_DIST, sha))

    tag = f"v{vname}"
    primary_abi, primary_path, primary_sha = upload_apks[0]
    apk_url = f"https://github.com/{repo}/releases/download/{tag}/{primary_path.name}"

    mirror_base = (args.mirror_base or env_vals.get("CDN_MIRROR_BASE") or "").strip().rstrip("/")
    apks_map = {}
    for abi, path, sha in upload_apks:
        entry: dict[str, Any] = {
            "url": f"https://github.com/{repo}/releases/download/{tag}/{path.name}",
            "sha256": sha,
            "size": path.stat().st_size,
        }
        if mirror_base:
            entry["mirrors"] = [f"{mirror_base}/{tag}/{path.name}"]
        apks_map[abi] = entry

    manifest = {
        "versionCode": vcode,
        "versionName": vname,
        "apkUrl": apk_url,
        "sha256": primary_sha,
        "apks": apks_map,
        "notes": args.notes,
        "publishedAt": dt.datetime.now(dt.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z"),
    }
    MANIFEST_DIST.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    for abi, path, sha in upload_apks:
        print(f"Prepared {abi}: {path.name} ({path.stat().st_size / 1048576:.2f} MB, sha256={sha[:16]}...)")

    if args.dry_run:
        print("Dry run complete — skipped GitHub upload.")
        return 0

    token = env_vals.get("GITHUB_TOKEN") or env_vals.get("GH_TOKEN") or ""
    if not token:
        print("ERROR: GITHUB_TOKEN not found in .release.env or environment.", file=sys.stderr)
        return 2

    headers = _github_headers(token)
    tag = f"v{vname}"
    release = _get_or_create_release(repo, tag, vname, args.notes, headers)
    _upload_asset(release, MANIFEST_DIST, "application/json", repo, headers)
    uploaded_urls: list[str] = []
    for _, path, _ in upload_apks:
        uploaded_urls.append(
            _upload_asset(release, path, "application/vnd.android.package-archive", repo, headers)
        )
    for raw_extra in args.extra_asset:
        extra_path = Path(raw_extra)
        if not extra_path.is_file():
            raise FileNotFoundError(f"Extra asset not found: {extra_path}")
        ct = "application/vnd.microsoft.portable-executable" if extra_path.suffix.lower() == ".exe" else "application/octet-stream"
        uploaded_urls.append(_upload_asset(release, extra_path, ct, repo, headers))
    print("\nRelease published successfully!")
    print(f"  Release Page : https://github.com/{repo}/releases/tag/{tag}")
    print(f"  Manifest URL : https://github.com/{repo}/releases/latest/download/update.json")
    for u in uploaded_urls:
        print(f"  APK URL      : {u}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
