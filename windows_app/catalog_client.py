#!/usr/bin/env python3
"""
StoryLoom Online Catalog Client (GitHub private repo via Vercel proxy).
Zero Firebase, zero tokens inside the app, 100% offline-first fallback.
"""
import hashlib
import json
import os
import urllib.request
import zipfile

VERCEL_BASE_URL = "https://storyloom-vercelproxy.vercel.app"
CATALOG_URL = f"{VERCEL_BASE_URL}/api/catalog"
APP_VERSION = "2.1.0"


def _parse_ver(v):
    nums = []
    for part in str(v or "0").split("."):
        digits = "".join(ch for ch in part if ch.isdigit())
        nums.append(int(digits) if digits else 0)
    while len(nums) < 3:
        nums.append(0)
    return tuple(nums[:3])


def is_newer_version(remote_v, local_v):
    return _parse_ver(remote_v) > _parse_ver(local_v)


def fetch_catalog(timeout=8):
    """Fetch live styles_catalog.json from Vercel proxy. Returns dict or raises."""
    req = urllib.request.Request(CATALOG_URL, headers={"User-Agent": "StoryLoom-Desktop/2.1"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8")
    return json.loads(raw)


def _sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def download_and_install_style(style_entry, styles_root, timeout=30):
    """
    Download style pack ZIP from Vercel proxy, verify SHA-256 (if provided),
    and unpack cleanly into `<styles_root>/<style_id>/`.
    Saves a small `.installed.json` storing the installed version.
    """
    sid = style_entry["id"]
    dl_url = style_entry.get("download_url") or f"{VERCEL_BASE_URL}/api/style?id={sid}"
    req = urllib.request.Request(dl_url, headers={"User-Agent": "StoryLoom-Desktop/2.1"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        zip_bytes = resp.read()

    expected_sha = str(style_entry.get("sha256", "")).strip().lower()
    if expected_sha:
        actual_sha = _sha256_bytes(zip_bytes).lower()
        if actual_sha != expected_sha:
            raise ValueError(f"SHA-256 غير مطابق للأسلوب {sid}")

    dest = os.path.join(styles_root, sid)
    os.makedirs(dest, exist_ok=True)
    tmp_zip = os.path.join(dest, "_tmp_pack.zip")
    with open(tmp_zip, "wb") as f:
        f.write(zip_bytes)

    try:
        with zipfile.ZipFile(tmp_zip, "r") as zf:
            names = [n for n in zf.namelist() if not n.endswith("/")]
            top_prefixes = {n.split("/")[0] for n in names if "/" in n}
            strip_prefix = (next(iter(top_prefixes)) + "/") if len(top_prefixes) == 1 else ""
            for info in zf.infolist():
                if info.is_dir():
                    continue
                target_rel = info.filename
                if strip_prefix and target_rel.startswith(strip_prefix):
                    target_rel = target_rel[len(strip_prefix):]
                target_rel = os.path.normpath(target_rel)
                if target_rel.startswith("..") or os.path.isabs(target_rel):
                    continue
                out_file = os.path.join(dest, target_rel)
                os.makedirs(os.path.dirname(out_file), exist_ok=True)
                with zf.open(info) as src, open(out_file, "wb") as dst:
                    dst.write(src.read())
    finally:
        if os.path.exists(tmp_zip):
            os.remove(tmp_zip)

    meta_file = os.path.join(dest, ".installed.json")
    with open(meta_file, "w", encoding="utf-8") as f:
        json.dump({"id": sid, "version": style_entry.get("version", "1.0.0")}, f)
    return dest


def get_installed_version(styles_root, style_id, fallback_version="0.0.0"):
    meta_file = os.path.join(styles_root, style_id, ".installed.json")
    if os.path.exists(meta_file):
        try:
            with open(meta_file, "r", encoding="utf-8") as f:
                return str(json.load(f).get("version", fallback_version))
        except Exception:
            pass
    return fallback_version
